package cc.starsector.client;

/**
 * Replica charge RESUME after our forced flameout collapsed it, and the hold on the replica's CANCEL press
 * that the resumed charge needs: the replica's system keeps charging where the server's charge runs on.
 *
 * <p><b>Why.</b> The replica flameout mirror makes the engine's own flameout call on the wire's flameout
 * edge. On the server a ram flameout ends the drive's burning phase inside the same collision call, the
 * window's OFF edge follows the active read, and the charge itself runs on to its natural end.
 *On the replica the phase still reads burning, so the drive
 * sees its engines out and collapses the charge to COOLDOWN, and a later advance nulls the phase.
 *The copy's charge ends while the server's runs on, and the CANCEL twin (the wire
 * window reads closed while the copy reads on) then folds whatever is left: an early deactivate sound and
 * an early cooldown. This law resumes the collapsed charge with ONE {@code forceState(target, p)} by the
 * caller, after the engine's own collapse, and holds the CANCEL press while the server's tier still reads
 * charging. Nothing here deactivates, flames out or reflects.
 *
 * <p><b>Arm = our call, never the shape</b> ({@link #arms}): at the forced flameout, only with this
 * seam's switch on, the engine and system apply modes on, a system that can roll a ram flameout (its
 * flameout-on-impact chance above 0) and the local system reading IN or ACTIVE with an active read.
 *
 * <p><b>Step</b> ({@link #step}, one per fresh frame while armed): ARMED becomes PENDING the step the local
 * state reads COOLDOWN or IDLE (a cooldown-0 system reads IDLE one advance after its collapse) within
 * {@link OwnChargeResumeLaw#ARM_FRAMES} steps; any other local state, a false active read at IN / ACTIVE
 * (the local roll already nulled the phase, no collapse can come) or an expired arm disarms. PENDING asks
 * {@link OwnChargeResumeLaw#verdict} verbatim (a RESUME needs a tier tick past the arm): a wire OUT / IDLE /
 * COOLDOWN releases with no write; a RESUME writes only on the second consecutive false active read
 * ({@link OwnChargeResumeLaw#resumeReady}) and only on a tier asserted within {@link #FRESH_SECONDS} of
 * the snapshot (a newer but stale tier waits); a RESUME not yet honoured stays PENDING and is recomputed
 * next step. A local IN / ACTIVE / OUT (a fresh local activation) releases; {@link #CAP_SECONDS} since the
 * arm releases. A release writes nothing. The arm's life is counted in these fresh steps, never in
 * advancing frames (the own lane's count): at a 10 Hz wire it lives 0.6 s.
 *
 * <p><b>Why two reads.</b> The ram-roll listener reads the active state BEFORE the system advances inside
 * the ship's advance, and the caller's read comes after
 * both. A write at the first false read puts the charge back to IN / ACTIVE before the listener has read
 * the fall, so its next frame reads the fall with the charge at ACTIVE: a ram-roll edge with no mirror
 * note, a false MISSED ({@link LocalRamRollLaw#edge}).
 *
 * <p><b>The write</b> ({@link #writeState}, {@link #writeProgress}): the wire tier's own state at the
 * verdict. IN writes the wire's effect level clamped to [0, 1] (the server's IN level is elapsed over the
 * IN duration); ACTIVE writes 0 for every class. A low ACTIVE progress costs
 * nothing on a toggle (the wire's OUT folds the copy through the CANCEL press at the server's time plus
 * latency; the press at ACTIVE has no can-activate test); on a non-toggle the
 * copy ends at most its elapsed-at-the-roll late, never early. A HIGH progress error would be a deactivate
 * sound EARLY, the defect this law removes.
 *
 * <p><b>The CANCEL gate</b> ({@link #gate}, on a cancel-mismatch frame of a class hull): the class term is
 * the switch, the engine apply mode (without it nothing forces the flameout, so the cancel stands) and a
 * flameout chance above 0. No system state on the pose presses. A GOOD read (the age stamp's tick equals
 * the snapshot's, the tier asserted) that is at or past the first closed tick: charging and asserted within
 * FRESH = HELD (the hold memory keeps that tier tick); not charging, or charging but older than FRESH =
 * PRESS (the memory clears). NO INFORMATION (a torn or missing stamp, a tier never asserted, or a tier
 * older than the close, whatever state it reads) never records a hold: a hold within FRESH = HELD; no hold
 * yet, the hull ARMED IN THIS WINDOW ({@link Memory#armedInWindow}) and the close within FRESH = WAIT (no
 * press); otherwise PRESS. A hull never armed in the window presses on its first no-information frame, as
 * it did before this law: an un-rammed cancel is every burn-drive toggle, and a wait there would be
 * latency added to it. The arm term reaches the WAIT only: a good charging
 * read holds whatever the arm. The first closed tick is written inside the gate call, before any rule
 * reads it.
 *
 * <p><b>THE BOUND.</b> A copy is held without a good charging read for at most FRESH past the last good
 * charging tier tick, or, on a hull armed in the window, past the first closed tick when no hold was
 * recorded (a hull never armed there is not held at all without a hold); a good not-charging read presses
 * at once. The worst overshoot past the server's OUT = latency + FRESH.
 *
 * <p><b>Deviations kept</b>, in fresh frames (a frame carrying a new snapshot, at the wire's rate):
 * (1) loop and glow run about two frames past the force, and the copy reads COOLDOWN (or IDLE) from the
 * collapse to the second consecutive fresh frame that reads it inactive, about three fresh frames when the
 * render and wire rates match: the engine's own collapse precedes any write; (2) the deactivate sound and
 * the cooldown trail the server's by latency plus at most one fresh frame, never early; (3) a non-toggle
 * class system resumed in ACTIVE ends at most its elapsed-at-the-roll late: vanilla's two microburns, each
 * ACTIVE 0.5 s (charge up 0.5 s, down 0.5 s, cooldown 0);
 * (4) the server already at OUT by the verdict (a roll in the last ticks of
 * ACTIVE), a release at {@link #CAP_SECONDS}, or a WRITE the caller's spawn gate refused: the copy stays
 * collapsed, no deactivate sound; (5) no good tier read for FRESH after the close: the cancel presses
 * early for that ram, as it did before this law; (6) a release writes nothing, so the copy's cooldown
 * starts at its collapse and ends about the OUT duration plus (server OUT tick minus ram tick) early; no
 * COOLDOWN write (a second write seam); (7) a close first read on a no-information frame BEFORE the arm
 * (the window's OFF edge decoded ahead of the flameout edge, with a torn or older tier): the cancel
 * presses early for that ram, the price of never delaying an un-rammed cancel.
 *
 * <p><b>Time.</b> Every bound is in seconds, converted with the served tick rate read PER CALL
 * ({@link ServerTickRate#ticksPerSecond()}, wire-seeded, 10..600 Hz), never a static final and never a
 * tick constant: {@link #freshTicks(int)}, {@link #capTicks(int)}.
 *
 * <p><b>Value domains.</b> State codes = {@link OwnChargeResumeLaw}'s (IDLE 0, IN 1, ACTIVE 2, OUT 3,
 * COOLDOWN 4, UNKNOWN -1); ticks = server sim ticks, non-negative, {@link OwnChargeResumeLaw#NO_TICK} =
 * none, and NO_TICK is tested before any tick subtraction; the flameout chance 0..1 (NaN = 0, no ram);
 * the effect level 0..1 (NaN = 0); ticks per second 10..600.
 *
 * <p><b>Cost.</b> No allocation in any call; {@link #step} is at most about a dozen int / long compares and
 * two long subtractions, {@link #gate} at most about ten compares and two subtractions; the no-argument
 * forms add one volatile read of the served rate. Pure and game-free (it compiles with the bare JDK), so
 * the reel-free rows drive the rules the plugin ships; {@link Memory} and {@link Meter} only hold state.
 *
 */
