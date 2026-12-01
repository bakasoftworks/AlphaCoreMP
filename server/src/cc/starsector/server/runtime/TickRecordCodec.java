package cc.starsector.server.runtime;

import java.util.Base64;

/**
 * The shared codec of the client's per-tick diagnostic record: one fixed-width row of {@link #W} ints per
 * DELIVERED snapshot, packed into a block of at most {@link #MAX_RECORDS} records and carried as one text token on a
 * sidelog row. The client's encoder and the offline reader's decoder are this SAME class, bundled into the mod jar the
 * way {@link WireKnob} is, so the two sides cannot drift. B-legal by construction: java.lang plus
 * {@code java.util.Base64} only, no I/O, no reflection, no logging, no state past constants, and no nested, anonymous
 * or lambda class, so it compiles to exactly one class file.
 *
 * <p>Record shape: slot {@link #VERSION_SLOT} carries {@link #VERSION} in EVERY record and an unused slot holds 0.
 * Values are ints only: the record builder quantizes before the codec sees them. Wire values ride as INTEGER GRID
 * STEPS (position 0.25 su, velocity 0.5 u/s, facing 0.5 deg, angular velocity 0.5 deg/s; flux, hard flux, hull and CR
 * in 1/255 of their max); the local values at the matched and at the latest frame ride in EIGHTHS of the same steps.
 *
 * <p>Payload: for each record in order, each slot's value minus the same slot of the previous record (an all-zero
 * record before the first one, so every block decodes on its own and a dropped block never breaks the next), in
 * wrapping 32-bit arithmetic, zigzag-mapped and written as an unsigned LEB128 varint (7 bits a byte, low group first,
 * 0x80 = more follows, 1 to 5 bytes, a fifth byte at most 0x0F); a held slot therefore costs one zero byte. The bytes
 * ride as STANDARD base64 (RFC 4648 section 4: A-Z a-z 0-9 + /, '=' padded, no line breaks), never the url or the MIME
 * alphabet: the sidelog row tokenizer takes the first standalone {@code dmg-word} token anywhere in a row, and a url
 * alphabet '-' could mint one. There is no header: the record count and the width ride the row's own {@code n=} and
 * {@code w=} tokens, which the caller passes in.
 *
 * <p>Decoding reads a sidelog line, never wire input, but it is still parsed text: every length is bounded before the
 * work it guards, and {@link #decodeInto} answers a refusal token, never a throw.
 *
 *
 */
public final class TickRecordCodec {

    /** The record width in ints; every record of every version-1 block is exactly this wide. */
    public static final int W = 64;
    /** The codec version, stamped by the caller into slot {@link #VERSION_SLOT} of every record. */
    public static final int VERSION = 1;
    /** The most records one block carries: one per tick, a partial block flushed early. */
    public static final int MAX_RECORDS = 30;
    /** A zigzag-mapped 32-bit value never needs more than five 7-bit groups. */
    private static final int MAX_VARINT_BYTES = 5;

    /** The codec version, equal to {@link #VERSION} in every record. */
    public static final int VERSION_SLOT = 0;
    /** The delivered snapshot's sim tick, 0 or more. */
    public static final int SIM_TICK = 1;
    /** The delivered interval's length in sim ticks, 1 or more. */
    public static final int INTERVAL_TICKS = 2;
    /** The ticks of that interval that were never delivered, 0 or more. */
    public static final int MISSED_TICKS = 3;
    /** The delivery stamp: {@link #LANE_AWSD_KEYFRAME}, {@link #LANE_AWSD_DELTA}, {@link #LANE_AWSS}, 0 = unknown. */
    public static final int LANE = 4;
    /** Sim ticks since the keyframe that last carried CR, 0 or more: carried, never an assumed 15 (16 to 28 seen). */
    public static final int CR_AGE_TICKS = 5;
    /** Sim ticks since the keyframe that last carried the cloak state, 0 or more; the same carried-age rule as CR. */
    public static final int CLOAK_AGE_TICKS = 6;
    /** This tick's first datagram arrival minus the previous delivered tick's, in microseconds (signed). */
    public static final int ARRIVAL_DELTA_US = 7;
    /** hi(T): the MINIMUM snapHiSeen over the tick's SNAP datagrams, the newest UP seq the server got; 0 or more. */
    public static final int ECHO_HI = 8;
    /** The echo bracket state: {@link #TICK_HELD}, {@link #TICK_MOVED}, {@link #TICK_GAP}, or 0 = unknown. */
    public static final int TICK_STATE = 9;
    /** t*(T): the render frame index of the send of hi(T), its low 32 bits. */
    public static final int MATCHED_FRAME = 10;
    /** 1 = {@link #MATCHED_FRAME} is valid; 0 = a send-ring miss or a generation / round mismatch. */
    public static final int MATCH_VALID = 11;
    /** L(T) = firstArrival(T) - sendNanos(hi(T)), in microseconds. */
    public static final int LOOP_AGE_US = 12;

