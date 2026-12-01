package cc.starsector.client;

import cc.starsector.server.runtime.TickRecordCodec;
import java.util.Arrays;

/**
 * The pure builder of one tick record, the {@link TickRecordCodec#W}-int row
 * that a {@link TickRecordOut} takes for each delivered snapshot of the own ship. {@link #fill} writes every slot as
 * the codec's javadoc defines it; the codec only deltas and encodes.
 *
 * <p>WHY on the render thread: the own-state ring is plain arrays whose one writer and one reader is the render
 * thread, so the two frame reads, the quantization and the 16-to-11 write-total merge run where the ring lives and
 * the record leaves the frame as finished ints. Derived compute stays off the frame: the K and arrival-offset
 * windows belong to the sink's daemon, which rebuilds each pairing from {@link TickRecordCodec#MATCH_VALID},
 * {@link TickRecordCodec#LOOP_AGE_US}, {@link TickRecordCodec#K_SAMPLE_US} and {@link TickRecordCodec#WALL_TICK_US}
 * (the offset sample = K plus loop age by definition, so it rides no slot).
 *
 * <p>THE K BASE: {@link TickRecordCodec#K_SAMPLE_US} is RELATIVE, the pair's {@code kSampleNanos} minus the first
 * valid timed pair's under the same generation and round (so that first one reads 0); any pair under a new key,
 * valid or not, drops the base, and the next valid timed pair takes it. An absolute K would need its own wide slot.
 *
 * <p>INVALID PAIR: the matched columns ({@link TickRecordCodec#MATCH_LOC_X} through
 * {@link TickRecordCodec#MATCH_HARD_FLUX}), {@link TickRecordCodec#MATCHED_FRAME}, {@link TickRecordCodec#LOOP_AGE_US}
 * and {@link TickRecordCodec#K_SAMPLE_US} stay 0 with {@link TickRecordCodec#MATCH_VALID} 0, whatever stale values
 * the pair holds. A VALID pair whose matched frame the caller could not read (null, or a frame of another index)
 * keeps {@code MATCH_VALID} 1, because that slot is the clock's pairing, and zeroes only the matched columns,
 * counted in {@link #matchedMisses}.
 *
 * <p>UNITS: the wire's values as integer grid steps (0.25 su, 0.5 u/s, 0.5 deg, 0.5 deg/s; flux, hard flux, hull
 * and CR in 1/255 of their max), the local ones in eighths of the same steps, durations floored to whole
 * microseconds ({@code Math.floorDiv}, so a negative value does not share the zero bin), the wall tick period
 * rounded to whole microseconds. Both facings are normalized into [0, 360) degrees first (the wire slot reads
 * 0 to 719, the local ones 0 to 5759), so the two compare without a seam other than the 0 / 360 wrap.
 *
 * <p>SATURATION: a value its slot cannot hold lands on the slot's nearest bound and counts once in
 * {@link #saturations}: past the int range, outside a documented range (a 1/255 fraction past 0 to 255, a count
 * below 0, an interval below 1 tick, the generation past {@code 0x7FFFFF}, a round id past 0 to 255), a code the
 * slot does not define (written as 0 = unknown), a non-finite value (written as 0) and a fraction on a scale that
 * is not positive (written as 0). The booked velocity totals are the one exception: they WRAP mod 2^32, as the
 * codec defines, because a reader takes their differences.
 *
 * <p>INVARIANT (residency): {@link #fill} allocates nothing, locks nothing, logs nothing; one instance per render
 * thread, never shared. java.* plus the two holders it reads and the codec's compile-time constants.
 */
final class TickRecordBuilder {

