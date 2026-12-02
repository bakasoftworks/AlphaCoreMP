package cc.starsector.client;

import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipEngineControllerAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemSpecAPI;
import com.fs.starfarer.api.combat.listeners.AdvanceableListener;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * The local ram roll guard: one per-hull listener that cancels a ram flameout only the client's copy of a
 * collision rolled, and restores the burn phase the roll ended (the law and its WHY: {@link LocalRamRollLaw}).
 *
 * <p><b>The seam.</b> The engine calls a hull's advanceable listeners at the top of that hull's advance when
 * the frame's time step is positive, BEFORE its system advance and its engine-controller advance;
 * the collision pass that
 * rolls runs at the end of the PREVIOUS engine frame, after the plugins.
 * So the listener sees a roll
 * before anything of it is presented, and a flameout mirror's call (the own lane's or a replica lane's, made
 * from the plugin pass, between two listener frames) is noted here in between ({@link Book#noteMirror}).
 *
 * <p><b>Who is guarded.</b> A hull whose engine state the wire authors (installed beside the engine faces, under
 * their gates: {@code ReplicaCompDamageShield.ensureOwnEngineFace} / {@code ensureEngineFace}) AND whose system
 * can ram (the spec's flameout-on-impact chance above 0, read once at install). With the engine lanes in
 * meter-only mode there is no guard: no mirror would bring the server's flameout.
 *
 * <p><b>Cost.</b> Per listener frame: one active read and one boolean compare; everything else (the charge
 * state, the controller reads, the restore, the log row) runs only on the edge. No allocation per frame (the
 * engine copies the listener list itself). The restore is the engine's own activation call, resolved BY NAME
 * on the system's runtime class through {@code java.lang.invoke} (never {@code java.lang.reflect}: the mod
 * class loader denies it) and cached per class; the name is the same on both engine builds and is not in the
 * Linux engine map. Fail-soft: every catch counts, and a failed restore leaves the body as cancelled.
 * Value domains: tick = the last carried snapshot tick seen by the installer (signed long, MIN_VALUE before
 * the first); wire id = the hull's {@code shipId} (&gt; 0 for a hull holder); counters are non-negative.
 *
 */
final class LocalRamRollGuard implements AdvanceableListener, LocalRamRollLaw.Body {

    /**
     * The guards' one shared holder: the meter counters (own and foe split), the edge log sink (the weapon
     * lane's capped log, as the own FORCE row), the last carried tick and the own hull's guard.
     */
    static final class Book {
        private final PredictReconcileCombatPlugin.PredictLane sink;
        long ownCancelled;
        long ownYielded;
        long foeYielded;
        long foeCancelled;
        long missed;
        long restoreFailed;
        long installs;
        long errors;
        /** The last carried snapshot tick an engine face call saw (the edge rows' @tick). */
        long lastCarriedTick = Long.MIN_VALUE;
        /**
         * The hull the own engine lane addressed on its last carried frame, or null. It is rewritten on EVERY
         * such frame and never cached per install: a guard pointer taken at install went stale when command
         * came back to a hull that was already own this round, which dropped the mirror's note and let a
         * same-frame local roll cancel the server's flameout.
         */
        ShipAPI ownHull;
        private boolean errorLogged;

        Book(PredictReconcileCombatPlugin.PredictLane sink) {
            this.sink = sink;
        }

        /**
         * A flameout mirror (the own engine lane's, or a replica engine lane's) just armed the controller's
         * one-shot on {@code ship}: that hull's guard YIELDs on its next edge (the flag is the server's
         * flameout). The guard is looked up on the hull itself, once per mirrored flameout (never per frame),
         * so no remembered pointer can miss it.
         */
        void noteMirror(ShipAPI ship) {
            try {
                LocalRamRollGuard g = guardOn(ship);
                if (g != null) {
                    g.memory.noteMirror();
                }
            } catch (Throwable t) {
                error("note", t);
            }
        }

        void log(String line) {
            if (sink != null) {
                sink.log(line);
            }
        }

        /** Every catch lands here: counted always, one log row per session (bounded tokens only). */
        void error(String where, Throwable t) {
            errors++;
            if (!errorLogged) {
                errorLogged = true;
                log("predict ram-roll guard ERROR (logged once) at=" + where + " " + t.getClass().getName());
            }
        }
    }

    // The by-name restore, cached per system runtime class (one burn class per engine build).
    private static Class<?> restoreOwner;
    private static MethodHandle restoreHandle;
    private static Class<?> restoreRefused;

    private Book book;
    final ShipAPI ship;
    private final ShipSystemAPI sys;
    private long wireId;
    /** The previous active read and the mirror note (noted in the plugin pass, cleared on EVERY frame). */
    private final LocalRamRollLaw.Memory memory;
    // Edge-scoped controller read capture (the MISSED row's f1 / f2).
    private ShipEngineControllerAPI edgeCtrl;
    private int edgeReads;
    private float edgeF1;
    private float edgeF2;

    private LocalRamRollGuard(Book book, ShipAPI ship, ShipSystemAPI sys, long wireId) {
        this.book = book;
        this.ship = ship;
        this.sys = sys;
        this.wireId = wireId;
        this.memory = new LocalRamRollLaw.Memory(sys.isActive());
    }

    /**
     * Installs the guard on {@code ship} once per hull (an existing guard is re-used, never doubled: a swept
     * hull that re-enters play, or a round reset that clears the faces' sets, keeps its one listener), and
     * records it as the own guard when {@code own}. A hull whose system cannot ram gets no listener. Called
     * from the engine faces' first-install branch only, never per frame.
     */
    static void ensure(Book book, ShipAPI ship, long wireId, boolean own) {
        if (book == null || ship == null) {
            return;
        }
        try {
            ShipSystemAPI sys = ship.getSystem();
            ShipSystemSpecAPI spec = sys != null ? sys.getSpecAPI() : null;
            if (spec == null || !LocalRamRollLaw.canRam(spec.getFlameoutOnImpactChance())) {
                return;
            }
            LocalRamRollGuard g = guardOn(ship);
            if (g == null) {
                g = new LocalRamRollGuard(book, ship, sys, wireId);
                ship.addListener(g);
                book.installs++;
            } else {
                g.book = book;
                g.wireId = wireId;
            }
            if (own) {
                book.ownHull = ship;
            }
        } catch (Throwable t) {
            book.error("install", t);
        }
    }

    /** The guard on {@code ship}'s own listener list, or null (no guard, or a null hull). */
    static LocalRamRollGuard guardOn(ShipAPI ship) {
        if (ship == null || !ship.hasListenerOfClass(LocalRamRollGuard.class)) {
            return null;
        }
        List<LocalRamRollGuard> found = ship.getListeners(LocalRamRollGuard.class);
        return found == null || found.isEmpty() ? null : found.get(0);
    }

    @Override
    public void advance(float amount) {
        try {
            int verdict = memory.frame(sys.isActive(), this);
            if (verdict != LocalRamRollLaw.NONE) {
                report(verdict);
            }
        } catch (Throwable t) {
            book.error("advance", t);
        } finally {
            edgeCtrl = null;
        }
    }

    /** The edge's count and its one capped log row (bounded tokens only: no entity name, no player text). */
    private void report(int verdict) {
        boolean own = book.ownHull == ship;
        String who = own ? "own" : "foe ship=" + wireId;
        String state = String.valueOf(sys.getState());
        long tick = book.lastCarriedTick;
        if (verdict == LocalRamRollLaw.YIELD) {
            // A replica's mirror yields too, so the count splits own / foe.
            if (own) {
                book.ownYielded++;
            } else {
                book.foeYielded++;
            }
            book.log("predict ram-roll YIELD @tick=" + tick + " who=" + who + " sysState=" + state);
        } else if (verdict == LocalRamRollLaw.CANCEL) {
            boolean restored = memory.lastRestored();
            if (own) {
                book.ownCancelled++;
            } else {
                book.foeCancelled++;
            }
            if (!restored) {
                book.restoreFailed++;
            }
            book.log("predict ram-roll CANCEL @tick=" + tick + " who=" + who + " sysState=" + state
                    + " restored=" + restored);
        } else {
            book.missed++;
            book.log("predict ram-roll MISSED @tick=" + tick + " who=" + who + " f1=" + edgeF1
                    + " f2=" + (edgeReads > 1 ? String.valueOf(edgeF2) : "n/a"));
        }
    }

    /**
     * On the edge only: a hulk, a dead ship or no controller is left alone; else the controller is captured.
     * So is a hull whose engine state the wire does not author right now (a hull that was own and is a
     * replica since a command transfer, on a kit whose replica engine lane only meters): with no lane to
     * bring the server's flameout, its local roll is the only one it has.
     */
    @Override
    public boolean skipEdge() {
        if (ship.isHulk() || !ship.isAlive()) {
            return true;
        }
        if (book.ownHull == ship ? !PredictKnobConfig.OWN_ENGINE_APPLY : !PredictKnobConfig.FOE_ENGINE_APPLY) {
            return true;
        }
        edgeCtrl = ship.getEngineController();
        edgeReads = 0;
        edgeF1 = Float.NaN;
        edgeF2 = Float.NaN;
        return edgeCtrl == null;
    }

    @Override
    public int chargeCode() {
        return OwnEngineStateLane.ownChargeCode(sys);
    }

    /** The law's controller read: the public disabled fraction, captured for the MISSED row. */
    @Override
    public float disabledFraction() {
        float f = edgeCtrl.computeDisabledFraction();
        if (edgeReads == 0) {
            edgeF1 = f;
        } else {
            edgeF2 = f;
        }
        edgeReads++;
        return f;
    }

    /**
     * The phase restore: the engine's own activation call on the system object (on the burn script: phase =
     * burning, nothing else), then the active read back. True = restored; false = the lookup or the call
     * failed, or the read stayed false (counted by the caller; the body stays cancelled). Called ONLY after a
     * CANCEL on a guarded hull: on another system class the same call fires the system. What keeps it there
     * is data plus the verdict, not a class check: only the burn class reads the spec's ram chance and rolls,
     * and a CANCEL needs a pending one-shot, which only that roll arms (the mirror's own yields). A modded
     * system that carries the chance in its data on another class would need a foreign flameout call in the
     * very frame of a false edge to reach this call.
     */
    @Override
    public boolean restorePhase() {
        try {
            Class<?> cls = sys.getClass();
            if (cls == restoreRefused) {
                return false;
            }
            if (restoreOwner != cls) {
                try {
                    restoreHandle = MethodHandles.publicLookup().findVirtual(cls, "useSystem",
                            MethodType.methodType(void.class));
                    restoreOwner = cls;
                } catch (Throwable t) {
                    restoreRefused = cls;
                    book.error("restore-lookup", t);
                    return false;
                }
            }
            restoreHandle.invoke(sys);
            return sys.isActive();
        } catch (Throwable t) {
            book.error("restore", t);
            return false;
        }
    }
}