public final class ReplicaChargeResumeLaw {

    private static final long NO_TICK = OwnChargeResumeLaw.NO_TICK;

    /** Memory phase: nothing armed. */
    public static final int UNARMED = 0;
    /** Memory phase: armed at our forced flameout, waiting for the engine's own collapse. */
    public static final int ARMED = 1;
    /** Memory phase: the collapse landed; waiting for server truth and the second false active read. */
    public static final int PENDING = 2;

    /** Step outcome: nothing to do this step. */
    public static final int NOTHING = 0;
    /** Step outcome: the caller forces {@link #writeState} at {@link #writeProgress}; the memory is already consumed. */
    public static final int WRITE = 1;
    /** Step outcome: released with no write, the wire says the server's charge ended too. */
    public static final int RELEASE_WIRE = 2;
    /** Step outcome: released with no write, the local system re-entered IN / ACTIVE / OUT. */
    public static final int RELEASE_LOCAL = 3;
    /** Step outcome: released with no write, {@link #CAP_SECONDS} since the arm. */
    public static final int RELEASE_CAP = 4;
    /** Step outcome: the arm died before the collapse (expired, a false active read, or another local state). */
    public static final int DISARM = 5;

    /** Gate verdict: press the CANCEL as before this law. */
    public static final int PRESS = 0;
    /** Gate verdict: hold the press, the server's charge reads on (or did, within FRESH). */
    public static final int HELD = 1;
    /** Gate verdict: no press yet (a hull armed in this window, no information since a close within FRESH). */
    public static final int WAIT = 2;