    /** Wire steps per unit: 0.25 su, 0.5 u/s, 0.5 deg, 0.5 deg/s. */
    private static final double LOC_STEPS = 4.0;
    private static final double VEL_STEPS = 2.0;
    private static final double DEG_STEPS = 2.0;
    /** 1/255 of the max. */
    private static final double FRACTION_STEPS = 255.0;
    /** The local columns ride in eighths of the wire's steps. */
    private static final double EIGHTHS = 8.0;
    /** One turn in wire facing steps (0.5 deg) and in local facing steps (eighths of that). */
    private static final long WIRE_TURN_STEPS = 720L;
    private static final long LOCAL_TURN_STEPS = 5760L;
    /** {@link TickRecordCodec#LIVE_ACCEL} rides in eighths of 0.5 u/s per s. */
    private static final double ACCEL_STEPS = VEL_STEPS * EIGHTHS;
    /** The largest generation {@link TickRecordCodec#GEN_ROUND} carries; a larger one is capped and counted. */
    static final long GENERATION_CAP = 0x7FFFFFL;
    private static final int ROUND_MASK = 0xFF;
    private static final long NANOS_PER_MICRO = 1000L;

    /**
     * The 16-to-11 write-total merge, own-state ring law id to codec count slot. The three rejoin-side velocity
     * laws share {@link TickRecordCodec#VEL_REJOIN_WRITES}, the three angular-velocity laws
     * {@link TickRecordCodec#ANGVEL_WRITES}, the two flux pins {@link TickRecordCodec#FLUX_WRITES}; -1 = an id
     * with no slot (none today), skipped rather than added into the version slot.
     */
    private static final int[] SLOT_OF_LAW = new int[OwnStateRing.LAW_COUNT];

