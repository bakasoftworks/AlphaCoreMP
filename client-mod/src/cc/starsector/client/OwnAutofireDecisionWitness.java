package cc.starsector.client;

import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;

/**
 * The seat's OWN autofire decision witness: one per
 * {@link AutofireTargetAiPlugin} wrapper (= one mount), minted on the first frame that mount is on the
 * seat's own ship in a live predict session while the server-delivered debug bit
 * ({@link MatchConfigFromWire#clientDebug}) is set — so a wrapper that never sees such a frame allocates
 * nothing. Two row shapes, both measurement only (no wire, no behaviour):
 * <ul>
 * <li>{@code predict af-decide #<n>: tick=<label> frame=<ordinal> mount=<n> weapon=<id> kind=<none|ship|missile>
 * id=<wire id|-1> fire=<0|1> turret=<deg>[ mspec=<projectile spec id>]} — printed when that mount's
 * (kind, id, fire) key differs from the last one it printed (an edge, never a per-frame row);</li>
 * <li>{@code predict af-pair #<n>: slot=<S> tick=<label> frame=<ordinal> mount=<n> turret=<deg>} — one per
 * mount per 10-tick slot of the snapshot label clock ({@code S = label - label % 10}), on the FIRST call
 * whose slot is past the last slot it printed; the server prints its twin at {@code simTick % 10 == 0},
 * so the two sides' turret angles join on (slot, mount).</li>
 * </ul>
 * Why: the server logs the same decision keys for the seat's ship, so an offline join can size how
 * often (and how far) the kit's vanilla autofire disagrees with the authority's before any fix is built.
 *
 *
 * <p>The latch reads the delegate's {@code getTargetMissile()} then {@code getTargetShip()} after its ONE
 * {@code shouldFire()} call and reference-compares the target OBJECT; the wire id is resolved only when
 * that object changes (a ship body, fighters included, through the active plugin's local-ship map; a
 * missile through its puppet map). A held missile pick that resolved -1 is re-resolved at each pair
 * slot, and its link prints as an af-decide edge.
 *
 * <p>Value domain: {@code tick} = the snapshot label tick (&gt;= 0; {@code Long.MIN_VALUE} before the
 * round's first snapshot or with no active plugin — no af-pair row then, and the slot latch re-arms, since
 * a round reset restarts the label clock); {@code frame} = the combat plugin's advance ordinal (&gt;= 0;
 * -1 no active plugin); {@code mount} = the weapon's index in {@code ship.getAllWeapons()} (&gt;= 0, the
 * cross-side mount order, cached at mint); {@code id} = the target's wire id, -1 for kind none or an
 * unresolved body; {@code fire} = the delegate's verdict; {@code turret} = {@code getCurrAngle()} degrees,
 * one decimal. One line counter is shared by both shapes and every mount, capped at {@link #LINE_MAX}
 * a session (the capped line says so; the latches keep tracking past it).
 *
 * <p>Fail-soft: every read sits in a try; a throw turns THIS wrapper's witness off for good (counted in
 * {@link #faults}, the first one logged by class name). The verdict and the single delegate call stay
 * the wrapper's — this class never sees them before they are decided.
 */
final class OwnAutofireDecisionWitness {

    /** The per-session line cap (both shapes, all mounts). */
    static final int LINE_MAX = 120000;

    private static final byte NONE = 0;
    private static final byte SHIP = 1;
    private static final byte MISSILE = 2;
    private static final String[] KIND_TOKEN = {"none", "ship", "missile"};

    /** Game thread only. The session the line counter counts = the bound coordinator's identity hash (an int,
     *  so no torn-down plugin is held alive by a static). */
    private static int lineSession;
    private static int lines;
    /** JVM-cumulative witness faults (each one silenced its own wrapper). */
    static int faults;

    private final int mount;
    private boolean dead;
    private Object lastTarget;
    private byte kind = NONE;
    private long id = -1L;
    private String mspec;
    private boolean printed;
    private byte printedKind;
    private long printedId;
    private boolean printedFire;
    private long lastPairSlot = Long.MIN_VALUE;

    private OwnAutofireDecisionWitness(int mount) {
        this.mount = mount;
    }

    /** The witness for an OWN-ship mount in a live session (the own-burst gate's test: own ship identity +
     *  live session), or {@code null} when this mount is not one this frame (asked again next frame). A
     *  fault yields an already-dead witness, so the wrapper stops asking. */
    static OwnAutofireDecisionWitness mintIfOwn(AutofireTargetCoordinator coordinator, ShipAPI ship, WeaponAPI weapon) {
        try {
            int ord = coordinator.ownMountOrdinal(ship, weapon);
            return ord < 0 ? null : new OwnAutofireDecisionWitness(ord);
        } catch (Throwable t) {
            OwnAutofireDecisionWitness w = new OwnAutofireDecisionWitness(-1);
            w.kill(t);
            return w;
        }
    }