    /** The wire's X position, in 0.25 su steps (signed). */
    public static final int WIRE_LOC_X = 13;
    /** The wire's Y position, in 0.25 su steps (signed). */
    public static final int WIRE_LOC_Y = 14;
    /** The wire's X velocity, in 0.5 u/s steps (signed). */
    public static final int WIRE_VEL_X = 15;
    /** The wire's Y velocity, in 0.5 u/s steps (signed). */
    public static final int WIRE_VEL_Y = 16;
    /** The wire's facing, in 0.5 deg steps, 0 to 719. */
    public static final int WIRE_FACING = 17;
    /** The wire's angular velocity, in 0.5 deg/s steps (signed). */
    public static final int WIRE_ANG_VEL = 18;
    /** The wire's flux, in 1/255 of max flux, 0 to 255. */
    public static final int WIRE_FLUX = 19;
    /** The wire's hard flux, in 1/255 of max flux, 0 to 255. */
    public static final int WIRE_HARD_FLUX = 20;
    /** The wire's hull, in 1/255 of max hull, 0 to 255. */
    public static final int WIRE_HULL = 21;
    /** The wire's CR, in 1/255 of max CR, 0 to 255. */
    public static final int WIRE_CR = 22;

    /** The local X position at the matched frame, in eighths of 0.25 su (the own-state ring stores no hull or CR). */
    public static final int MATCH_LOC_X = 23;
    /** The local Y position at the matched frame, in eighths of 0.25 su. */
    public static final int MATCH_LOC_Y = 24;
    /** The local X velocity at the matched frame, in eighths of 0.5 u/s. */
    public static final int MATCH_VEL_X = 25;
    /** The local Y velocity at the matched frame, in eighths of 0.5 u/s. */
    public static final int MATCH_VEL_Y = 26;
    /** The local facing at the matched frame, in eighths of 0.5 deg. */
    public static final int MATCH_FACING = 27;
    /** The local angular velocity at the matched frame, in eighths of 0.5 deg/s. */
    public static final int MATCH_ANG_VEL = 28;
    /** The local flux at the matched frame, in eighths of 1/255 of max flux. */
    public static final int MATCH_FLUX = 29;
    /** The local hard flux at the matched frame, in eighths of 1/255 of max flux. */
    public static final int MATCH_HARD_FLUX = 30;

    /** The local X position at the latest frame, in eighths of 0.25 su. */
    public static final int LATEST_LOC_X = 31;
    /** The local Y position at the latest frame, in eighths of 0.25 su. */
    public static final int LATEST_LOC_Y = 32;
    /** The local X velocity at the latest frame, in eighths of 0.5 u/s. */
    public static final int LATEST_VEL_X = 33;
    /** The local Y velocity at the latest frame, in eighths of 0.5 u/s. */
    public static final int LATEST_VEL_Y = 34;
    /** The local facing at the latest frame, in eighths of 0.5 deg. */
    public static final int LATEST_FACING = 35;
    /** The local angular velocity at the latest frame, in eighths of 0.5 deg/s. */
    public static final int LATEST_ANG_VEL = 36;
    /** The local flux at the latest frame, in eighths of 1/255 of max flux. */
    public static final int LATEST_FLUX = 37;
    /** The local hard flux at the latest frame, in eighths of 1/255 of max flux. */
    public static final int LATEST_HARD_FLUX = 38;
    /** The local hull at the latest frame, in eighths of 1/255 of max hull. */
    public static final int LATEST_HULL = 39;
    /** The local CR at the latest frame, in eighths of 1/255 of max CR. */
    public static final int LATEST_CR = 40;

