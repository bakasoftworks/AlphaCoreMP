package cc.starsector.client;

/**
 * The own-cloak force patience, sized in TIME from the measured
 * round trip: how long a persistent ON-ness disagreement between the local own cloak and the server's
 * authoritative cloak state must last before the own lane forces the local cloak to the server's state.
 *
 * <p>WHY time, not a snapshot count: a genuine player press leads the server's echo of it by about the
 * round trip (plus up to two server ticks), so the server keeps reporting the pre-press state for that
 * long and the disagreement is expected, never a fork. A patience counted in fresh snapshots is a time
 * that moves with the serve cadence (30 snapshots = 250 ms at 120 Hz, 500 ms at 60 Hz): from a round
 * trip of about 235 ms at 120 Hz the stale server state outlasted it and every own press was forced back
 * to IDLE once. Sizing the wait from the round trip keeps a genuine press unfought at any cadence, while
 * a real fork (a spurious local cloak cycle the server never carries) still collapses within
 * {@code 1.25 x RTT + 200 ms}, never sooner than {@link #FLOOR_MILLIS} and never later than
 * {@link #CAP_MILLIS}, measured over time in which the link DELIVERED ({@link Streak}: a link stall
 * restarts the clock). A stall is a hole sized in the serve's OWN snapshot
 * strides ({@link #GAP_STRIDES}), so a slow serve's healthy spacing is never one.
 *
 * <p>Value domain: {@code rttMillis} = a measured round trip in milliseconds ({@code >= 0}, finite); NaN,
 * a negative or an infinite value = an unmeasured link, which waits the full cap (never force early on
 * an unknown link). {@code disagreeElapsedNanos} = a {@code System.nanoTime()} difference since the
 * streak's first disagreeing snapshot ({@code >= 0}; a negative value is never due).
 * {@code disagreeSamples} = consecutive disagreeing fresh snapshots ({@code >= 1}); {@link #MIN_SAMPLES}
 * of them are required so one sample after a client hitch (a long frame that jumps the elapsed time)
 * never forces. {@code simTick} = the sim tick of the snapshot a sample came from (the plugin's
 * {@code lastSnapshotSimTick}; a round reset re-anchors it, and a non-positive distance is never a stall).
 * {@code strideTicks} = the serve's delivered snapshot stride, {@code WireKnob.SNAP_STRIDE_TICKS}
 * ({@code 1..255} sim ticks a snapshot; {@code 0} = not delivered yet this admission). The functions are
 * pure (no engine types, no state); {@link Streak} is the one stateful piece, a five-field engine-free clock.
 *
 */
final class OwnCloakPatienceLaw {
    /** The shortest patience (ms), whatever the round trip. */
    static final double FLOOR_MILLIS = 250d;
    /** The round-trip multiplier: the press's lead is about one round trip; the extra quarter absorbs jitter. */
    static final double RTT_GAIN = 1.25d;
    /** Fixed slack (ms) over the scaled round trip: up to two server ticks of echo hold plus frame jitter. */
    static final double SLACK_MILLIS = 200d;
    /** The longest patience (ms); also the patience of an unmeasured link. */
    static final double CAP_MILLIS = 2500d;
    /** Consecutive disagreeing fresh snapshots required before a force (one hitch sample never forces). */
    static final int MIN_SAMPLES = 3;

    /**
     * The shortest wall spacing (ms) between two consecutive disagreeing fresh snapshots that can read as
     * a LINK STALL when frames ran in between with nothing fresh: half the slack. A FLOOR, never the whole
     * test: a serve that hands out a snapshot every 8-33 ms (120-30 Hz) shows a longer spacing only across
     * a hole, but under 10 snapshots a second every HEALTHY spacing is longer than this too, so the hole
     * itself is sized in snapshot strides ({@link #GAP_STRIDES}).
     *
     */
    static final double GAP_RESTART_MILLIS = 100d;
    /**
     * How many snapshot strides the sim-tick distance between two samples must EXCEED before the spacing
     * reads as a link stall: at least three snapshots in a row never arrived. WHY ticks, never wall time
     * alone: the serve's cadence is its tick rate x its sim speed / its stride, legal far below 10 Hz
     * (a 10 Hz tick rate, a 0.25 sim speed, any stride), and there a fixed wall bound restarted EVERY
     * sample, so a real fork never collapsed. A healthy serve advances exactly one stride a snapshot at any
     * of those settings; only a hole advances more. KNOWN LIMIT: a freeze of the SERVER's own sim (its
     * ticks stand still, so the first snapshot after it is one stride on) is not a stall here: the clock
     * runs through it, as it did.
     */
    static final int GAP_STRIDES = 3;
    /**
     * Frames that ran WITHOUT a fresh snapshot between two samples before a long spacing reads as a link
     * stall. A slow client frame (a hitch, a sub-10-fps fight) has none: the link kept delivering into
     * the socket while the frame ran, so its time counts and a real fork still collapses at any frame rate.
     */
    static final int GAP_STALE_FRAMES = 2;

