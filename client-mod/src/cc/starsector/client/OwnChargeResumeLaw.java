package cc.starsector.client;

/**
 * The own ship's charge RESUME after the forced flameout collapsed it: keeps the local system's charge,
 * and the uplink's system bit, running where the server's charge runs on.
 *
 * <p><b>Why.</b> The own flameout mirror ({@link OwnFlameoutMirrorLaw}) makes the engine's own
 * {@code forceFlameout()} call on the wire's flameout edge. On the server a ram flameout ends the
 * drive's burning phase inside the same collision call, so the server's charge runs ACTIVE to its
 * natural end. On the client the phase still reads burning, so
 * two system advances after the call the drive sees its engines out and collapses the charge straight
 * to COOLDOWN. The local system stops
 * reading on, the uplink's system bit drops, and the server's own cancel path ends the server's burn at
 * the ram: a measured flight read the system ready 3.0 s sooner than the engine alone allows, the
 * client's clock 60 ticks ahead of the server's.
 *
 * <p><b>Arm = our call, never the shape.</b> Other engine paths make the same IN / ACTIVE to COOLDOWN
 * shape (a hulk, low CR, a deactivate), so the shape alone opens nothing. Only the plugin's own forced
 * flameout arms, with its snapshot tick, while the local system reads IN or ACTIVE. The arm lives
 * {@link #ARM_FRAMES} advancing frames (the collapse is the second system advance after the call, at any
 * frame rate) and dies at once on any other local state: a real cancel reads OUT, so the bit drops and
 * the server cancels, as it should.
 *
 * <p><b>Hold.</b> The frame the local system reads COOLDOWN after IN or ACTIVE, the arm alive, opens the
 * hold: from that same frame the system bit stays high, so the server never sees a low frame. A local
 * re-entry into IN, ACTIVE or OUT inside the hold (a fresh local activation) ends it with no resume.
 *
 * <p><b>The verdict reads server truth.</b> On each fresh snapshot the hold reads the own pose's system
 * state and the tick its system tier was asserted. The system advances before the engine controller,
 *so at the edge tick a ram and any other flameout both read
 * ACTIVE: IN or ACTIVE counts only at a tier tick past the arm ({@link #RESUME}); any other state at or
 * past the arm means the server collapsed too ({@link #RELEASE}); no tier, an unknown code, or a tier
 * older than the arm waits ({@link #WAIT}).
 *
 * <p><b>Cap.</b> The hold ends after {@link #HOLD_CAP_SECONDS} of frame time, never counted in snapshot
 * ticks (a stalled link delivers none), as a release: a bit held while the server sits IDLE would be a
 * press. A release is the behaviour without this law: the server cancels.
 *
 * <p><b>Clock.</b> No API exposes the elapsed charge time, so the plugin counts it. The first frame of IN
 * or of ACTIVE sets it to 0 (the tracker zeroes its own clock there and drops the IN overflow);
 *every later advancing frame adds the ship's own game seconds; the hold
 * keeps counting (the server's charge ran on through it). The resume subtracts this frame's own dt, so
 * it is never early: a local end one frame late is inert (the server's natural end comes first), one
 * frame early would be a server cancel. The local clock picks IN or ACTIVE; the wire reading the other
 * one is normal (the local state leads by the round trip): the wire only says the charge runs on.
 *
 * <p>Pure and game-free (the {@link OwnFlameoutMirrorLaw} pattern), so the reel-free law rows drive the
 * arithmetic the plugin ships. Value domains: a system state is the wire's own code, 0 IDLE, 1 IN,
 * 2 ACTIVE, 3 OUT, 4 COOLDOWN (the plugin maps the local state onto it by name, never by ordinal), or
 * {@link #UNKNOWN} (-1); ticks are server sim ticks (non-negative, {@link #NO_TICK} = none); seconds and
 * durations are floats (a duration of 0 or less is legal and handled).
 *
 */
public final class OwnChargeResumeLaw {

    /** No state known (no system, no tier, or a code outside 0..4). */
    public static final int UNKNOWN = -1;
    public static final int IDLE = 0;
    public static final int IN = 1;
    public static final int ACTIVE = 2;
    public static final int OUT = 3;
    public static final int COOLDOWN = 4;

    /** No tick: no arm, or a tier never asserted (the chunk merger's own sentinel value). */
    public static final long NO_TICK = Long.MIN_VALUE;

    /** Advancing frames an arm lives: the collapse lands on the second system advance after the call. */
    public static final int ARM_FRAMES = 6;

    /** Frame time a hold may keep the system bit high before it releases. */
    public static final float HOLD_CAP_SECONDS = 0.25f;

    /** Verdicts: no usable server truth yet; the server's charge runs on; the server collapsed too. */
    public static final int WAIT = 0;
    public static final int RESUME = 1;
    public static final int RELEASE = 2;

    private OwnChargeResumeLaw() {
    }

    /** True for IN and ACTIVE, the two states the engine's {@code isOn()} reads true for. */
    public static boolean charging(int state) {
        return state == IN || state == ACTIVE;
    }

    /**
     * True at the forced-flameout site when the plugin made the engine call (apply mode, never the
     * meter-only mode) and the local system reads IN or ACTIVE.
     */
    public static boolean arms(boolean applied, int localState) {
        return applied && charging(localState);
    }