    static {
        Arrays.fill(SLOT_OF_LAW, -1);
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_RECONCILE_SLEW] = TickRecordCodec.VEL_SLEW_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_STEP_REBASE] = TickRecordCodec.VEL_STEP16_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_GLIDE] = TickRecordCodec.VEL_GLIDE_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_GLIDE_ESCAPE] = TickRecordCodec.VEL_ESCAPE_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_PRE_MATCH_HOLD] = TickRecordCodec.VEL_HOLD_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_REJOIN_FIRST_SIGHT] = TickRecordCodec.VEL_REJOIN_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_PRE_ADOPT_BURN_KILL] = TickRecordCodec.VEL_REJOIN_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_VEL_HARD_SNAP] = TickRecordCodec.VEL_REJOIN_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_ANGVEL_DRONE_FACING] = TickRecordCodec.ANGVEL_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_ANGVEL_PRE_MATCH_HOLD] = TickRecordCodec.ANGVEL_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_HARD_FLUX_PIN] = TickRecordCodec.FLUX_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_FIRE_LANE_FLUX_PIN] = TickRecordCodec.FLUX_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_OVERLOAD_VENT_SLAVE] = TickRecordCodec.OVERLOAD_VENT_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_CR_PIN] = TickRecordCodec.CR_PIN_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_OWN_HULL] = TickRecordCodec.HULL_WRITES;
        SLOT_OF_LAW[OwnStateRing.LAW_ANGVEL_HARD_SNAP] = TickRecordCodec.ANGVEL_WRITES;
    }

    /**
     * Sim ticks since a keyframe-only tier was last asserted (CR_AGE_TICKS / CLOAK_AGE_TICKS). A tier tick equal to
     * {@code neverTick} on a pose that CARRIES the tier is an identity (AWSS) frame, which asserts every tier at its
     * own tick: age 0. Never asserted and not carried, or a tier tick ahead of the tick = {@code Integer.MAX_VALUE}
     * (lens tickrec-1b B S2-2).
     */
    static long tierAge(long tick, long tierTick, long neverTick, boolean carried) {
        if (tierTick == neverTick) {
            return carried ? 0L : Integer.MAX_VALUE;
        }
        return tierTick > tick ? Integer.MAX_VALUE : tick - tierTick;
    }

    /**
     * The wire-side and interval values of one delivered snapshot, in natural units, owned by the caller (allocate
     * once, reuse; every field is read by each {@link #fill}). The pairing's own columns come from the
     * {@link InputEchoClock.Pair}, the local pose from the two {@link OwnStateRing.Frame}s.
     */
    static final class In {
        /** The delivered interval's length in sim ticks, 1 or more. */
        long intervalTicks = 1L;
        /** The ticks of that interval never delivered, 0 or more. */
        long missedTicks;
        /** The delivery stamp, one of the codec's {@code LANE_} codes; 0 = unknown. */
        int lane;
        /** Sim ticks since the keyframe that last carried CR, 0 or more (carried, never assumed). */
        long crAgeTicks;
        /** Sim ticks since the keyframe that last carried the cloak state, 0 or more. */
        long cloakAgeTicks;
        /** This tick's first datagram arrival minus the previous delivered tick's, signed nanos. */
        long arrivalDeltaNanos;
        /** The wire's position, su, signed. */
        float wireLocX;
        float wireLocY;
        /** The wire's velocity, u/s, signed. */
        float wireVelX;
        float wireVelY;
        /** The wire's facing, degrees, any finite value (normalized here). */
        float wireFacing;
        /** The wire's angular velocity, deg/s, signed. */
        float wireAngVel;
        /** The wire's flux and hard flux, flux units in [0, maxFlux]. */
        float wireFlux;
        float wireHardFlux;
        /** The wire's hull, hull units in [0, maxHull]. */
        float wireHull;
        /** The wire's CR, in [0, maxCr]. */
        float wireCr;
        /** The scales of the 1/255 fractions, each above 0: max flux, max hull, max CR. */
        float maxFlux;
        float maxHull;
        float maxCr;
        /** The local hull and CR at the latest frame (the own-state ring stores neither), on the same scales. */
        float localHull;
        float localCr;
        /** The render frames in the delivered interval, 0 or more. */
        long framesInInterval;
        /** The largest render frame dt in the interval, seconds, 0 or more. */
        float maxDtSeconds;
        /** The wire record's flag word, opaque. */
        int wireFlags;
        /** The engine's LIVE acceleration getter, u/s^2 (140 on the Aurora under its system, never the csv's 50). */
        float liveAccel;
        /** Sim ticks per second. */
        float tps;
        /** The sink's cumulative refused records, 0 or more. */
        long drops;
    }

    private boolean keyed;
    private long keyGeneration;
    private int keyRound;
    private boolean based;
    private long baseNanos;

    private final long[] countAcc = new long[TickRecordCodec.W];

    private long saturations;
    private long matchedMisses;
    private long refused;

    /**
     * Writes all {@link TickRecordCodec#W} slots of {@code rec} from one delivered snapshot's pairing, its matched
     * local frame ({@code null} = not read), the latest local frame and the wire-side values. Returns false, writes
     * nothing and counts in {@link #refused} when {@code rec} is null or shorter than the width, or {@code pair},
     * {@code latest} or {@code in} is null (a caller bug: a false return, never a throw on the frame).
     */
    boolean fill(int[] rec, InputEchoClock.Pair pair, OwnStateRing.Frame matchedOrNull, OwnStateRing.Frame latest,
            In in) {
        if (rec == null || rec.length < TickRecordCodec.W || pair == null || latest == null || in == null) {
            refused++;
            return false;
        }
        rec[TickRecordCodec.VERSION_SLOT] = TickRecordCodec.VERSION;
        rec[TickRecordCodec.SIM_TICK] = clamp(pair.tick, 0, Integer.MAX_VALUE);
        rec[TickRecordCodec.INTERVAL_TICKS] = clamp(in.intervalTicks, 1, Integer.MAX_VALUE);
        rec[TickRecordCodec.MISSED_TICKS] = clamp(in.missedTicks, 0, Integer.MAX_VALUE);
        rec[TickRecordCodec.LANE] = lane(in.lane);
        rec[TickRecordCodec.CR_AGE_TICKS] = clamp(in.crAgeTicks, 0, Integer.MAX_VALUE);
        rec[TickRecordCodec.CLOAK_AGE_TICKS] = clamp(in.cloakAgeTicks, 0, Integer.MAX_VALUE);
        rec[TickRecordCodec.ARRIVAL_DELTA_US] = micros(in.arrivalDeltaNanos);
        rec[TickRecordCodec.ECHO_HI] = clamp(pair.hi, 0, Integer.MAX_VALUE);
        rec[TickRecordCodec.TICK_STATE] = tickState(pair.state);

        boolean valid = pair.valid;
        rec[TickRecordCodec.MATCHED_FRAME] = valid ? (int) pair.matchedFrame : 0;
        rec[TickRecordCodec.MATCH_VALID] = valid ? 1 : 0;
        rec[TickRecordCodec.LOOP_AGE_US] = valid ? micros(pair.loopAgeNanos) : 0;

        rec[TickRecordCodec.WIRE_LOC_X] = round((double) in.wireLocX * LOC_STEPS);
        rec[TickRecordCodec.WIRE_LOC_Y] = round((double) in.wireLocY * LOC_STEPS);
        rec[TickRecordCodec.WIRE_VEL_X] = round((double) in.wireVelX * VEL_STEPS);
        rec[TickRecordCodec.WIRE_VEL_Y] = round((double) in.wireVelY * VEL_STEPS);
        rec[TickRecordCodec.WIRE_FACING] = facing(in.wireFacing, DEG_STEPS, WIRE_TURN_STEPS);
        rec[TickRecordCodec.WIRE_ANG_VEL] = round((double) in.wireAngVel * DEG_STEPS);
        rec[TickRecordCodec.WIRE_FLUX] = wireFraction(in.wireFlux, in.maxFlux);
        rec[TickRecordCodec.WIRE_HARD_FLUX] = wireFraction(in.wireHardFlux, in.maxFlux);
        rec[TickRecordCodec.WIRE_HULL] = wireFraction(in.wireHull, in.maxHull);
        rec[TickRecordCodec.WIRE_CR] = wireFraction(in.wireCr, in.maxCr);

        OwnStateRing.Frame m = matchedOrNull;
        if (!valid || m == null || m.frameIndex != pair.matchedFrame) {
            if (valid) {
                matchedMisses++;
            }
            for (int s = TickRecordCodec.MATCH_LOC_X; s <= TickRecordCodec.MATCH_HARD_FLUX; s++) {
                rec[s] = 0;
            }
        } else {
            rec[TickRecordCodec.MATCH_LOC_X] = round((double) m.locX * LOC_STEPS * EIGHTHS);
            rec[TickRecordCodec.MATCH_LOC_Y] = round((double) m.locY * LOC_STEPS * EIGHTHS);
            rec[TickRecordCodec.MATCH_VEL_X] = round((double) m.velX * VEL_STEPS * EIGHTHS);
            rec[TickRecordCodec.MATCH_VEL_Y] = round((double) m.velY * VEL_STEPS * EIGHTHS);
            rec[TickRecordCodec.MATCH_FACING] = facing(m.facing, DEG_STEPS * EIGHTHS, LOCAL_TURN_STEPS);
            rec[TickRecordCodec.MATCH_ANG_VEL] = round((double) m.angVel * DEG_STEPS * EIGHTHS);
            rec[TickRecordCodec.MATCH_FLUX] = localFraction(m.currFlux, in.maxFlux);
            rec[TickRecordCodec.MATCH_HARD_FLUX] = localFraction(m.hardFlux, in.maxFlux);
        }

        rec[TickRecordCodec.LATEST_LOC_X] = round((double) latest.locX * LOC_STEPS * EIGHTHS);
        rec[TickRecordCodec.LATEST_LOC_Y] = round((double) latest.locY * LOC_STEPS * EIGHTHS);
        rec[TickRecordCodec.LATEST_VEL_X] = round((double) latest.velX * VEL_STEPS * EIGHTHS);
        rec[TickRecordCodec.LATEST_VEL_Y] = round((double) latest.velY * VEL_STEPS * EIGHTHS);
        rec[TickRecordCodec.LATEST_FACING] = facing(latest.facing, DEG_STEPS * EIGHTHS, LOCAL_TURN_STEPS);
        rec[TickRecordCodec.LATEST_ANG_VEL] = round((double) latest.angVel * DEG_STEPS * EIGHTHS);
        rec[TickRecordCodec.LATEST_FLUX] = localFraction(latest.currFlux, in.maxFlux);
        rec[TickRecordCodec.LATEST_HARD_FLUX] = localFraction(latest.hardFlux, in.maxFlux);
        rec[TickRecordCodec.LATEST_HULL] = localFraction(in.localHull, in.maxHull);
        rec[TickRecordCodec.LATEST_CR] = localFraction(in.localCr, in.maxCr);

        writeTotals(rec, latest);

        rec[TickRecordCodec.FRAMES_IN_INTERVAL] = clamp(in.framesInInterval, 0, Integer.MAX_VALUE);
        rec[TickRecordCodec.MAX_DT_US] = round((double) in.maxDtSeconds * 1.0e6, 0, Integer.MAX_VALUE);
        rec[TickRecordCodec.LOCAL_FLAGS] = latest.flags;
        rec[TickRecordCodec.WIRE_FLAGS] = in.wireFlags;
        rec[TickRecordCodec.LIVE_ACCEL] = round((double) in.liveAccel * ACCEL_STEPS);
        rec[TickRecordCodec.TPS_CENTI] = round((double) in.tps * 100.0);
        rec[TickRecordCodec.DROPS] = clamp(in.drops, 0, Integer.MAX_VALUE);

        rec[TickRecordCodec.WALL_TICK_US] = wallTickMicros(pair.wallTickNanos);
        rec[TickRecordCodec.K_SAMPLE_US] = kSample(pair);
        rec[TickRecordCodec.GEN_ROUND] = genRound(pair.generation, pair.roundId);
        return true;
    }

    /** Values that did not fit their slot, cumulative (see the class javadoc's saturation list). */
    long saturations() {
        return saturations;
    }

    /** Valid pairs whose matched frame was absent or another frame's, cumulative. */
    long matchedMisses() {
        return matchedMisses;
    }

    /** {@link #fill} calls refused for a null or short argument, cumulative. */
    long refused() {
        return refused;
    }

    /** True once a valid timed pair has set the K base under the current key. */
    boolean hasKBase() {
        return based;
    }

    /** The K base in signed nanos; 0 while {@link #hasKBase} is false. */
    long kBaseNanos() {
        return based ? baseNanos : 0L;
    }

    /** The 13 write-total slots from the latest frame's cumulative law totals. */
    private void writeTotals(int[] rec, OwnStateRing.Frame latest) {
        for (int s = TickRecordCodec.VEL_SLEW_WRITES; s <= TickRecordCodec.HULL_WRITES; s++) {
            countAcc[s] = 0L;
        }
        for (int id = 0; id < OwnStateRing.LAW_COUNT; id++) {
            int slot = SLOT_OF_LAW[id];
            if (slot < 0) {
                continue;
            }
            long c = latest.counts[id];
            if (c < 0L) {
                saturations++;
                c = 0L;
            }
            long acc = countAcc[slot];
            countAcc[slot] = acc > Long.MAX_VALUE - c ? Long.MAX_VALUE : acc + c;
        }
        for (int s = TickRecordCodec.VEL_SLEW_WRITES; s <= TickRecordCodec.HULL_WRITES; s++) {
            rec[s] = clamp(countAcc[s], 0, Integer.MAX_VALUE);
        }
        double sx = 0.0;
        double sy = 0.0;
        for (int id = 0; id < OwnStateRing.VELOCITY_LAW_COUNT; id++) {
            sx += latest.dvx[id];
            sy += latest.dvy[id];
        }
        rec[TickRecordCodec.VEL_BOOKED_DX] = wrap(sx * VEL_STEPS * EIGHTHS);
        rec[TickRecordCodec.VEL_BOOKED_DY] = wrap(sy * VEL_STEPS * EIGHTHS);
    }

    /** The relative K sample; tracks the key on every pair, valid or not, so a new key always drops the base. */
    private int kSample(InputEchoClock.Pair pair) {
        if (!keyed || pair.generation != keyGeneration || pair.roundId != keyRound) {
            keyed = true;
            keyGeneration = pair.generation;
            keyRound = pair.roundId;
            based = false;
            baseNanos = 0L;
        }
        if (!pair.valid || !(pair.wallTickNanos > 0.0) || Double.isInfinite(pair.wallTickNanos)) {
            return 0;
        }
        if (!based) {
            based = true;
            baseNanos = pair.kSampleNanos;
        }
        long k = pair.kSampleNanos;
        long d = k - baseNanos;
        if (((k ^ baseNanos) & (k ^ d)) < 0L) {
            saturations++;
            return k < baseNanos ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        }
        return micros(d);
    }

    /** The wall tick period in whole microseconds, rounded; NaN = no timing = 0, a period that is not a positive
     *  finite value = 0 counted, a positive one under half a microsecond = 1 counted. */
    private int wallTickMicros(double wallTickNanos) {
        if (Double.isNaN(wallTickNanos)) {
            return 0;
        }
        if (!(wallTickNanos > 0.0) || Double.isInfinite(wallTickNanos)) {
            saturations++;
            return 0;
        }
        return round(wallTickNanos / NANOS_PER_MICRO, 1, Integer.MAX_VALUE);
    }

    private int genRound(long generation, int roundId) {
        long g = generation;
        if (g < 0L) {
            saturations++;
            g = 0L;
        } else if (g > GENERATION_CAP) {
            saturations++;
            g = GENERATION_CAP;
        }
        if (roundId < 0 || roundId > ROUND_MASK) {
            saturations++;
        }
        return (int) (g << 8) | (roundId & ROUND_MASK);
    }

    private int lane(int code) {
        switch (code) {
            case TickRecordCodec.LANE_AWSD_KEYFRAME:
            case TickRecordCodec.LANE_AWSD_DELTA:
            case TickRecordCodec.LANE_AWSS:
            case 0:
                return code;
            default:
                saturations++;
                return 0;
        }
    }

    /** The clock's state code to the codec's, by name rather than by an assumed equal number. */
    private int tickState(int state) {
        switch (state) {
            case InputEchoClock.STATE_HELD:
                return TickRecordCodec.TICK_HELD;
            case InputEchoClock.STATE_MOVED:
                return TickRecordCodec.TICK_MOVED;
            case InputEchoClock.STATE_GAP:
                return TickRecordCodec.TICK_GAP;
            case InputEchoClock.STATE_NONE:
                return 0;
            default:
                saturations++;
                return 0;
        }
    }

    /** Signed nanos floored to whole microseconds, saturated to the int range. */
    private int micros(long nanos) {
        return clamp(Math.floorDiv(nanos, NANOS_PER_MICRO), Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private int wireFraction(float value, float max) {
        if (!(max > 0f) || Float.isInfinite(max)) {
            saturations++;
            return 0;
        }
        return round((double) value / max * FRACTION_STEPS, 0, 255);
    }

    private int localFraction(float value, float max) {
        if (!(max > 0f) || Float.isInfinite(max)) {
            saturations++;
            return 0;
        }
        return round((double) value / max * FRACTION_STEPS * EIGHTHS);
    }

    /** Degrees normalized into [0, 360), then rounded to {@code stepsPerDeg} and wrapped into [0, turn). */
    private int facing(float deg, double stepsPerDeg, long turn) {
        if (Float.isNaN(deg) || Float.isInfinite(deg)) {
            saturations++;
            return 0;
        }
        double n = (double) deg % 360.0;
        if (n < 0.0) {
            n += 360.0;
        }
        long q = Math.round(n * stepsPerDeg);
        if (q >= turn) {
            q -= turn;
        }
        return (int) q;
    }

    private int round(double v) {
        return round(v, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private int round(double v, int lo, int hi) {
        if (Double.isNaN(v)) {
            saturations++;
            return 0;
        }
        return clamp(Math.round(v), lo, hi);
    }

    /** Rounds and wraps mod 2^32 (never saturates); a non-finite value is 0, counted. */
    private int wrap(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            saturations++;
            return 0;
        }
        return (int) Math.round(v);
    }

    private int clamp(long v, int lo, int hi) {
        if (v < lo) {
            saturations++;
            return lo;
        }
        if (v > hi) {
            saturations++;
            return hi;
        }
        return (int) v;
    }
}
