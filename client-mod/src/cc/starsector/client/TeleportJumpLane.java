package cc.starsector.client;

import cc.starsector.client.net.ClientGameplayEdgeEvent;
import cc.starsector.client.net.ServerEntityPose;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import org.lwjgl.util.vector.Vector2f;

/**
 * The TELEPORT-RECONCILE lane, knob {@code cc.predict.teleportReconcile} =
 * {@code off|meter|apply} (default {@code apply} since a live run
 * proved the lane 1:1 live). The defect it exists
 * for: a replica displacer replays the engine-native jump with a locally-derived dest ≠
 * the authoritative dest; two ~300u near-simultaneous displacements leave a 0..600u residual
 * straddling the 300u hatch ⇒ random snap-bounce or a ~155 u/s smear. Truth source = the GPEE
 * wire-v3 {@code SYSTEM_JUMP} marker (durable exactly-once; authoritative post-jump
 * destX/destY). {@code meter}: count markers/windows/fences, no policy change. {@code apply}:
 * D3 marker hard-snap + per-entity snap-only window (glide disabled exactly where
 * discontinuities live), D4 never-cycled heal ({@code forceState(OUT,0)} — the seed lane's
 * faithful path), the own-ship jump window ({@link #maintainOwnWindow}: opened by the kit's own
 * landing, hatch + step-rebase suspended, closed with one snap at the paired own marker) and a
 * teleport-class own system leaving the burst window ({@link #burstSelected}). Foe fence ticks
 * double as the interp arc's discontinuity fences (D6). Invalid values THROW at class load.
 *
 * <p>K16 extraction (the 9500-backstop payment, extraction-first):
 * knob statics, the SYSTEM_JUMP marker fold, the per-entity {@link JumpState} (previously split
 * across {@code RemoteEntity} fields and the plugin's 1v1/own twins), the D3(iii)/D5 predicates,
 * the D4 heal and the meter family live HERE; the plugin keeps body/state resolution at the
 * marker fold, the {@code jumpSnap} seam (D3 hard-snap re-uses {@code reconcilePosition}) and
 * thin per-frame relays (the {@link FoeInterpLane} isolation idiom).
 */
final class TeleportJumpLane {