    /** True while an arm aged {@code framesSinceArm} advancing frames (1 on the first one) still lives. */
    public static boolean armAlive(int framesSinceArm) {
        return framesSinceArm <= ARM_FRAMES;
    }

    /** True on the frame the hold opens: a live arm, COOLDOWN now, IN or ACTIVE on the previous frame. */
    public static boolean opens(boolean armAlive, int prevLocal, int local) {
        return armAlive && local == COOLDOWN && charging(prevLocal);
    }

    /** On a frame that did not open the hold: true when the arm dies (expired, or not IN / ACTIVE now). */
    public static boolean disarms(boolean armAlive, int local) {
        return !armAlive || !charging(local);
    }

    /**
     * True while the local state keeps an open hold: the collapse's own COOLDOWN, or IDLE (a cooldown
     * shorter than the hold ran out). Any other state is a fresh local activation.
     */
    public static boolean holdKept(int local) {
        return local == COOLDOWN || local == IDLE;
    }

    /** True once a hold's accumulated frame time reaches {@link #HOLD_CAP_SECONDS}. */
    public static boolean capped(float heldSeconds) {
        return heldSeconds >= HOLD_CAP_SECONDS;
    }

    /**
     * True when this advancing frame adds its dt to the charge clock: the hold is open, or the local
     * state is IN or ACTIVE and was the same state on the previous frame (its first frame sets 0).
     */
    public static boolean clockCounts(int prevLocal, int local, boolean holding) {
        return holding || (charging(local) && local == prevLocal);
    }

    /** The charge clock after this advancing frame: plus {@code dt} when {@link #clockCounts}, else 0. */
    public static float clockAfter(int prevLocal, int local, boolean holding, float clock, float dt) {
        return clockCounts(prevLocal, local, holding) ? clock + dt : 0f;
    }

    /**
     * The verdict on one fresh snapshot while the hold is open. {@code tierKnown} = the pose carried a
     * system state AND its tier tick was read off a stamp of this same snapshot tick; {@code tierTick} =
     * that tick; {@code armTick} = the forced flameout's snapshot tick.
     */
    public static int verdict(boolean tierKnown, int wireState, long tierTick, long armTick) {
        if (!tierKnown || armTick == NO_TICK || tierTick == NO_TICK || tierTick < armTick) {
            return WAIT;
        }
        if (charging(wireState)) {
            return tierTick >= armTick + 1 ? RESUME : WAIT;
        }
        if (wireState == IDLE || wireState == OUT || wireState == COOLDOWN) {
            return RELEASE;
        }
        return WAIT;
    }

    /**
     * True on a read of the system's active state that is the second (or a later) consecutive false read:
     * this read and the previous one both false.
     *
     * <p>Why two: the ram-roll listener reads the active state BEFORE the system advances inside the ship's
     * advance, and this read is taken after both. On the frame
     * the collapse's clamp nulls the phase this read is the first false one, while that frame's listener
     * still read true. A write then puts the charge back to IN / ACTIVE before the listener has read the
     * fall, so its next frame reads the fall at ACTIVE: a ram-roll edge with no mirror note, a false MISSED
     * ({@link LocalRamRollLaw#edge}). By the second consecutive false read a listener frame has run after the
     * first, so it has read the fall with the charge at COOLDOWN or IDLE, which is no edge. One read per
     * frame in which the ship advanced (the plugin returns early on a paused frame); {@code prevActive} = the
     * previous read, true at the arm (the arm needs an active read). Pure: one compare pair, no state.
     */
    public static boolean resumeReady(boolean prevActive, boolean nowActive) {
        return !prevActive && !nowActive;
    }

    /** The elapsed time the resume uses: the clock minus this frame's own dt, floored at 0 (never early). */
    public static float resumeElapsed(float clock, float frameDt) {
        return Math.max(0f, clock - frameDt);
    }

    /**
     * The state the resume writes: a saved ACTIVE stays ACTIVE; a saved IN stays IN while {@code t} is
     * under the IN duration and rolls into ACTIVE past it; any other saved state is {@link #UNKNOWN}.
     */
    public static int resumeState(int saved, float t, float inDur) {
        if (saved == ACTIVE) {
            return ACTIVE;
        }
        if (saved == IN) {
            return t < inDur ? IN : ACTIVE;
        }
        return UNKNOWN;
    }

    /**
     * The {@code forceState} progress in [0, 1] for {@link #resumeState}: IN = {@code t / inDur};
     * ACTIVE = its elapsed ({@code t}, or {@code t - inDur} for a saved IN that rolled over) over the
     * ACTIVE duration, capped at 1. A duration of 0 or less gives 1 for IN and 0 for ACTIVE.
     */
    public static float resumeProgress(int saved, int resumed, float t, float inDur, float activeDur) {
        if (resumed == IN) {
            return inDur > 0f ? Math.min(1f, Math.max(0f, t / inDur)) : 1f;
        }
        if (activeDur <= 0f) {
            return 0f;
        }
        return Math.min(1f, activeElapsed(saved, t, inDur) / activeDur);
    }

    /** The charge clock right after the resume: the elapsed time inside the state it wrote. */
    public static float resumedClock(int saved, int resumed, float t, float inDur) {
        return resumed == IN ? t : activeElapsed(saved, t, inDur);
    }

    private static float activeElapsed(int saved, float t, float inDur) {
        float elapsed = saved == IN ? t - Math.max(0f, inDur) : t;
        return Math.max(0f, elapsed);
    }
}