    /** How old a tier tick may be, behind the snapshot, and still count as the server's current charge. */
    public static final double FRESH_SECONDS = 0.5;

    /** How long a PENDING resume may wait, counted since the arm, before it releases with no write. */
    public static final double CAP_SECONDS = 1.0;

    private ReplicaChargeResumeLaw() {
    }

    /**
     * Plain counters the plugin prints at teardown. One per plugin, shared by every {@link Memory}; the law
     * counts every outcome except {@link #releasedGate}. Armed = resumed + releasedWire + releasedLocal +
     * capped + disarmed + dropped + the arms still live.
     */
    public static final class Meter {
        /** Arms taken ({@link #arm}). */
        public long armed;
        /** WRITE outcomes; the writes that ran = resumed minus {@link #releasedGate}. */
        public long resumed;
        /** Releases on a wire OUT / IDLE / COOLDOWN. */
        public long releasedWire;
        /** Releases on a fresh local activation. */
        public long releasedLocal;
        /** WRITE outcomes the caller's spawn gate refused, so no write ran: counted by the caller. */
        public long releasedGate;
        /** Releases at {@link #CAP_SECONDS}. */
        public long capped;
        /** Arms that died before the collapse. */
        public long disarmed;
        /** Live arms dropped by {@link #reset} (a new wire window, a command transfer) or by a re-arm. */
        public long dropped;
        /** Gate verdicts {@link #HELD}. */
        public long cancelHeld;
        /** Gate verdicts {@link #WAIT}. */
        public long cancelWait;
    }

    /**
     * One hull's charge and gate memory: minted lazily by the caller (the first arm, or the first gate call
     * of a class hull), never per frame. Public so the rows can stage and read it; it holds state only.
     */
    public static final class Memory {
        /** The plugin's meter (never null). */
        public final Meter meter;
        /** {@link #UNARMED}, {@link #ARMED} or {@link #PENDING}. */
        public int phase = UNARMED;
        /** The forced flameout's snapshot tick ({@code NO_TICK} while unarmed). */
        public long armTick = NO_TICK;
        /** Steps taken while ARMED (1 on the first step after the arm). */
        public int armSteps;
        /** The previous step's active read (true at the arm: the arm needs an active read). */
        public boolean prevActive;
        /** The snapshot tick the wire window was first read closed by the gate ({@code NO_TICK} = not yet). */
        public long closedSinceTick = NO_TICK;
        /** The tier tick of the last good charging read the gate held on ({@code NO_TICK} = none). */
        public long holdTick = NO_TICK;
        /**
         * True once {@link #arm} ran in this wire window; cleared ONLY by {@link #reset} (a new window, a
         * command transfer). It outlives the WRITE, the releases and a DISARM, which clear the arm itself:
         * a resumed or yielded charge is still a rammed one. Only the gate's WAIT reads it.
         */
        public boolean armedInWindow;

        /** A fresh memory: unarmed, no close, no hold, counting into {@code meter} (never null). */
        public Memory(Meter meter) {
            this.meter = java.util.Objects.requireNonNull(meter, "meter");
        }
    }

    /** {@link #FRESH_SECONDS} in sim ticks at {@code ticksPerSecond} (10..600), rounded half up. */
    public static long freshTicks(int ticksPerSecond) {
        return Math.round(FRESH_SECONDS * ticksPerSecond);
    }

    /** {@link #freshTicks(int)} at the served rate, read per call (never a static final). */
    public static long freshTicks() {
        return freshTicks(ServerTickRate.ticksPerSecond());
    }

    /** {@link #CAP_SECONDS} in sim ticks at {@code ticksPerSecond} (10..600), rounded half up. */
    public static long capTicks(int ticksPerSecond) {
        return Math.round(CAP_SECONDS * ticksPerSecond);
    }