    /** Once per frame from the wrapper's {@code advance()}: true = witness this frame's {@code shouldFire}
     *  (still own + live session; not dead). Re-keys the shared line counter on a new session. */
    boolean bind(AutofireTargetCoordinator coordinator, ShipAPI ship, WeaponAPI weapon) {
        if (dead) {
            return false;
        }
        try {
            if (coordinator.ownMountOrdinal(ship, weapon) < 0) {
                return false;
            }
            int session = System.identityHashCode(coordinator);
            if (session != lineSession) {
                lineSession = session;
                lines = 0;
            }
            return true;
        } catch (Throwable t) {
            kill(t);
            return false;
        }
    }

    /** From the wrapper's {@code shouldFire()} AFTER the delegate's one call ({@code v} = its verdict, which
     *  this never changes). Never throws. */
    void observe(AutofireAIPlugin delegate, WeaponAPI weapon, boolean v) {
        if (dead) {
            return;
        }
        try {
            MissileAPI missile = delegate.getTargetMissile();
            ShipAPI ship = delegate.getTargetShip();
            Object target = missile != null ? missile : ship;
            if (target != lastTarget) {
                lastTarget = target;
                kind = missile != null ? MISSILE : ship != null ? SHIP : NONE;
                id = resolve(kind, target);
                mspec = missile != null ? missile.getProjectileSpecId() : null;
            }
            long tick = PredictReconcileCombatPlugin.activeSnapshotTick();
            long frame = PredictReconcileCombatPlugin.activeFrameOrdinal();
            long slot = Long.MIN_VALUE;
            if (tick >= 0L) {
                long s = tick - tick % 10L;
                if (s > lastPairSlot) {
                    lastPairSlot = s;
                    slot = s;
                    if (kind == MISSILE && id < 0L) {
                        id = resolve(MISSILE, lastTarget); // a puppet linked since the pick: the edge below prints it
                    }
                }
            } else {
                lastPairSlot = Long.MIN_VALUE;
            }
            if (!printed || kind != printedKind || id != printedId || v != printedFire) {
                printed = true;
                printedKind = kind;
                printedId = id;
                printedFire = v;
                if (lines < LINE_MAX) {
                    row("predict af-decide #", ": tick=" + tick + " frame=" + frame + " mount=" + mount
                            + " weapon=" + weapon.getId() + " kind=" + KIND_TOKEN[kind] + " id=" + id
                            + " fire=" + (v ? 1 : 0) + " turret=" + deg1(weapon.getCurrAngle())
                            + (kind == MISSILE ? " mspec=" + mspec : ""));
                }
            }
            if (slot != Long.MIN_VALUE && lines < LINE_MAX) {
                row("predict af-pair #", ": slot=" + slot + " tick=" + tick + " frame=" + frame
                        + " mount=" + mount + " turret=" + deg1(weapon.getCurrAngle()));
            }
        } catch (Throwable t) {
            kill(t);
        }
    }

    /** The wire id of a picked body, -1 none / unresolved (the active plugin's maps; -1 with no plugin). */
    private static long resolve(byte kind, Object target) {
        if (kind == SHIP) {
            return PredictReconcileCombatPlugin.activeShipWireId((ShipAPI) target);
        }
        if (kind == MISSILE) {
            return PredictReconcileCombatPlugin.activeMissileWireId((MissileAPI) target);
        }
        return -1L;
    }

    private static void row(String head, String body) {
        lines++;
        PilotWatchLog.info(head + lines + body + (lines == LINE_MAX ? " [line cap reached; counters continue]" : ""));
    }

    /** Degrees to one decimal, locale-free (a comma-decimal default locale must not split the token). */
    static String deg1(float a) {
        if (Float.isNaN(a) || Float.isInfinite(a)) {
            return String.valueOf(a);
        }
        long t = Math.round(a * 10.0d);
        long abs = Math.abs(t);
        return (t < 0L ? "-" : "") + (abs / 10L) + "." + (abs % 10L);
    }

    private void kill(Throwable t) {
        dead = true;
        faults++;
        if (faults == 1) {
            PilotWatchLog.info("predict af-witness fault: " + t.getClass().getSimpleName()
                    + " (that mount's witness is off; later faults are counted, not logged)");
        }
    }
}