    /** The cumulative booked velocity writes, X, in eighths of 0.5 u/s; wraps mod 2^32 (a reader takes differences). */
    public static final int VEL_BOOKED_DX = 41;
    /** The cumulative booked velocity writes, Y, in eighths of 0.5 u/s; wraps mod 2^32 (a reader takes differences). */
    public static final int VEL_BOOKED_DY = 42;
    /** The cumulative velocity write count of the OwnVelReconcileLaw slew. */
    public static final int VEL_SLEW_WRITES = 43;
    /** The cumulative velocity write count of the step rebase. */
    public static final int VEL_STEP16_WRITES = 44;
    /** The cumulative velocity write count of the velocity glide. */
    public static final int VEL_GLIDE_WRITES = 45;
    /** The cumulative velocity write count of the glide escape. */
    public static final int VEL_ESCAPE_WRITES = 46;
    /** The cumulative velocity write count of the pre-match hold. */
    public static final int VEL_HOLD_WRITES = 47;
    /** The cumulative velocity write count of RejoinRebaselineLane, its hardSnapToPose included. */
    public static final int VEL_REJOIN_WRITES = 48;
    /** The cumulative count of own angular-velocity writes (count only). */
    public static final int ANGVEL_WRITES = 49;
    /** The cumulative count of own flux pin writes (count only). */
    public static final int FLUX_WRITES = 50;
    /** The cumulative count of own overload / vent slave writes (count only). */
    public static final int OVERLOAD_VENT_WRITES = 51;
    /** The cumulative count of own CR pin writes (count only). */
    public static final int CR_PIN_WRITES = 52;
    /** The cumulative count of own hull writes (count only). */
    public static final int HULL_WRITES = 53;

    /** The render frames in the delivered interval, 0 or more. */
    public static final int FRAMES_IN_INTERVAL = 54;
    /** The largest render frame dt in the interval, in microseconds, 0 or more. */
    public static final int MAX_DT_US = 55;
    /** The own-state ring's flags word, opaque to the codec. */
    public static final int LOCAL_FLAGS = 56;
    /** The wire record's flag word, opaque to the codec. */
    public static final int WIRE_FLAGS = 57;
    /** The engine's LIVE acceleration getter, in eighths of 0.5 u/s per s (140 u/s^2 = 2240), never the csv base. */
    public static final int LIVE_ACCEL = 58;
    /** Sim ticks per second x 100. */
    public static final int TPS_CENTI = 59;
    /** The drop count, cumulative. */
    public static final int DROPS = 60;
    /**
     * One sample of the tick-to-client-time window, in microseconds: the send time of the UP numbered {@link #ECHO_HI}
     * minus this tick's index times the wall tick period, minus the first valid timed sample under this record's
     * {@link #GEN_ROUND} (so that first one is 0); 0 when {@link #MATCH_VALID} is 0. The arrival-offset sample is this
     * plus {@link #LOOP_AGE_US}, so it rides no slot of its own.
     */
    public static final int K_SAMPLE_US = 61;
    /** The wall tick period the pair was timed under, in whole microseconds; 0 = no timing was set. */
    public static final int WALL_TICK_US = 62;
    /** The block key: the generation (capped at 0x7FFFFF) times 256 plus the round id [0, 255]; a block never spans two. */
    public static final int GEN_ROUND = 63;

    /** {@link #LANE}: an AWSD keyframe. */
    public static final int LANE_AWSD_KEYFRAME = 1;
    /** {@link #LANE}: an AWSD delta. */
    public static final int LANE_AWSD_DELTA = 2;
    /** {@link #LANE}: an AWSS snapshot. */
    public static final int LANE_AWSS = 3;

    /** {@link #TICK_STATE}: bracket partner T-k is present and hi(T) equals its hi: no newer UP reached the server. */
    public static final int TICK_HELD = 1;
    /** {@link #TICK_STATE}: the bracket partner T-k is present and hi(T) rose past its hi. */
    public static final int TICK_MOVED = 2;
    /**
     * {@link #TICK_STATE}: the bracket partner is absent or keyed to another generation / round, so there is no
     * bracket. The partner is the stride tick T-k (k = the delivered snapshot stride, 1 by default), never literally
     * T-1, so a stride above 1 does not read as a gap on every tick.
     */
    public static final int TICK_GAP = 3;

    /** Refusal: the text or the out array is null. */
    public static final String REFUSED_NULL_ARG = "null-arg";
    /** Refusal: the record count is outside 1 to {@link #MAX_RECORDS}. */
    public static final String REFUSED_N_RANGE = "n-range";
    /** Refusal: the row's width is not {@link #W}. */
    public static final String REFUSED_WIDTH = "width";
    /** Refusal: the out array holds fewer than n x {@link #W} ints. */
    public static final String REFUSED_OUT_SHORT = "out-short";
    /** Refusal: the text is longer than {@link #maxChars} allows for n records. */
    public static final String REFUSED_TOO_LONG = "too-long";
    /** Refusal: the text is empty or not a whole number of 4-char groups (padding is required). */
    public static final String REFUSED_LENGTH = "length";
    /** Refusal: the standard base64 decoder rejected the text. */
    public static final String REFUSED_BASE64 = "base64";
    /** Refusal: a varint runs past 5 bytes, or its fifth byte is above 0x0F. */
    public static final String REFUSED_VARINT = "varint";
    /** Refusal: the bytes end before n x {@link #W} values. */
    public static final String REFUSED_TRUNCATED = "truncated";
    /** Refusal: bytes are left over after n x {@link #W} values. */
    public static final String REFUSED_TRAILING = "trailing";
    /** Refusal: some record's slot {@link #VERSION_SLOT} is not {@link #VERSION}. */
    public static final String REFUSED_VERSION = "version";