    private static final String MODE = PredictReconcileCombatPlugin.PredictLane.parseMode(
            "cc.predict.teleportReconcile", System.getProperty("cc.predict.teleportReconcile", "apply"));
    static final boolean METER = !"off".equals(MODE);
    static final boolean APPLY = "apply".equals(MODE);
    /** D3 snap-only window tail past a FOE marker (server ticks ≈ OUT 0.5 s + jitter; a shared const).
     *  Foe replicas only: the own jump window never reads it (its own clock = {@link #failSafeTicks}). */
    private static final long SNAP_WINDOW_TICKS = 45L;
    /** D1 teleport-class system ids — mirror of the server detector's set (keep in lockstep).
     * Package-read by {@link SpawnSystemGate}'s seed gate as its
     * JSON-unreadable FALLBACK classifier (its primary is spec-type engine truth). */
    static final java.util.Set<String> TELEPORT_CLASS_SYSTEM_IDS =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "displacer", "displacer_degraded", "displacer_threat", "skimmer_drone",
                    "phaseteleporter"));
    /** Per-event log cap for the teleport lane (markers are rare — ~10/fight measured). */
    private static final int JUMP_LOG_MAX = 40;
    /** Cap of the one-row-a-jump own window log: its own budget, so markers and heals never starve it. */
    private static final int OWN_JUMP_LOG_MAX = 64;
    /** Seconds an own jump window stands with no marker met before the frame goes back to the hatch. */
    private static final double OWN_FAILSAFE_SECONDS = 0.75;
    /** "No own core tick this frame" (a torn or null age stamp, an absent own id, a core never folded). */
    static final long NO_CORE_TICK = Long.MIN_VALUE;
    /** The own system's phase as one frame reads it: not in a jump (idle, cooling, not teleport-class). */
    private static final int PHASE_IDLE = 0;
    /** Charging in: the kit has not jumped yet. */
    private static final int PHASE_IN = 1;
    /** Active past the charge-in: the kit has jumped. */
    private static final int PHASE_LANDED = 2;
    /** The system read threw this frame: no phase, no edge. */
    private static final int PHASE_UNREAD = -1;

    /**
     * What the own jump window asks of the plugin's own-ship reconcile on one frame.
     *
     */
    enum OwnJumpVerdict {
        /** An ordinary frame: hatch, glide and step-rebase run (a fail-safe expiry reads as this). */
        NONE,
        /** The window is open and its fence unmet: skip the own position reconcile and the step-rebase. */
        PATIENCE,
        /** The first own pose at or after the paired marker: snap onto it this frame, once. */
        CLOSE
    }

    /**
     * Per-replica teleport-jump state (K16: one holder per {@code RemoteEntity}, twins for the
     * 1v1 foe live in the lane). All fields are round-local; {@link #reset()} is the fresh-hull /
     * round-boundary law (fresh class read + fresh fences).
     */
    static final class JumpState {
        /** D1 — teleport-class latch (null until the bound replica's system id is read once). */
        Boolean teleportClass;
        /** D3/D6 — last SYSTEM_JUMP marker tick = the discontinuity fence (interp arc consumes). */
        long fenceTick = Long.MIN_VALUE;
        /** D3 — snap-only window end tick (markerTick + {@link #SNAP_WINDOW_TICKS}). */
        long snapOnlyUntilTick = Long.MIN_VALUE;
        /** D4 — marker applied; heal owed if the local system never cycled (consumed in maintain). */
        boolean healPending;

        void reset() {
            teleportClass = null;
            fenceTick = Long.MIN_VALUE;
            snapOnlyUntilTick = Long.MIN_VALUE;
            healPending = false;
        }
    }

    /** The D3 hard-snap seam back into the plugin ({@code reconcilePosition(body, x, y, 1, true)}). */
    private final PredictReconcileCombatPlugin plugin;

    // Meter family (cumulative per match; logged via logMeters, never reset mid-match).
    private int jumpMarkersOwn;        // own-ship SYSTEM_JUMP markers presented
    private int jumpMarkersFoe;        // foe/remote SYSTEM_JUMP markers presented
    private int jumpMarkersUnbound;    // markers with no bound local body at present time
    private int jumpSnapsApplied;      // apply: D3 marker hard-snaps to the authoritative dest
    private int jumpHealsApplied;      // apply: D4 forceState(OUT,0)+setAmmo never-cycled heals
    private int jumpSnapOnlyFrames;    // entity-frames reconciled under the D3 snap-only window
    private int jumpFacingSnapFrames;  // Facing snap hatch: direct facing sets on position-snapped frames
    private int jumpOwnPatienceFrames; // frames the own jump window stood open and unfenced
    private int jumpLogLines;          // capped per-marker log (JUMP_LOG_MAX)
    private int jumpOwnWindows;        // own jump windows opened (one a local landing)
    private int jumpOwnFenceCloses;    // windows closed by their paired marker (any mode)
    private int jumpOwnFenceSnaps;     // apply: marker closes whose one snap landed
    private int jumpOwnFailSafes;      // windows that ran out with no marker met (no snap)
    private int jumpOwnSuperseded;     // windows ended by the next jump's start
    private int jumpOwnMarkersIgnored; // own markers that paired with no jump (counted, never applied)
    private int jumpOwnMarkersSkipped; // own markers taken as an ended window's late marker (never paired)
    private int jumpOwnChainHoldFrames; // frames held with no window open, for a window the next jump's start ended untrued
    private int ownJumpRowLines;       // capped one-row-a-jump log (OWN_JUMP_LOG_MAX)
    /** The own system's phase on the previous read frame (the edge detector's memory). */
    private int ownPrevPhase = PHASE_IDLE;
    /** A jump is open for pairing: from its first active frame until its window ends, or the system idles with none. */
    private boolean ownJumpPairing;
    /** Frame snapshot tick of the jump's first active frame: a marker must be ABOVE it to be this jump's. */
    private long ownJumpActTick = Long.MIN_VALUE;
    /** The window is open: the kit landed, and neither its marker nor the fail-safe has closed it. */
    private boolean ownWindowOpen;
    /** Frame snapshot tick of the kit's landing (the fail-safe clock's zero). */
    private long ownLandTick = Long.MIN_VALUE;
    /** The kit's landing point (NaN when the location read failed). */
    private float ownLandX = Float.NaN;
    private float ownLandY = Float.NaN;
    /** The paired own marker's tick: held before the landing, armed from it ({@code MIN_VALUE} = none). */
    private long ownFenceTick = Long.MIN_VALUE;
    /** The paired own marker's authoritative landing (NaN = no marker paired). */
    private float ownFenceDestX = Float.NaN;
    private float ownFenceDestY = Float.NaN;
    /**
     * Own markers still in flight for windows the NEXT jump's start ended before any marker paired
     * (a round trip longer than the gap between two own jumps: a chained skimmer on a slow link).
     * Such a marker's tick can sit above the new jump's first active tick, so the tick rule alone
     * would pair it with the new jump and close that window on a pose from before its landing: a
     * snap back a whole jump. While this count is above 0 the next own marker is taken as the ended
     * window's and never pairs ({@link #pairOwnMarker}). Its wrong guess (the ended jump was refused
     * or its marker lost, so the marker skipped was the new jump's) costs one fail-safe close, never
     * a wrong snap; a fail-safe close, the own-life end and the round reset clear it, and with no
     * window open it runs out one fail-safe span after its last increment ({@link #ownOwedTick}).
     * The kit lane's named bound, built as a count so a chain of three holds.
     * <p>ITS BOUNDS, restated: two own jumps can start
     * 0.25 s apart (the Skimmer's charge-down, cooldown 0), so the count is live on any round trip
     * above 0.25 s; past a round trip of about 0.75 s (the fail-safe span, which clears the count) a
     * late marker can still pair with the next jump and close it on a pose from before its landing;
     * and inside a chain one wrong skip shifts every later marker by one jump, so each later window
     * of that chain runs to its fail-safe.
     */
    private int ownMarkersOwed;
    /** Frame tick of the last increment of {@link #ownMarkersOwed} (its own clock when no window is open). */
    private long ownOwedTick = Long.MIN_VALUE;
    /**
     * The window the latest jump start ended before its marker was met (a chained skimmer whose
     * round trip is longer than the 0.25 s between a landing and the next press). The server's own
     * pose still shows the ship BEFORE that landing, so through the next charge-in the hatch and the
     * glide would haul the ship back a whole jump, then redo it. While this stands and no window is
     * open the frame is {@link OwnJumpVerdict#PATIENCE} ({@link #holdForEndedWindow}). It ends when
     * the own pose's core tick reaches that window's marker ({@link #ownEndedFenceTick}), when that
     * window's own fail-safe span runs out, at the next marker close or fail-safe, at the own-life
     * end and at the round reset.
     */
    private boolean ownEndedUntrued;
    /** That window's landing tick (its fail-safe clock's zero). */
    private long ownEndedLandTick = Long.MIN_VALUE;
    /** That window's marker tick: its paired fence, or its owed marker once presented ({@code MIN_VALUE} = in flight). */
    private long ownEndedFenceTick = Long.MIN_VALUE;
    /** A marker close whose snap size and facing the plugin's fence site still owes ({@link #noteOwnFenceClose}). */
    private boolean ownCloseOwed;
    /** That close's row head (null past the log cap). */
    private String ownCloseRowHead;
    /** D3/D6 1v1 twins of the per-entity {@link JumpState} (registry entities carry their own). */
    private long foeJumpFenceTick = Long.MIN_VALUE;
    private long foeSnapOnlyUntilTick = Long.MIN_VALUE;
    private boolean foeJumpHealPending;
    /**
     * The wire-bound landing: binds the kit's own displacer landing to the server's, derived from the own
     * wire rows. It reads this frame's own edges below and the paired marker; its row closes with the own
     * jump.
     */
    final OwnJumpBindLane ownBind;
    /** This frame's own edges, for {@link #ownBind}: the charge-in started, the kit landed, the live phase is IN. */
    private boolean ownStartFrame;
    private boolean ownLandFrame;
    private boolean ownInFrame;

    TeleportJumpLane(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
        this.ownBind = new OwnJumpBindLane(plugin, this);
    }

    /**
     * Present a {@code SYSTEM_JUMP} marker (GPEE wire v3): the server detector's
     * IN→{ACTIVE,OUT} teleport-class edge carrying the authoritative post-jump destination. Foe leg
     * (D3): stamp the entity's discontinuity fence + snap-only window, then under {@code apply}
     * hard-snap the replica to the dest (velocity/facing stay with the replica's own replayed jump —
     * D4 allow-then-pin; the pose lane refines next frame) and arm the never-cycled heal. Own leg:
     * the marker never snaps here — it is paired by tick with the jump in progress
     * ({@link #pairOwnMarker}) and closes that jump's window ({@link #maintainOwnWindow}); an unpaired
     * own marker is counted and ignored. Held-until-due by the plugin's drain, so the fold
     * lands at T_s ≥ T like every edge; a marker with no bound local body is counted, never guessed.
     *
     * @param body  the resolved local body (null for the own leg and unbound markers — plugin context)
     * @param state the per-entity holder (registry shape), or null on the 1v1 shape (lane twins)
     */
    void presentSystemJump(ClientGameplayEdgeEvent event, boolean own, ShipAPI body, JumpState state) {
        if (!METER) {
            return; // lane off — the event still hit the plugin's capped eventReplay log
        }
        if (own) {
            jumpMarkersOwn++;
            pairOwnMarker(event.simTick(), event.destX(), event.destY());
            body = null; // the own leg never snaps here — the own jump window closes on its paired marker
        } else if (body == null) {
            jumpMarkersUnbound++;
            return;
        } else if (state != null) {
            jumpMarkersFoe++;
            state.fenceTick = event.simTick();
            state.snapOnlyUntilTick = event.simTick() + SNAP_WINDOW_TICKS;
            if (APPLY) {
                state.healPending = true;
            }
        } else {
            jumpMarkersFoe++;
            foeJumpFenceTick = event.simTick();
            foeSnapOnlyUntilTick = event.simTick() + SNAP_WINDOW_TICKS;
            if (APPLY) {
                foeJumpHealPending = true;
            }
        }
        if (body != null && APPLY) {
            plugin.jumpSnap(body, event.destX(), event.destY());
            jumpSnapsApplied++;
        }
        if (jumpLogLines < JUMP_LOG_MAX) {
            jumpLogLines++;
            PilotWatchLog.info("predict teleport jump marker #" + jumpLogLines + ": entity="
                    + event.entityId() + (own ? " (OWN)" : "") + " tick=" + event.simTick()
                    + " dest=(" + event.destX() + "," + event.destY() + ")"
                    + " mode=" + MODE
                    + (body != null && APPLY ? " SNAPPED" : ""));
        }
    }

    /** Is this hull's primary system in the teleport class? Fail-soft {@code false}. */
    static boolean teleportClassOf(ShipAPI ship) {
        Boolean cls = classifyOrNull(ship);
        return cls != null && cls.booleanValue();
    }

    /** The D1 classify core: a clean read returns TRUE/FALSE; a THROW returns {@code null} so the
     * registry cache ({@link #snapOnly(ShipAPI, JumpState, long)}) never latches a throw-derived
     * FALSE (1290 (83) CL-9 — the fresh-per-frame callers treat null as not-teleport-class). */
    private static Boolean classifyOrNull(ShipAPI ship) {
        try {
            ShipSystemAPI sys = ship != null ? ship.getSystem() : null;
            return Boolean.valueOf(sys != null && sys.getId() != null
                    && TELEPORT_CLASS_SYSTEM_IDS.contains(sys.getId()));
        } catch (Throwable ignore) {
            // 1290 (81) R3: a throwing classify means the snap-only window never engages — the
            // jump-smear this lane exists to kill returns for that entity, silently.
            FallbackAnnounce.announceOnce("r3-teleport-classify-threw", "teleportClassOf threw "
                    + ignore.getClass().getSimpleName() + " -> treated not-teleport-class");
            return null;
        }
    }

    /**
     * The snap-only window predicate for one registry replica: teleport-class
     * (D1-latched here on first consult) AND (local system inside its jump window ({@code isActive()}
     * = IN|ACTIVE|OUT) OR within {@link #SNAP_WINDOW_TICKS} of a marker). Inside it the plugin's
     * {@code reconcilePosition} glide branch is disabled — errors snap regardless of magnitude,
     * killing the smear exactly where discontinuities live; ordinary combat glide untouched.
     * {@code meter} counts the frames; only {@code apply} returns true.
     */
    boolean snapOnly(ShipAPI ship, JumpState state, long simTick) {
        if (state.teleportClass == null) {
            Boolean cls = classifyOrNull(ship);
            if (cls == null) {
                // 1290 (83) CL-9: classify threw — not-teleport-class for THIS frame only; the
                // latch stays empty so the next frame re-derives instead of fossilizing FALSE.
                return false;
            }
            state.teleportClass = cls;
        }
        return snapOnly(ship, state.teleportClass.booleanValue(), state.snapOnlyUntilTick, simTick);
    }

    /** The 1v1 twin of {@link #snapOnly(ShipAPI, JumpState, long)} — class read fresh per frame
     *  (the pre-K16 single-foe behavior, verbatim), window off the lane's twins. */
    boolean foeSnapOnly(ShipAPI foeShip, long simTick) {
        return snapOnly(foeShip, teleportClassOf(foeShip), foeSnapOnlyUntilTick, simTick);
    }

    private boolean snapOnly(ShipAPI ship, boolean teleportClass, long snapOnlyUntilTick,
            long simTick) {
        if (!METER || !teleportClass) {
            return false;
        }
        boolean inWindow = simTick <= snapOnlyUntilTick;
        if (!inWindow) {
            try {
                ShipSystemAPI sys = ship != null ? ship.getSystem() : null;
                inWindow = sys != null && sys.isActive();
            } catch (Throwable ignore) {
                return false;
            }
        }
        if (!inWindow) {
            return false;
        }
        jumpSnapOnlyFrames++;
        return APPLY;
    }

    /** The 1v1 foe's D6 discontinuity fence (registry replicas read {@code state.fenceTick}). */
    long foeFenceTick() {
        return foeJumpFenceTick;
    }

    /**
     * Consume a pending never-cycled heal for a registry replica (call on FRESH
     * frames only, where the pose's v8 scalars are at hand): a marker applied while the LOCAL
     * system never cycled this window (state IDLE|COOLDOWN — missed press / no charges) re-syncs
     * via the seed lane's faithful path ({@code forceState(OUT, 0)} = a just-opened OUT window,
     * + {@code setAmmo}), so post-jump OUT visuals still present. A locally-cycled system
     * (IN|ACTIVE|OUT) is the D4 allow-then-pin happy path — nothing to heal. No v8 tier on this
     * frame yet ⇒ the debt stays pending, retried on a later fresh frame (the seed-lane contract).
     */
    void maintainHeal(JumpState state, ShipAPI ship, ServerEntityPose pose, long simTick) {
        if (state.healPending && consumeHeal(ship, pose, simTick)) {
            state.healPending = false;
        }
    }

    /** The 1v1 twin of {@link #maintainHeal} (call on FRESH frames only). */
    void maintainFoeHeal(ShipAPI foeShip, ServerEntityPose pose, long simTick) {
        if (foeJumpHealPending && consumeHeal(foeShip, pose, simTick)) {
            foeJumpHealPending = false;
        }
    }

    /** @return true when the pending heal is CONSUMED (applied or moot); false = retry later. */
    private boolean consumeHeal(ShipAPI ship, ServerEntityPose pose, long simTick) {
        if (ship == null || pose == null || !ship.isAlive()) {
            return true; // body gone — the heal is moot
        }
        if (!pose.hasSystemState()) {
            return false;
        }
        try {
            ShipSystemAPI sys = ship.getSystem();
            if (sys == null) {
                return true;
            }
            ShipSystemAPI.SystemState state = sys.getState();
            if (state != ShipSystemAPI.SystemState.IDLE
                    && state != ShipSystemAPI.SystemState.COOLDOWN) {
                return true; // locally cycled — the marker snap already pinned it (happy path)
            }
            sys.forceState(ShipSystemAPI.SystemState.OUT, 0f);
            int authAmmo = pose.systemAmmo();
            if (authAmmo >= 0 && authAmmo != sys.getAmmo()) {
                sys.setAmmo(authAmmo);
            }
            jumpHealsApplied++;
            if (jumpLogLines < JUMP_LOG_MAX) {
                jumpLogLines++;
                PilotWatchLog.info("predict teleport jump HEAL @tick=" + simTick + " sysId="
                        + sys.getId() + " local=" + state + " -> forceState(OUT,0)"
                        + (authAmmo >= 0 ? " ammo=" + authAmmo : "")
                        + " (never-cycled window, D4)");
            }
            return true;
        } catch (Throwable ignore) {
            return true; // fail-soft one-shot: never retry-spam (the seed-lane discipline)
        }
    }

    /**
     * The own jump window, once a fed frame with a live own ship. Both engines run the REAL system (the
     * server replays the press), so the kit lands first and the server's landing shows about a round
     * trip later; between the two the hatch, the glide and the step-rebase would correct a displacement
     * that is merely early. The window therefore:
     * <ul>
     * <li>OPENS on the kit's own landing only: the first frame the own teleport-class system reads
     *     active in a state other than IN, after a frame that read IN or not active. During the
     *     charge-in nothing is suspended (but for a window ended untrued, below), and a window that
     *     ended is not re-opened through OUT.</li>
     * <li>is PAIRED by tick with the one marker that names this jump ({@link #pairOwnMarker}); the
     *     pairing reference, the jump's first active frame, is recorded here.</li>
     * <li>CLOSES on the first frame whose own pose carries a core tick at or after the paired marker's
     *     tick. The clock is the own pose's own stamp, never the frame tick: a held own pose rides
     *     under an advanced frame tick, and a snap onto it would land on pre-jump geometry.
     *     {@link #NO_CORE_TICK} reads "not yet". A fence already met on the landing frame closes there.</li>
     * <li>FAILS SAFE with no snap {@link #failSafeTicks} after the landing when no marker was met (a
     *     refused jump, a lost marker): the ordinary hatch and glide own that frame.</li>
     * </ul>
     * A next jump starting under an open window ends it (counted apart), unless this frame's own pose
     * already meets its marker: then it closes first, and the jump starts on the same frame. A window
     * so ended with its marker unmet keeps the frames after it suspended until that marker is met or
     * its own fail-safe span runs out ({@link #ownEndedUntrued}): the server's pose is still the one
     * from before its landing. {@code meter} runs the same state, counts and prints, and returns
     * {@link OwnJumpVerdict#NONE} always; only {@code apply} suspends and snaps.
     * The ended-window hold and the close ahead of the next
     * jump's start
     *
     * @param frameTick   the frame's snapshot tick (server sim ticks, round-local)
     * @param ownCoreTick the own pose's core tick off the frame's age stamp, or {@link #NO_CORE_TICK}
     */
    OwnJumpVerdict maintainOwnWindow(ShipAPI own, long frameTick, long ownCoreTick) {
        return maintainOwnWindow(own, frameTick, ownCoreTick, 0);
    }

    /**
     * {@link #maintainOwnWindow(ShipAPI, long, long)} with the tick rate handed in.
     *
     * @param ticksPerSecond the served tick rate (above 0), or 0 = read the served rate, and only on
     *                       a frame that has a window open, an ended window held or a marker owed
     */
    OwnJumpVerdict maintainOwnWindow(ShipAPI own, long frameTick, long ownCoreTick, int ticksPerSecond) {
        if (!METER) {
            return OwnJumpVerdict.NONE;
        }
        if (ownCloseOwed) {
            noteOwnFenceClose(false, Float.NaN, Float.NaN); // the fence site never reported: the row closes unsnapped
        }
        ownStartFrame = ownLandFrame = ownInFrame = false; // this frame's edges start unset
        boolean closed = false;
        String closedHead = null;
        int phase = ownPhase(own);
        if (phase != PHASE_UNREAD) {
            int prev = ownPrevPhase;
            ownPrevPhase = phase;
            ownInFrame = phase == PHASE_IN;
            if (phase != PHASE_IDLE && (prev == PHASE_IDLE || (phase == PHASE_IN && prev == PHASE_LANDED))) {
                // A jump starts on its first active frame: the pairing reference, and a clean fence.
                if (ownWindowOpen && ownFenceMet(ownCoreTick)) {
                    // The open window's marker is met on this very frame: it closes, it is not superseded.
                    closed = true;
                    closedHead = closeOwnWindowAtFence(frameTick);
                } else if (ownWindowOpen) {
                    jumpOwnSuperseded++;
                    ownEndedUntrued = true; // the server's pose is still the one from before this landing
                    ownEndedLandTick = ownLandTick;
                    ownEndedFenceTick = ownFenceTick;
                    if (ownFenceTick == Long.MIN_VALUE) {
                        ownMarkersOwed++; // its marker is still in flight: the next own marker is that jump's
                        ownOwedTick = frameTick;
                    }
                    logOwnRow(ownRowHead(frameTick), Float.NaN, Float.NaN, "superseded");
                    endOwnWindow();
                }
                ownJumpPairing = true;
                ownJumpActTick = frameTick;
                ownStartFrame = true;
                clearOwnFence();
            } else if (phase == PHASE_IDLE && !ownWindowOpen) {
                ownJumpPairing = false; // the system idled with no window open: no jump left to pair
                clearOwnFence();
            }
            if (phase == PHASE_LANDED && prev != PHASE_LANDED) {
                openOwnWindow(own, frameTick);
                ownLandFrame = true; // after the window recorded the kit's own landing
            }
        }
        if (closed && ownWindowOpen) {
            // The kit landed its NEXT jump on the frame the marker was met (one frame spanned the whole
            // charge-in): a snap onto the landing before it would haul the ship back a jump. The close
            // is counted and printed unsnapped, and the fresh window owns the frame.
            logOwnRow(closedHead, Float.NaN, Float.NaN, "marker");
            closed = false;
        }
        if (!closed) {
            if (!ownWindowOpen) {
                return holdForEndedWindow(frameTick, ownCoreTick, ticksPerSecond);
            }
            if (ownFenceMet(ownCoreTick)) {
                closed = true;
                closedHead = closeOwnWindowAtFence(frameTick);
            }
        }
        if (closed) {
            if (!APPLY) {
                logOwnRow(closedHead, Float.NaN, Float.NaN, "marker"); // meter: counted and printed, nothing snapped
                return OwnJumpVerdict.NONE;
            }
            ownCloseOwed = true;
            ownCloseRowHead = closedHead;
            return OwnJumpVerdict.CLOSE;
        }
        long failSafe = failSafeTicks(ticksPerSecond > 0 ? ticksPerSecond : servedTicksPerSecond());
        // A frame tick below the landing tick = the tick space restarted under the window: it ends too.
        if (frameTick < ownLandTick || frameTick - ownLandTick >= failSafe) {
            jumpOwnFailSafes++;
            ownMarkersOwed = 0; // nothing came for a whole fail-safe span: an owed marker is taken as lost
            ownEndedUntrued = false; // and an ended window's hold runs out with it
            logOwnRow(ownRowHead(frameTick), Float.NaN, Float.NaN, "fail-safe");
            endOwnWindow();
            return OwnJumpVerdict.NONE;
        }
        jumpOwnPatienceFrames++;
        return APPLY ? OwnJumpVerdict.PATIENCE : OwnJumpVerdict.NONE;
    }

    /** The paired marker is met: the own pose's core tick stands at or after its tick. */
    private boolean ownFenceMet(long ownCoreTick) {
        return ownFenceTick != Long.MIN_VALUE && ownCoreTick != NO_CORE_TICK && ownCoreTick >= ownFenceTick;
    }

    /** A marker close: counted, the window ended and an ended window's hold with it (the own pose
     *  stands past every earlier landing). Returns the jump's row head (null past the row cap). */
    private String closeOwnWindowAtFence(long frameTick) {
        jumpOwnFenceCloses++;
        String head = ownRowHead(frameTick);
        endOwnWindow();
        ownEndedUntrued = false;
        return head;
    }

    /**
     * A frame with no window open. {@link OwnJumpVerdict#PATIENCE} while the window the latest jump
     * start ended is untrued ({@link #ownEndedUntrued}): its marker unmet by the own pose's core tick
     * and its own fail-safe span not yet run out. The owed-marker count runs out here too, one
     * fail-safe span after its last increment: no window is left to fail safe for it (a charge-in
     * that never landed). The tick rate is read only on a frame that holds either.
     *
     */
    private OwnJumpVerdict holdForEndedWindow(long frameTick, long ownCoreTick, int ticksPerSecond) {
        if (!ownEndedUntrued && ownMarkersOwed == 0) {
            return OwnJumpVerdict.NONE;
        }
        long failSafe = failSafeTicks(ticksPerSecond > 0 ? ticksPerSecond : servedTicksPerSecond());
        if (ownMarkersOwed > 0 && (frameTick < ownOwedTick || frameTick - ownOwedTick >= failSafe)) {
            ownMarkersOwed = 0;
        }
        if (!ownEndedUntrued) {
            return OwnJumpVerdict.NONE;
        }
        boolean trued = ownEndedFenceTick != Long.MIN_VALUE && ownCoreTick != NO_CORE_TICK
                && ownCoreTick >= ownEndedFenceTick;
        if (trued || frameTick < ownEndedLandTick || frameTick - ownEndedLandTick >= failSafe) {
            ownEndedUntrued = false; // the own pose carries that landing, or its span ran out: the glide owns the frame
            return OwnJumpVerdict.NONE;
        }
        jumpOwnChainHoldFrames++;
        return APPLY ? OwnJumpVerdict.PATIENCE : OwnJumpVerdict.NONE;
    }

    /**
     * Pair one own marker with the jump in progress, by tick. A marker ABOVE the jump's first active
     * frame tick is this jump's: its server landing follows the press the kit sent on that frame,
     * and an earlier jump's marker was due before it. It is HELD while the kit has not landed (the
     * marker drain runs ahead of the own block, so a short link or a slow frame can present it on or
     * before the landing frame) and ARMED from the landing on. Every other own marker (no jump in
     * progress, the window already ended, a tick at or below the reference or the fence already
     * paired) is counted and never closes a window: applied to a later landing it would snap the ship
     * back a whole jump. Of two markers that both pair, the later tick stands and the earlier is
     * counted ignored.
     * <p>Ahead of the tick rule: while a window ended by the next jump's start still has its marker in
     * flight ({@link #ownMarkersOwed}), the marker presented is that window's: counted skipped, never
     * paired, whatever its tick.
     */
    private void pairOwnMarker(long markerTick, float destX, float destY) {
        if (ownMarkersOwed > 0) {
            ownMarkersOwed--;
            jumpOwnMarkersSkipped++;
            if (ownMarkersOwed == 0 && ownEndedUntrued) {
                ownEndedFenceTick = markerTick; // the last marker owed is the latest ended window's: its hold ends at this tick
            }
            return;
        }
        if (!ownJumpPairing || markerTick <= ownJumpActTick || markerTick <= ownFenceTick) {
            jumpOwnMarkersIgnored++;
            return;
        }
        if (ownFenceTick != Long.MIN_VALUE) {
            jumpOwnMarkersIgnored++; // the displaced earlier pairing
        }
        ownFenceTick = markerTick;
        ownFenceDestX = destX;
        ownFenceDestY = destY;
        ownBind.notePairedMarker(destX, destY); // the landing law's meter
    }

    /**
     * The plugin's fence site reports the closing frame's outcome: whether the one snap landed, its
     * size (the residual before it) and the own facing difference against the wire. Counts the
     * landed snap and prints the jump's row.
     *
     * @param snapSu        su, 0 or above; printed NaN when no snap landed
     * @param facingDiffDeg degrees in [0, 180] ({@link #facingDiffDeg}); NaN = unread
     */
    void noteOwnFenceClose(boolean snapped, float snapSu, float facingDiffDeg) {
        if (!ownCloseOwed) {
            return;
        }
        ownCloseOwed = false;
        String head = ownCloseRowHead;
        ownCloseRowHead = null;
        if (snapped) {
            jumpOwnFenceSnaps++;
        }
        logOwnRow(head, snapped ? snapSu : Float.NaN, facingDiffDeg, "marker");
    }

    /**
     * The fail-safe span in server ticks: a pure function of the served rate, never a raw tick
     * count (the rate is operator-set, 10 to 600 Hz).
     */
    static long failSafeTicks(int ticksPerSecond) {
        return Math.round(OWN_FAILSAFE_SECONDS * ticksPerSecond);
    }

    /**
     * The own pose's core tick off the frame's ONE age stamp: {@link #NO_CORE_TICK} for a null
     * stamp, a stamp of another tick than the frame's snapshot (torn) or an own id the stamp does
     * not list; else the tick the own core pose last folded at (which stays behind the frame tick
     * while a dropped own delta holds the last pose).
     */
    static long ownCoreTick(PredictReconcileCombatPlugin.AgeStamp ages, long frameTick, long ownEntityId) {
        if (ages == null || ages.simTick() != frameTick) {
            return NO_CORE_TICK;
        }
        cc.starsector.client.net.SnapshotChunkMerger.TierTicks own = ages.byId(ownEntityId);
        return own != null ? own.coreTick() : NO_CORE_TICK;
    }

    /**
     * The burst-window selection law: the latch selects the weak tether, the step-rebase
     * suppression and the escape freeze only for a system that is NOT teleport-class. A burst is a
     * ramp both sims run off the same script; a teleport is one discontinuity the own jump window
     * trues at the server's marker.
     */
    static boolean burstSelected(boolean latchLive, boolean teleportClass) {
        return latchLive && !teleportClass;
    }

    /** The teleport-class input of {@link #burstSelected} for the own ship: {@code apply} only, so
     *  {@code meter} and {@code off} leave the latch's three readers exactly as they were. */
    static boolean ownLeavesBurst(ShipAPI own) {
        return APPLY && teleportClassOf(own);
    }

    /**
     * The ONE burst-window predicate behind the plugin's weak tether, its step-rebase suppression
     * and its escape freeze: the burst latch is live AND the own system is not teleport-class
     * ({@link #burstSelected}). Standing down through the latch's tail after a teleport left the
     * whole post-jump residual to the weak tether. The latch itself and its raw meters are
     * untouched, and a burst movement system reads exactly as before; the class read runs only
     * while the latch is live.
     */
    boolean burstWindowLive(ShipAPI own, long simTick) {
        boolean latchLive = PredictKnobConfig.BURST_EXEMPT_ENABLED
                && BurstWindowLaw.live(simTick, plugin.burstUntilTick);
        return burstSelected(latchLive, latchLive && ownLeavesBurst(own));
    }

    /**
     * Re-seed the plugin's step-rebase baseline onto this frame's authoritative velocity, as the
     * detector's own {@code finally} does: the next compare then starts from this pose (a compare
     * at this same tick is skipped by the detector's tick guard), and a closing frame the detector
     * does not run on leaves no blind frame behind. A non-finite velocity un-arms the baseline
     * instead (the round-reset shape): the next fresh frame seeds it with no compare.
     *
     */
    void reseedStepBaseline(ServerEntityPose ownPose, long simTick) {
        float authVx = ownPose.velX();
        float authVy = ownPose.velY();
        if (Float.isFinite(authVx) && Float.isFinite(authVy)) {
            plugin.prevAuthVelX = authVx;
            plugin.prevAuthVelY = authVy;
            plugin.prevAuthVelSimTick = simTick;
        } else {
            plugin.prevAuthVelX = Float.NaN;
            plugin.prevAuthVelY = Float.NaN;
            plugin.prevAuthVelSimTick = Long.MIN_VALUE;
        }
    }

    /** The absolute difference of two facings in degrees, wrapped to [0, 180]; NaN in, NaN out. */
    static float facingDiffDeg(float a, float b) {
        float d = Math.abs(a - b) % 360f;
        return d > 180f ? 360f - d : d;
    }

    /** One frame's read of the own system: teleport-class and active, split at the charge-in. A
     *  throwing read is announced once and yields no phase, so no edge is derived from it. */
    private static int ownPhase(ShipAPI own) {
        try {
            Boolean cls = classifyOrNull(own);
            if (cls == null) {
                return PHASE_UNREAD;
            }
            if (!cls.booleanValue()) {
                return PHASE_IDLE;
            }
            ShipSystemAPI sys = own.getSystem();
            if (sys == null || !sys.isActive()) {
                return PHASE_IDLE;
            }
            return sys.getState() == ShipSystemAPI.SystemState.IN ? PHASE_IN : PHASE_LANDED;
        } catch (Throwable ignore) {
            FallbackAnnounce.announceOnce("teleport-own-phase-threw", "own system read threw "
                    + ignore.getClass().getSimpleName() + " -> no own jump edge this frame");
            return PHASE_UNREAD;
        }
    }

    /** The served tick rate, read per call; a throwing read (a bad operator value) is announced once
     *  and reads the default rate, so the fail-safe stays finite. */
    private static int servedTicksPerSecond() {
        try {
            return ServerTickRate.ticksPerSecond();
        } catch (Throwable ignore) {
            FallbackAnnounce.announceOnce("teleport-own-tickrate-threw", "tick rate read threw "
                    + ignore.getClass().getSimpleName() + " -> own jump fail-safe at the default rate");
            return ServerTickRate.DEFAULT_TICKS_PER_SECOND;
        }
    }

    /** The kit landed: the window opens, stamped with the frame tick and the kit's landing point. */
    private void openOwnWindow(ShipAPI own, long frameTick) {
        ownWindowOpen = true;
        ownLandTick = frameTick;
        ownLandX = Float.NaN;
        ownLandY = Float.NaN;
        jumpOwnWindows++;
        try {
            Vector2f loc = own.getLocation();
            if (loc != null) {
                ownLandX = loc.x;
                ownLandY = loc.y;
            }
        } catch (Throwable ignore) {
            FallbackAnnounce.announceOnce("teleport-own-landing-unread", "own location read threw "
                    + ignore.getClass().getSimpleName() + " -> the jump row prints no kit landing");
        }
    }

    /** The window ends (marker, fail-safe or a next jump): pairing stops and the fence clears with it. */
    private void endOwnWindow() {
        ownWindowOpen = false;
        ownJumpPairing = false;
        clearOwnFence();
    }

    private void clearOwnFence() {
        ownFenceTick = Long.MIN_VALUE;
        ownFenceDestX = Float.NaN;
        ownFenceDestY = Float.NaN;
    }

    /**
     * The head of the one row a closed window prints, numbers only (no text off the wire): the
     * jump's first active tick, the landing tick, the paired marker's tick, the kit's landing, the
     * server's landing, their distance in su and the ticks from the landing to the close. A value
     * with no source on this close prints NaN. Null past the row cap.
     */
    private String ownRowHead(long closeTick) {
        if (ownJumpRowLines >= OWN_JUMP_LOG_MAX) {
            return null;
        }
        ownJumpRowLines++;
        float ex = ownFenceDestX - ownLandX;
        float ey = ownFenceDestY - ownLandY;
        return "predict teleport own-jump #" + ownJumpRowLines + ": act=" + ownJumpActTick
                + " land=" + ownLandTick
                + " marker=" + (ownFenceTick == Long.MIN_VALUE ? "NaN" : Long.toString(ownFenceTick))
                + " kit=(" + ownLandX + "," + ownLandY + ")"
                + " dest=(" + ownFenceDestX + "," + ownFenceDestY + ")"
                + " err=" + (float) Math.sqrt(ex * ex + ey * ey)
                + " ticks=" + (closeTick - ownLandTick);
    }

    /** Prints a closed window's row: the head, the snap's size in su, the facing difference in
     *  degrees and the fixed close token ({@code marker}, {@code fail-safe} or {@code superseded}). */
    private void logOwnRow(String head, float snapSu, float facingDiffDeg, String closedBy) {
        if (head == null) {
            return;
        }
        PilotWatchLog.info(head + " snap=" + snapSu + " dFacing=" + facingDiffDeg
                + " closed=" + closedBy + " mode=" + MODE);
    }

    // This frame's own edges, read by the landing binder right after this frame's window pass.
    boolean ownChargeStartedThisFrame() {
        return ownStartFrame;
    }

    boolean ownLandedThisFrame() {
        return ownLandFrame;
    }

    boolean ownInThisFrame() {
        return ownInFrame;
    }

    // The own window's state and counts, read-only (the contract rows read them).
    boolean ownWindowOpen() {
        return ownWindowOpen;
    }

    boolean ownJumpPairing() {
        return ownJumpPairing;
    }

    long ownJumpActTick() {
        return ownJumpActTick;
    }

    long ownLandTick() {
        return ownLandTick;
    }

    long ownFenceTick() {
        return ownFenceTick;
    }

    float ownFenceDestX() {
        return ownFenceDestX;
    }

    float ownFenceDestY() {
        return ownFenceDestY;
    }

    int ownWindows() {
        return jumpOwnWindows;
    }

    int ownFenceCloses() {
        return jumpOwnFenceCloses;
    }

    int ownFenceSnaps() {
        return jumpOwnFenceSnaps;
    }

    int ownFailSafes() {
        return jumpOwnFailSafes;
    }

    int ownSuperseded() {
        return jumpOwnSuperseded;
    }

    int ownMarkersIgnored() {
        return jumpOwnMarkersIgnored;
    }

    int ownPatienceFrames() {
        return jumpOwnPatienceFrames;
    }

    int ownMarkersSkipped() {
        return jumpOwnMarkersSkipped;
    }

    int ownMarkersOwed() {
        return ownMarkersOwed;
    }

    int ownChainHoldFrames() {
        return jumpOwnChainHoldFrames;
    }

    /** Facing snap hatch touchpoint — the plugin's reconcileFoeTo counts its direct facing sets. */
    void noteFacingSnapFrame() {
        jumpFacingSnapFrames++;
    }

    /** Round boundary — the 1v1 twins and the whole own jump state clear (fences/windows are round-local;
     *  per-entity holders reset via {@link JumpState#reset()} in the plugin's registry loop). */
    void resetRound() {
        foeJumpFenceTick = Long.MIN_VALUE;
        foeSnapOnlyUntilTick = Long.MIN_VALUE;
        foeJumpHealPending = false;
        clearOwnJump();
    }

    /**
     * The own life ended (no own hull, or no live own row): the window, the pairing and the fence
     * end with it, so a marker or a landing of the dead hull never closes a window of the next one.
     * Runs every frame the own row is not live: field writes only, bar an owed window row and an open
     * jump's landing row ({@link OwnJumpBindLane}), each printed once.
     *
     */
    void endOwnLife() {
        clearOwnJump();
    }

    private void clearOwnJump() {
        if (ownCloseOwed) {
            noteOwnFenceClose(false, Float.NaN, Float.NaN); // an owed row is never dropped
        }
        ownPrevPhase = PHASE_IDLE;
        ownJumpPairing = false;
        ownJumpActTick = Long.MIN_VALUE;
        ownWindowOpen = false;
        ownLandTick = Long.MIN_VALUE;
        ownLandX = Float.NaN;
        ownLandY = Float.NaN;
        ownMarkersOwed = 0;
        ownOwedTick = Long.MIN_VALUE;
        ownEndedUntrued = false;
        ownEndedLandTick = Long.MIN_VALUE;
        ownEndedFenceTick = Long.MIN_VALUE;
        clearOwnFence();
        ownStartFrame = ownLandFrame = ownInFrame = false;
        ownBind.clear();
    }

    /** The teleport-meter census line (silent at {@code off}; cumulative per match). */
    void logMeters(String where) {
        if (!METER) {
            return;
        }
        PilotWatchLog.info("predict teleport-meter [" + where + "]:"
                + " mode=" + MODE
                + " jump_markers_own=" + jumpMarkersOwn
                + " jump_markers_foe=" + jumpMarkersFoe
                + " jump_markers_unbound=" + jumpMarkersUnbound
                + " jump_snaps_applied=" + jumpSnapsApplied
                + " jump_heals_applied=" + jumpHealsApplied
                + " jump_snaponly_frames=" + jumpSnapOnlyFrames
                + " jump_facing_snap_frames=" + jumpFacingSnapFrames
                + " jump_own_patience_frames=" + jumpOwnPatienceFrames
                + " jump_own_windows=" + jumpOwnWindows
                + " jump_own_fence_closes=" + jumpOwnFenceCloses
                + " jump_own_fence_snaps=" + jumpOwnFenceSnaps
                + " jump_own_failsafes=" + jumpOwnFailSafes
                + " jump_own_superseded=" + jumpOwnSuperseded
                + " jump_own_markers_ignored=" + jumpOwnMarkersIgnored
                + " jump_own_markers_skipped=" + jumpOwnMarkersSkipped
                + " jump_own_chain_hold_frames=" + jumpOwnChainHoldFrames);
        ownBind.logMeters(where);
    }
}
