package cc.starsector.client;

/**
 * The per-frame clock law as a pure, game-free class (no Starsector import: a bare JDK constructs it and the
 * rows drive it with recorded or generated frames). Inside a latched free-run regime EVERY frame that is no stall
 * is stepped by ITS OWN wall time, through the engine's own time multiplier, written before the engine reads it.
 *
 *
 * <p><b>Why.</b> With vsync off the engine credits a frame max(whole-ms work, 1 / the fps setting). In an uncapped
 * window (an fps setting above 500) a 1-2 ms frame therefore earns 1.852 or 2.000 ms whatever it really took, and
 * the ratio of credit to wall time moves with the frame rate. {@link ClockServoLaw} corrects that ratio with a 3 s
 * average applied one frame late, so a frame-rate change runs the whole engine up to 10 % fast or slow for about
 * 4 s. This law has no lag to wait out: the multiplier it returns is {@code S x dt / (rawCredit x stepScale)}, so
 * the engine's step of the frame IS the frame's wall time (times the announced sim speed {@code S}).
 *
 * <p><b>One law, one clock, one regime.</b> There is no per-frame gate and no carry across ungoverned frames:
 * two laws mixed frame by frame, on clocks stamped at different points of the frame, leave a bias neither of
 * them can see. The caller owns the clock (ONE early stamp a frame; {@code dt} = this frame's stamp minus the
 * previous one = the span the engine's credit covers) and tells the law through {@link #stampsReady} whether two
 * stamps exist. The regime ({@link #noteCredit}): {@link Mode#FLOOR} = a raw credit under {@link #GATE_SEC} was
 * seen within the last {@link #HOLD_SEC} of summed {@code dt}; {@link Mode#ALL} = always; {@link Mode#OFF} =
 * never; each only while two stamps exist. The hold outlasts the 3 s average's time constant, so the average
 * (which keeps measuring every frame, caller-side) is warm when the regime hands back to it. Outside the regime
 * this class changes nothing and carries nothing.
 *
 * <p><b>The arithmetic</b> ({@link #decide}, regime on; {@code carry} is sim time owed, positive = the sim is
 * behind the wall):
 * <pre>
 * eligible = dt &gt; 0 &amp;&amp; rawCredit &gt; 0 &amp;&amp; stepScale &gt; 0 &amp;&amp; dt &lt; 1/30 s &amp;&amp; rawCredit &lt; the engine's capped credit
 * eligible:  ask   = S*dt + carry
 *            m     = ask / (rawCredit*stepScale), clamped to [MIN*S, MAX*S] (NaN goes to MIN*S)
 *            m     = min(m, S * ENGINE_MAX_STEP / rawCredit)      one engine sub-step never exceeds S x 1/30 s
 *            carry = clip(ask - rawCredit*m*stepScale, +-CARRY_CAP_SEC)
 * a stall:   m = S; carry = clip(carry + S*min(dt, 1/30) - rawCredit*S*stepScale, +-CARRY_CAP_SEC)
 *            (an unusable dt, credit or stepScale: carry kept as it is)
 * </pre>
 * A stall (a hitch the engine itself caps, or a capped post-load credit) is never governed by its own ratio: the
 * engine drops that time, and so does this law. The clamp is {@link ClockServoLaw}'s, reused, so a frame the clamp
 * shorts is paid back through {@code carry} on the next frames; a carry beyond {@link #CARRY_CAP_SEC} is clipped,
 * counted ({@link #clips}) and its excess recorded ({@link #droppedSec}), never silently forgiven.
 *
 * <p><b>Value domain.</b> {@code rawCredit}: seconds, the engine's credit BEFORE any time multiplier, (0, 1/30].
 * {@code dt}: seconds of wall time between two early stamps, &gt; 0. {@code S}: the announced sim speed,
 * [0.25, 2.0] upstream. {@code stepScale}: the engine's combat speed multiplier times its whole steps per frame,
 * &gt; 0. The return of {@link #decide}: always finite and positive, in [MIN*S, MAX*S]. {@code carry}: seconds,
 * within +-{@link #CARRY_CAP_SEC}. Garbage in any argument (NaN, zero, negative, infinite) never throws and never
 * yields NaN: an unusable {@code dt}, credit or step scale is a stall, an unusable {@code S} returns 1.
 *
 * <p>Frame-loop cost: {@link #noteCredit} and {@link #decide} are each a few compares and a few float operations;
 * no allocation, no logging, no clock read (the caller's stamps are the only clock). Not thread-safe: the one
 * thread that runs the frame owns it.
 *
 *
 */
public final class ClockFrameLaw {

    /** Which frames the law governs: none, the free-run regime only (the default), or every window (test only
     *  until measured on a real window). */
    public enum Mode { OFF, FLOOR, ALL }