    private OwnCloakPatienceLaw() {
    }

    /**
     * True when the spacing between two consecutive disagreeing fresh snapshots was a link stall: more
     * than {@link #GAP_RESTART_MILLIS} of wall time over at least {@link #GAP_STALE_FRAMES} frames that
     * saw nothing fresh, AND more than {@link #GAP_STRIDES} of the serve's snapshot strides of sim ticks
     * (a hole in delivery, never a slow serve's healthy spacing). The streak restarts there: nothing
     * arrived in the stall, a press sent just before it may have been lost with it, and its echo is then
     * no older than the stall's end, so the old clock (which ran on through it) forced a genuine press
     * back as soon as the streak held its third sample: the FIRST one after the stall when two came
     * before it. An undelivered stride ({@code strideTicks} 0 or less) makes no stall claim: with the
     * cadence unknown the clock runs on, so a real fork always collapses.
     */
    static boolean gapRestarts(long sinceLastSampleNanos, int staleFramesBetween, long ticksSinceLastSample,
            int strideTicks) {
        return strideTicks >= 1
                && staleFramesBetween >= GAP_STALE_FRAMES
                && sinceLastSampleNanos > Math.round(GAP_RESTART_MILLIS * 1_000_000d)
                && ticksSinceLastSample > (long) GAP_STRIDES * strideTicks;
    }

    /**
     * One disagree streak's clock: its start, its last sample (wall time and sim tick), its sample count,
     * the empty frames since that sample. A sample {@link #gapRestarts} finds past a stall RESTARTS the
     * streak at itself (one sample, start = now). On a healthy link, at any serve cadence, no spacing
     * qualifies, so the wait is exactly {@link #patienceNanos}: never longer.
     */
    static final class Streak {
        private long sinceNanos;
        private long lastNanos;
        private long lastTick;
        private int samples;
        private int staleFrames;

        /** Forgets the streak (an agreeing sample, a force, any reset of the caller's own streak meter). */
        void clear() {
            samples = 0;
            staleFrames = 0;
        }

        /** A frame that ran with no fresh snapshot (no clock read; saturates far past the gate). */
        void staleFrame() {
            if (staleFrames < Integer.MAX_VALUE) {
                staleFrames++;
            }
        }

        /**
         * Counts a disagreeing fresh snapshot of sim tick {@code simTick} at {@code nowNanos}, on a serve
         * whose delivered stride is {@code strideTicks}; true when a link stall restarted the streak at it.
         */
        boolean disagree(long nowNanos, long simTick, int strideTicks) {
            boolean restarted = samples > 0
                    && gapRestarts(nowNanos - lastNanos, staleFrames, simTick - lastTick, strideTicks);
            if (samples == 0 || restarted) {
                sinceNanos = nowNanos;
                samples = 0;
            }
            samples++;
            lastNanos = nowNanos;
            lastTick = simTick;
            staleFrames = 0;
            return restarted;
        }

        /** The streak's start ({@code System.nanoTime()} domain); meaningful only after a sample. */
        long sinceNanos() {
            return sinceNanos;
        }

        /** {@link OwnCloakPatienceLaw#forceDue} over this streak's own elapsed time and samples. */
        boolean forceDue(long nowNanos, double rttMillis) {
            return OwnCloakPatienceLaw.forceDue(nowNanos - sinceNanos, samples, rttMillis);
        }
    }

    /**
     * The patience in nanoseconds for a round trip of {@code rttMillis}:
     * {@code clamp(RTT_GAIN * rtt + SLACK_MILLIS, FLOOR_MILLIS, CAP_MILLIS)}; an unmeasured link
     * (NaN / negative / infinite) = {@link #CAP_MILLIS}. Range {@code [250 ms, 2500 ms]} in nanoseconds,
     * non-decreasing in {@code rttMillis}.
     */
    static long patienceNanos(double rttMillis) {
        double millis;
        if (Double.isNaN(rttMillis) || Double.isInfinite(rttMillis) || rttMillis < 0d) {
            millis = CAP_MILLIS;
        } else {
            millis = Math.max(FLOOR_MILLIS, Math.min(CAP_MILLIS, RTT_GAIN * rttMillis + SLACK_MILLIS));
        }
        return Math.round(millis * 1_000_000d);
    }

    /**
     * True when a disagreement that has lasted {@code disagreeElapsedNanos} over {@code disagreeSamples}
     * consecutive fresh snapshots is due a force: the elapsed time has reached {@link #patienceNanos} for
     * {@code rttMillis} AND at least {@link #MIN_SAMPLES} samples back it.
     */
    static boolean forceDue(long disagreeElapsedNanos, int disagreeSamples, double rttMillis) {
        return disagreeElapsedNanos >= patienceNanos(rttMillis) && disagreeSamples >= MIN_SAMPLES;
    }
}