    /** {@link #capTicks(int)} at the served rate, read per call (never a static final). */
    public static long capTicks() {
        return capTicks(ServerTickRate.ticksPerSecond());
    }

    /**
     * True at the forced-flameout call when every arm term holds: the seam's switch, the engine and system
     * apply modes, a flameout-on-impact chance above 0 (NaN = 0), the local state IN or ACTIVE and an
     * active read.
     */
    public static boolean arms(boolean knob, boolean engineApply, boolean systemApply, float flameoutChance,
            int localState, boolean localActive) {
        return knob && engineApply && systemApply && LocalRamRollLaw.canRam(flameoutChance)
                && OwnChargeResumeLaw.charging(localState) && localActive;
    }

    /**
     * Arms {@code m} at the forced flameout's snapshot tick ({@code simTick} >= 0), after {@link #arms} held.
     * A live arm is replaced (the newer ram is the stricter one) and counted dropped. Marks the window armed
     * ({@link Memory#armedInWindow}) until the next {@link #reset}.
     */
    public static void arm(Memory m, long simTick) {
        if (m.phase != UNARMED) {
            m.meter.dropped++;
        }
        m.phase = ARMED;
        m.armTick = simTick;
        m.armSteps = 0;
        m.prevActive = true;
        m.armedInWindow = true;
        m.meter.armed++;
    }

    /**
     * Drops a live arm with no write (counted dropped) and clears the gate memory (the first closed tick, the
     * hold and the armed-in-window mark): a new wire window or a reset of the window key, and a command
     * transfer of the hull. The safe side: what follows is the behaviour without this law until the next arm or close.
     */
    public static void reset(Memory m) {
        if (m.phase != UNARMED) {
            m.meter.dropped++;
        }
        clearArm(m);
        m.closedSinceTick = NO_TICK;
        m.holdTick = NO_TICK;
        m.armedInWindow = false;
    }

    /**
     * One fresh frame's step at an explicit tick rate: returns {@link #NOTHING}, {@link #WRITE},
     * {@link #RELEASE_WIRE}, {@link #RELEASE_LOCAL}, {@link #RELEASE_CAP} or {@link #DISARM}. A WRITE
     * consumes the memory BEFORE the caller's {@code forceState}, so a throw never retries.
     * {@code tierKnown} = the pose carried a system state AND its tier tick was read off a stamp of this
     * same snapshot tick ({@link #goodRead}); {@code tierTick} = that tick or {@code NO_TICK}.
     */
    public static int step(Memory m, int localState, boolean localActive, boolean tierKnown, int wireState,
            long tierTick, long simTick, int ticksPerSecond) {
        if (m.phase == UNARMED) {
            return NOTHING;
        }
        boolean ready = OwnChargeResumeLaw.resumeReady(m.prevActive, localActive);
        m.prevActive = localActive;
        if (m.phase == ARMED) {
            m.armSteps++;
            boolean alive = OwnChargeResumeLaw.armAlive(m.armSteps);
            if (alive && OwnChargeResumeLaw.holdKept(localState)) {
                m.phase = PENDING; // the collapse landed: the pending rules run this same step
            } else if (alive && OwnChargeResumeLaw.charging(localState) && localActive) {
                return NOTHING;
            } else {
                clearArm(m);
                m.meter.disarmed++;
                return DISARM;
            }
        }
        if (!OwnChargeResumeLaw.holdKept(localState)) {
            clearArm(m);
            m.meter.releasedLocal++;
            return RELEASE_LOCAL;
        }
        int verdict = OwnChargeResumeLaw.verdict(tierKnown, wireState, tierTick, m.armTick);
        if (verdict == OwnChargeResumeLaw.RELEASE) {
            clearArm(m);
            m.meter.releasedWire++;
            return RELEASE_WIRE;
        }
        if (m.armTick == NO_TICK || simTick - m.armTick >= capTicks(ticksPerSecond)) {
            clearArm(m);
            m.meter.capped++;
            return RELEASE_CAP;
        }
        if (verdict == OwnChargeResumeLaw.RESUME && ready && tierTick != NO_TICK
                && simTick - tierTick <= freshTicks(ticksPerSecond)) {
            clearArm(m);
            m.meter.resumed++;
            return WRITE;
        }
        return NOTHING;
    }