    private TickRecordCodec() {
    }

    /**
     * The longest text a block of {@code n} records can encode to: every value at its 5-byte worst case, base64 padded.
     *
     * @param n the record count, 1 to {@link #MAX_RECORDS}
     * @throws IllegalArgumentException when {@code n} is outside that range (a caller bug)
     */
    public static int maxChars(int n) {
        if (n < 1 || n > MAX_RECORDS) {
            throw new IllegalArgumentException("n is outside 1..MAX_RECORDS");
        }
        return 4 * ((n * W * MAX_VARINT_BYTES + 2) / 3);
    }

    /**
     * Encodes {@code n} records, flat (record r starts at {@code r * W}), as the block's base64 text. The slots ride
     * as given: the caller stamps slot {@link #VERSION_SLOT}. Ints past {@code n * W} are never read.
     *
     * @throws IllegalArgumentException when {@code records} is null, {@code n} is outside 1 to {@link #MAX_RECORDS} or
     *         the array is shorter than {@code n * W} (a caller bug, never input)
     */
    public static String encode(int[] records, int n) {
        if (records == null) {
            throw new IllegalArgumentException("records is null");
        }
        if (n < 1 || n > MAX_RECORDS) {
            throw new IllegalArgumentException("n is outside 1..MAX_RECORDS");
        }
        int values = n * W;
        if (records.length < values) {
            throw new IllegalArgumentException("records is shorter than n * W");
        }
        byte[] buf = new byte[values * MAX_VARINT_BYTES];
        int at = 0;
        for (int i = 0; i < values; i++) {
            int delta = records[i] - (i < W ? 0 : records[i - W]);
            int zig = (delta << 1) ^ (delta >> 31);
            while ((zig & ~0x7F) != 0) {
                buf[at++] = (byte) ((zig & 0x7F) | 0x80);
                zig >>>= 7;
            }
            buf[at++] = (byte) zig;
        }
        byte[] used = new byte[at];
        System.arraycopy(buf, 0, used, 0, at);
        return Base64.getEncoder().encodeToString(used);
    }

    /**
     * Decodes one block's text into {@code out[0 .. n * W)}. Answers null when the block is accepted, else exactly one
     * {@code REFUSED_*} token; it never throws, and the caller counts the refusals. The checks run in this order, each
     * before the work it guards: null arguments, n, the width, the out length, the text length against
     * {@link #maxChars}, the 4-char grouping, the base64 decode, each varint's length, too few values, left-over
     * bytes, and last every record's version slot. On a refusal {@code out} may hold a partly decoded prefix.
     *
     * @param b64 the row's text token
     * @param n the row's record count token, accepted in 1 to {@link #MAX_RECORDS}
     * @param w the row's width token, accepted only as {@link #W}
     * @param out the destination, at least {@code n * W} ints; ints past {@code n * W} are never written
     */
    public static String decodeInto(String b64, int n, int w, int[] out) {
        if (b64 == null || out == null) {
            return REFUSED_NULL_ARG;
        }
        if (n < 1 || n > MAX_RECORDS) {
            return REFUSED_N_RANGE;
        }
        if (w != W) {
            return REFUSED_WIDTH;
        }
        int values = n * W;
        if (out.length < values) {
            return REFUSED_OUT_SHORT;
        }
        int chars = b64.length();
        if (chars > maxChars(n)) {
            return REFUSED_TOO_LONG;
        }
        if (chars == 0 || (chars & 3) != 0) {
            return REFUSED_LENGTH;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException notBase64) {
            return REFUSED_BASE64;
        }
        int at = 0;
        for (int i = 0; i < values; i++) {
            int zig = 0;
            for (int shift = 0; ; shift += 7) {
                if (at >= bytes.length) {
                    return REFUSED_TRUNCATED;
                }
                int b = bytes[at++] & 0xFF;
                if (shift == 7 * (MAX_VARINT_BYTES - 1)) {
                    if (b > 0x0F) {
                        return REFUSED_VARINT;
                    }
                    zig |= b << shift;
                    break;
                }
                zig |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            int delta = (zig >>> 1) ^ -(zig & 1);
            out[i] = (i < W ? 0 : out[i - W]) + delta;
        }
        if (at != bytes.length) {
            return REFUSED_TRAILING;
        }
        for (int r = 0; r < n; r++) {
            if (out[r * W + VERSION_SLOT] != VERSION) {
                return REFUSED_VERSION;
            }
        }
        return null;
    }
}