    /** A raw credit under this is the engine's free-run floor: only an fps setting above 500 with vsync off can
     *  produce it (the credit is at least 1 / the fps setting), so a capped or vsynced window never latches. */
    public static final float GATE_SEC = 0.002f;
    /** The regime outlives its last floor credit by this much summed {@code dt}. Longer than
     *  {@link ClockServoLaw#SERVO_TC_SEC}, so the passive average has settled when it takes the clock back. */
    public static final double HOLD_SEC = 5.0d;
    /** The most sim time the law will owe or be owed, either sign: one engine step. */
    public static final double CARRY_CAP_SEC = 1.0d / 30.0d;
    /** The engine's own cap on one step's credit (1/30 s as the float the engine holds). Readers of the engine's
     *  step size assume a sub-step never exceeds S times this, so the law never asks for more.
     * */
    public static final float ENGINE_MAX_STEP_SEC = 0.033333335f;
    /** {@link #fault} calls after which the law disarms for the rest of its life (one combat). */
    public static final int MAX_FAULTS = 3;

    /** The sim speeds whose clamp edges are still positive finite floats; anything else is not a speed. */
    private static final float SPEED_MIN = Float.MIN_NORMAL / ClockServoLaw.SERVO_MIN_MULT;
    private static final float SPEED_MAX = Float.MAX_VALUE / ClockServoLaw.SERVO_MAX_MULT;

    private final Mode mode;
    private boolean stampsReady;
    private boolean regime;
    private boolean disarmed;
    private boolean lastGoverned;
    private double sinceFloorSec = Double.POSITIVE_INFINITY; // summed dt since the last floor credit; never = +Inf
    private double carrySec;
    private double droppedSec;
    private double regimeOnSec;
    private long governed;
    private int clips;
    private int faults;
    private int entries;

    /** @param mode a null reads as {@link Mode#FLOOR} (the default) */
    public ClockFrameLaw(Mode mode) {
        this.mode = mode == null ? Mode.FLOOR : mode;
    }

    /** The switch word (case-blind, trimmed) as a mode: {@code all}, {@code off}, anything else (null, blank, an
     *  unknown word) = {@link Mode#FLOOR}. {@link #knownWord} tells a caller whether to say so in its log. */
    public static Mode parse(String word) {
        if (word != null) {
            String w = word.trim();
            if (w.equalsIgnoreCase("all")) {
                return Mode.ALL;
            }
            if (w.equalsIgnoreCase("off")) {
                return Mode.OFF;
            }
        }
        return Mode.FLOOR;
    }

    /** True for exactly the three switch words (case-blind, trimmed); a null or blank word is not one. */
    public static boolean knownWord(String word) {
        if (word == null) {
            return false;
        }
        String w = word.trim();
        return w.equalsIgnoreCase("floor") || w.equalsIgnoreCase("all") || w.equalsIgnoreCase("off");
    }

    /** The latch's own test of one raw credit: positive and under {@link #GATE_SEC}. A zero or negative credit
     *  is no floor credit, so a caller that gates its own lazy setup on the floor uses this, never a bare
     *  under-the-gate compare. */
    public static boolean isFloorCredit(float rawCredit) {
        return rawCredit > 0f && rawCredit < GATE_SEC;
    }

    /** The caller's clock state for the frames that follow: true only when this frame's early stamp AND the
     *  previous frame's both exist, so {@code dt} is a real stamp gap. False = no regime, whatever the credits. */
    public void stampsReady(boolean twoStampsExist) {
        stampsReady = twoStampsExist;
    }

    /**
     * The regime latch, called once a frame with the engine's raw credit and this frame's stamp gap; it sees
     * every frame it is shown, paused ones included. A credit in (0, {@link #GATE_SEC}) restarts the hold; any
     * other frame adds its {@code dt} (when positive) to it. Leaving the regime zeroes the carry: nothing is
     * carried across ungoverned frames.
     *
     * @return the regime AFTER this frame's credit: true = the caller writes {@link #decide}'s multiplier this
     *         frame; always false in {@link Mode#OFF}, once disarmed, or while two stamps do not exist
     */
    public boolean noteCredit(float rawCredit, double dt) {
        if (mode == Mode.OFF || disarmed) {
            return false;
        }
        if (isFloorCredit(rawCredit)) {
            sinceFloorSec = 0d;
        } else if (dt > 0d) {
            sinceFloorSec += dt;
        }
        boolean on = stampsReady && (mode == Mode.ALL || sinceFloorSec < HOLD_SEC);
        if (on) {
            if (!regime) {
                entries++;
            }
            if (dt > 0d && dt < Double.POSITIVE_INFINITY) {
                regimeOnSec += dt;
            }
        } else {
            forgiveCarry();
        }
        regime = on;
        return on;
    }