    /** {@link #step(Memory, int, boolean, boolean, int, long, long, int)} at the served rate, read per call. */
    public static int step(Memory m, int localState, boolean localActive, boolean tierKnown, int wireState,
            long tierTick, long simTick) {
        return step(m, localState, localActive, tierKnown, wireState, tierTick, simTick,
                ServerTickRate.ticksPerSecond());
    }

    /** The state a WRITE forces: the wire tier's own IN or ACTIVE at the verdict; anything else is UNKNOWN. */
    public static int writeState(int wireState) {
        return OwnChargeResumeLaw.charging(wireState) ? wireState : OwnChargeResumeLaw.UNKNOWN;
    }

    /** The {@code forceState} progress: IN = the wire's effect level clamped to [0, 1] (NaN = 0); else 0. */
    public static float writeProgress(int target, float level) {
        if (target != OwnChargeResumeLaw.IN) {
            return 0f;
        }
        return level > 0f ? (level < 1f ? level : 1f) : 0f;
    }

    /**
     * True when the frame's tier read is GOOD: an age stamp exists ({@code stampTick} != NO_TICK) and was
     * taken at this snapshot's tick, and the hull's tier was asserted. A stamp of another tick is TORN.
     */
    public static boolean goodRead(long stampTick, long simTick, long tierTick) {
        return stampTick != NO_TICK && stampTick == simTick && tierTick != NO_TICK;
    }

    /**
     * The gate's class term: the seam's switch, the engine apply mode and a flameout chance above 0 (NaN = 0).
     * It carries no arm term: a good charging read holds an un-armed hull too (a close can be read before
     * its arm); the arm reaches only the WAIT, through {@link Memory#armedInWindow}.
     */
    public static boolean gateClass(boolean knob, boolean engineApply, float flameoutChance) {
        return knob && engineApply && LocalRamRollLaw.canRam(flameoutChance);
    }

    /**
     * The CANCEL gate on one mismatch frame (the wire window read closed, the copy reads on) at an explicit
     * tick rate: {@link #PRESS}, {@link #HELD} or {@link #WAIT}. The class term is tested first and
     * {@code m} is touched only past it ({@code m} may be null only for a hull outside the class); the
     * first closed tick is then written before any rule reads it. {@code goodRead} = {@link #goodRead} of
     * the frame's one stamp; {@code tierTick} = the hull's tier tick off that stamp or {@code NO_TICK}.
     * {@link #WAIT} is returned only for a hull armed in this window ({@link Memory#armedInWindow}): an
     * un-armed hull's no-information frame presses at once (no latency on an un-rammed cancel).
     */
    public static int gate(Memory m, boolean knob, boolean engineApply, float flameoutChance,
            boolean hasSystemState, boolean goodRead, int wireState, long tierTick, long simTick,
            int ticksPerSecond) {
        if (!gateClass(knob, engineApply, flameoutChance)) {
            return PRESS;
        }
        if (m.closedSinceTick == NO_TICK) {
            m.closedSinceTick = simTick;
        }
        if (!hasSystemState) {
            m.holdTick = NO_TICK;
            return PRESS;
        }
        long fresh = freshTicks(ticksPerSecond);
        if (!goodRead || tierTick == NO_TICK || tierTick < m.closedSinceTick) {
            if (m.holdTick != NO_TICK) {
                if (simTick - m.holdTick <= fresh) {
                    m.meter.cancelHeld++;
                    return HELD;
                }
            } else if (m.armedInWindow && simTick - m.closedSinceTick <= fresh) {
                m.meter.cancelWait++;
                return WAIT;
            }
            m.holdTick = NO_TICK;
            return PRESS;
        }
        if (OwnChargeResumeLaw.charging(wireState) && simTick - tierTick <= fresh) {
            m.holdTick = tierTick;
            m.meter.cancelHeld++;
            return HELD;
        }
        m.holdTick = NO_TICK;
        return PRESS;
    }

    /** {@link #gate(Memory, boolean, boolean, float, boolean, boolean, int, long, long, int)} at the served rate, read per call. */
    public static int gate(Memory m, boolean knob, boolean engineApply, float flameoutChance,
            boolean hasSystemState, boolean goodRead, int wireState, long tierTick, long simTick) {
        return gate(m, knob, engineApply, flameoutChance, hasSystemState, goodRead, wireState, tierTick, simTick,
                ServerTickRate.ticksPerSecond());
    }

    private static void clearArm(Memory m) {
        m.phase = UNARMED;
        m.armTick = NO_TICK;
        m.armSteps = 0;
        m.prevActive = false;
    }
}