    /**
     * The multiplier to write for this frame (class javadoc: the arithmetic). Call it only on a frame whose
     * {@link #noteCredit} returned true and that is not paused; outside the regime it returns {@code S} and
     * touches nothing.
     *
     * @return finite and positive, never NaN: an eligible frame's clamped multiplier, {@code S} for a stall,
     *         1 for an {@code S} that is no usable speed (NaN, zero, negative, infinite, or beyond what the
     *         clamp can hold as a float; the carry is then dropped: nothing can be accounted at an unknown speed)
     */
    public float decide(double dt, float rawCredit, float S, float stepScale) {
        lastGoverned = false;
        if (!(S >= SPEED_MIN) || S > SPEED_MAX) {
            forgiveCarry();
            return 1f;
        }
        if (!regime) {
            return S;
        }
        boolean usable = dt > 0d && rawCredit > 0f && rawCredit < Float.POSITIVE_INFINITY
                && stepScale > 0f && stepScale < Float.POSITIVE_INFINITY;
        if (usable && dt < ClockServoLaw.SERVO_OUTLIER_DT_SEC && rawCredit < ClockServoLaw.SERVO_OUTLIER_CREDIT_SEC) {
            double ask = (double) S * dt + carrySec;
            double perMult = (double) rawCredit * stepScale;
            float lo = ClockServoLaw.SERVO_MIN_MULT * S;
            float hi = ClockServoLaw.SERVO_MAX_MULT * S;
            float m = (float) (ask / perMult);
            m = !(m >= lo) ? lo : (m > hi ? hi : m);
            float cap = S * ENGINE_MAX_STEP_SEC;
            float bound = cap / rawCredit;
            if (m >= bound) {
                // the engine multiplies in float: a quotient rounded up would step one ulp over the cap
                m = rawCredit * bound > cap ? Math.nextDown(bound) : bound;
            }
            carrySec = clip(ask - perMult * m);
            governed++;
            lastGoverned = true;
            return m;
        }
        if (usable) {
            carrySec = clip(carrySec + (double) S * Math.min(dt, ClockServoLaw.SERVO_OUTLIER_DT_SEC)
                    - (double) rawCredit * S * stepScale);
        }
        return S;
    }

    /** A paused frame (the engine's own pause flag at the hook, never a zero amount): not governed, nothing owed
     *  across the pause; the caller leaves the engine's multiplier alone. */
    public void paused() {
        lastGoverned = false;
        forgiveCarry();
    }

    /** The caller's hook threw this frame: the frame is not governed and the carry is dropped; the
     *  {@link #MAX_FAULTS}th call disarms the law for good ({@link #armed} false, the regime off). */
    public void fault() {
        lastGoverned = false;
        forgiveCarry();
        if (faults < Integer.MAX_VALUE) {
            faults++;
        }
        if (faults >= MAX_FAULTS) {
            disarmed = true;
            regime = false;
        }
    }

    /** The mode this law was built with (never null). */
    public Mode mode() {
        return mode;
    }

    /** False in {@link Mode#OFF} and after {@link #MAX_FAULTS} faults: the caller's hook returns at once. */
    public boolean armed() {
        return mode != Mode.OFF && !disarmed;
    }

    /** The regime after the last {@link #noteCredit} (false after a disarming {@link #fault}). */
    public boolean regime() {
        return regime;
    }

    /** True when the last {@link #decide} took the eligible branch (the frame was stepped by its own wall time);
     *  false for a stall, a pause, a fault, or a call outside the regime. */
    public boolean lastGoverned() {
        return lastGoverned;
    }

    /** Frames {@link #decide} stepped by their own wall time, ever (&gt;= 0). */
    public long governed() {
        return governed;
    }

    /** Sim seconds owed (positive: the sim is behind the wall) or over-run (negative), within
     *  +-{@link #CARRY_CAP_SEC}; 0 outside the regime. */
    public double carrySec() {
        return carrySec;
    }

    /** Times the carry hit {@link #CARRY_CAP_SEC} on either side (&gt;= 0). */
    public int clips() {
        return clips;
    }

    /** Signed sim seconds the law gave up for good: the excess of every clip, plus whatever carry a pause, a
     *  fault or the regime's end discarded. Positive = wall time the sim never ran; negative = sim time run
     *  beyond the wall. It is the law's own account of the bias it knowingly left behind. */
    public double droppedSec() {
        return droppedSec;
    }

    /** {@link #fault} calls so far (&gt;= 0). */
    public int faults() {
        return faults;
    }

    /** Times the regime turned on (&gt;= 0). */
    public int entries() {
        return entries;
    }

    /** Summed {@code dt} of the frames {@link #noteCredit} found inside the regime, seconds (&gt;= 0). */
    public double regimeOnSec() {
        return regimeOnSec;
    }

    private void forgiveCarry() {
        droppedSec += carrySec;
        carrySec = 0d;
    }

    private double clip(double c) {
        if (c > CARRY_CAP_SEC) {
            clips++;
            droppedSec += c - CARRY_CAP_SEC;
            return CARRY_CAP_SEC;
        }
        if (c < -CARRY_CAP_SEC) {
            clips++;
            droppedSec += c + CARRY_CAP_SEC;
            return -CARRY_CAP_SEC;
        }
        if (c != c) {
            clips++; // unreachable with the guards above; a NaN carry would poison every later frame
            return 0d;
        }
        return c;
    }
}
