package cc.starsector.client;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * The input-echo clock, a pure meter that pairs each delivered
 * snapshot tick with the client UP datagram whose seq the server echoed on it, and turns those pairs
 * into a tick-to-client-time map K, a loop-age spread and a quality word.
 *
 * <p>WHY: the server stamps every SNAP datagram with snapHiSeen, the newest UP seq it had RECEIVED (not
 * applied) when it emitted that tick. It takes its input once per tick between two emits, so the input
 * c(T) that tick T consumed obeys hi(T-1) &lt;= c(T) &lt;= hi(T): a pair is EXACT when the echo held (the
 * starved re-apply) and at most one tick early when it moved. Remembering when each seq left the client
 * and when each tick's first SNAP datagram arrived yields the loop age L(T) = firstArrival(T) -
 * sendNanos(hi(T)) and the render frame t*(T) whose values the server had, with no wire byte added.
 *
 * <p>PARTS, each with ONE thread (no lock, no allocation after the constructor, no string built on a
 * record or pair path):
 * <ul>
 * <li>SEND ring ({@link #SEND_CAPACITY} slots, slot = seq &amp; mask): written by the thread that sends
 *     the UP datagrams, {@link #recordSend}.</li>
 * <li>TICK ring ({@link #TICK_CAPACITY} slots, slot = simTick &amp; mask): written by the thread that
 *     reads the DOWN datagrams, fed SNAP datagrams only, {@link #recordSnap}.</li>
 * <li>PAIRING: one {@link #pair} call per delivered snapshot tick, plus its settings
 *     {@link #setStride} and {@link #setTickTiming}, all on one thread.</li>
 * <li>ACCUMULATOR: {@link #add}, {@link #summarize}, {@link #clear}, all on one thread (the pairing
 *     thread or another, never two).</li>
 * <li>Counters: monotone longs, each with one writer, readable from any thread.</li>
 * </ul>
 *
 * <p>INVARIANT (a stale slot is a miss, never a wrong pairing): every slot stores its FULL key, the
 * send key (generation, seq) or the tick key (generation, roundId, simTick), beside a guard word. A
 * writer sets the guard to {@link #GUARD_WRITING}, writes the key and the fields, then sets the guard to
 * its next write count; a reader reads the guard, copies the key and the fields, reads the guard again,
 * and counts any guard change, an unpublished slot or a key mismatch as a MISS. There is no retry loop.
 * The guard is a write count rather than the key itself, so a same-key rewrite between the two reads
 * (a later datagram of the same tick merging in) is a miss too. Nothing here names a seq consumed or
 * never consumed: client-side a seq is only SENT or ECHOED. The server keeps one queued UP and
 * overwrites it, so many seqs are never taken; only an offline reading of the server's own take
 * records can label them.
 *
 * <p>K estimates the FAN (the server's emit), not the take: its bias is stated as {@link #BIAS} wherever
 * K is printed and is never corrected here. The spread is percentiles plus a bimodality pair over a 1 ms
 * histogram, never a mean. The quality word is printed and gates nothing.
 *
 * <p>VALUE DOMAINS: generation = long &gt;= 0, one per server core (a re-admit mints a new core whose seq
 * restarts at 1, so nothing pairs across it); seq and snapHiSeen = an unsigned 32-bit value held in a
 * long, [0, 0xFFFFFFFF] (the wire refuses anything wider, so neither wraps inside one core; hi 0 =
 * nothing echoed yet); roundId = [0, 255]; simTick = long &gt;= 0; every nanos value is SIGNED
 * (System.nanoTime) and only ever compared by difference; frameIndex = the caller's render-frame
 * counter, any long. A record outside its domain is refused and counted, never stored. java.* only, so
 * the game-free verifier keeps this class and its smoke runs with no engine jar.
 */
public final class InputEchoClock {

    /** Send-ring slots (a power of two): about 2.9 s of UP sends at 700 fps. */
    public static final int SEND_CAPACITY = 2048;
    /** Tick-ring slots (a power of two): about 4.3 s of ticks at 120 Hz. */
    public static final int TICK_CAPACITY = 512;
    /** The K window holds the last this-many VALID timed pairs; counted in pairs, never ticks. */
    public static final int WINDOW_PAIRS = 64;
    /** Fewer valid pairs than this in the K window reads {@link #QUALITY_THIN}. */
    public static final int THIN_PAIRS = 32;
    /** A second-largest cluster share at or above this (and a wide enough gap) reads {@link #QUALITY_BIMODAL}. */
    public static final double BIMODAL_SHARE = 0.10;
    /** Loop-age histogram bins; L below bin 0 or past the last bin is clamped into the end bin and counted. */
    public static final int HIST_BINS = 256;
    /** One histogram bin: 1 ms. */
    public static final long BIN_NANOS = 1_000_000L;
    /** The largest delivered snapshot stride {@link #setStride} accepts (the smallest is 1). */
    public static final int MAX_STRIDE = 64;
    /** The widest seq / snapHiSeen value (the wire's unsigned 32-bit field). */
    public static final long U32_MAX = 0xFFFFFFFFL;
    /** The widest roundId (the envelope's one-byte field). */
    public static final int ROUND_MAX = 0xFF;

    /** Pair state: tick T itself did not read clean, so there is no bracket and no state. */
    public static final int STATE_NONE = 0;
    /** Pair state: hi equals the partner tick's hi, so c(T) == hi(T) exactly. */
    public static final int STATE_HELD = 1;
    /** Pair state: hi rose over the partner tick's, so hi(T) is an estimate at most one tick early. */
    public static final int STATE_MOVED = 2;
    /** Pair state: the partner tick is absent or under another key, so there is no bracket. */
    public static final int STATE_GAP = 3;

    /** Quality word: fewer than {@link #THIN_PAIRS} valid pairs in the window. */
    public static final String QUALITY_THIN = "thin";
    /** Quality word: two loop-age clusters, the smaller still a real share and half a tick or more apart. */
    public static final String QUALITY_BIMODAL = "bimodal";
    /** Quality word: p99 - p50 of the loop age is more than one wall tick period. */
    public static final String QUALITY_WIDE = "wide";
    /** Quality word: none of the above. */
    public static final String QUALITY_OK = "ok";
    /** The bias K carries, stated and never corrected: it maps ticks to the server's emit (the fan). */
    public static final String BIAS = "fan";

    /** Guard of a slot never written: reads as absent. */
    static final long GUARD_EMPTY = 0L;
    /** Guard of a slot mid-write: reads as torn. Published guards are write counts, always &gt; 0. */
    static final long GUARD_WRITING = -1L;

    /** Read outcomes of the two-part slot reads. */
    static final int READ_OK = 0;
    static final int READ_KEY = 1;
    static final int READ_TORN = 2;
    static final int READ_GENERATION = 3;

    private static final double NANOS_PER_SECOND = 1.0e9;
    private static final long NANOS_PER_MS = 1_000_000L;
    private static final int SEND_MASK = SEND_CAPACITY - 1;
    private static final int TICK_MASK = TICK_CAPACITY - 1;
    private static final int P10 = 10;
    private static final int P50 = 50;
    private static final int P90 = 90;
    private static final int P99 = 99;

    // Counter slots: each has exactly one writing thread (named beside it).
    private static final int C_SEND_MISS_STALE = 0;      // pairing
    private static final int C_SEND_MISS_TORN = 1;       // pairing
    private static final int C_SEND_MISS_GENERATION = 2; // pairing
    private static final int C_SEND_MISS_NO_ECHO = 3;    // pairing
    private static final int C_TICK_MISS_KEY = 4;        // pairing
    private static final int C_TICK_MISS_TORN = 5;       // pairing
    private static final int C_TICK_MISS_ORDER = 6;      // pairing
    private static final int C_HELD = 7;                 // pairing
    private static final int C_MOVED = 8;                // pairing
    private static final int C_GAP = 9;                  // pairing
    private static final int C_STRIDE_REFUSED = 10;      // pairing
    private static final int C_TIMING_REFUSED = 11;      // pairing
    private static final int C_PAIRS_ADDED = 12;         // accumulator
    private static final int C_CLAMPED = 13;             // accumulator
    private static final int C_SEND_REFUSED = 14;        // send-ring writer
    private static final int C_TICK_REFUSED = 15;        // tick-ring writer
    private static final int COUNTER_SLOTS = 16;

    private final AtomicLongArray counters = new AtomicLongArray(COUNTER_SLOTS);

    // SEND ring (written by the send thread only).
    private final AtomicLongArray sendGuard = new AtomicLongArray(SEND_CAPACITY);
    private final AtomicLongArray sendGeneration = new AtomicLongArray(SEND_CAPACITY);
    private final AtomicLongArray sendSeq = new AtomicLongArray(SEND_CAPACITY);
    private final AtomicLongArray sendNanos = new AtomicLongArray(SEND_CAPACITY);
    private final AtomicLongArray sendFrame = new AtomicLongArray(SEND_CAPACITY);
    private long sendWrites;

    // TICK ring (written by the DOWN reader thread only).
    private final AtomicLongArray tickGuard = new AtomicLongArray(TICK_CAPACITY);
    private final AtomicLongArray tickGeneration = new AtomicLongArray(TICK_CAPACITY);
    private final AtomicLongArray tickRound = new AtomicLongArray(TICK_CAPACITY);
    private final AtomicLongArray tickSimTick = new AtomicLongArray(TICK_CAPACITY);
    private final AtomicLongArray tickHiMin = new AtomicLongArray(TICK_CAPACITY);
    private final AtomicLongArray tickFirstArrival = new AtomicLongArray(TICK_CAPACITY);
    private final AtomicLongArray tickDatagrams = new AtomicLongArray(TICK_CAPACITY);
    private long tickWrites;

    // Pairing thread: settings and the read copies.
    private int stride = 1;
    private double wallTickNanos = Double.NaN;
    private long readSendGeneration;
    private long readSendSeq;
    private long readSendNanos;
    private long readSendFrame;
    private long readTickGeneration;
    private long readTickRound;
    private long readTickSimTick;
    private long readTickHi;
    private long readTickArrival;
    private long readTickDatagrams;

    // Accumulator thread: the K window, the loop-age histogram, the sort copy.
    private final long[] kWindow = new long[WINDOW_PAIRS];
    private final long[] offsetWindow = new long[WINDOW_PAIRS];
    private final long[] sortCopy = new long[WINDOW_PAIRS];
    private final long[] bins = new long[HIST_BINS];
    private int windowHead;
    private int windowCount;
    private double windowTickNanos = Double.NaN;
    private long binTotal;

    /**
     * One pairing's output, owned by the caller (allocate once, reuse); every field is rewritten by each
     * {@link InputEchoClock#pair} call. The raw columns (tick, hi, state, matched frame, valid, loop age)
     * are what a tick record exports; the whole holder is what {@link InputEchoClock#add} takes.
     */
    public static final class Pair {
        /** The delivered snapshot tick T, long &gt;= 0. */
        public long tick;
        /** The generation T was paired under, long &gt;= 0. */
        public long generation;
        /** The round T was paired under, [0, 255]. */
        public int roundId;
        /** hi(T), [0, 0xFFFFFFFF]: the minimum snapHiSeen over T's SNAP datagrams; 0 when T missed. */
        public long hi;
        /** One of the STATE_ codes; {@link InputEchoClock#STATE_NONE} when T itself missed. */
        public int state;
        /** SNAP datagrams merged into T's slot, &gt;= 1 when T read clean, else 0. */
        public long datagrams;
        /** Signed nanos of T's first SNAP datagram (0 when T missed). */
        public long firstArrivalNanos;
        /** True only when T and send(hi(T)) both read clean under this key; the fields below are 0 otherwise. */
        public boolean valid;
        /** Signed nanos the UP numbered hi(T) was sent at. */
        public long sendNanos;
        /** t*(T): the render frame whose values the UP numbered hi(T) carried. */
        public long matchedFrame;
        /** L(T) = firstArrival(T) - sendNanos(hi(T)), signed nanos. */
        public long loopAgeNanos;
        /** The wall tick period dt / S (nanos) the two samples below used; NaN = no timing set, no samples. */
        public double wallTickNanos = Double.NaN;
        /** sendNanos(hi(T)) - T * dt / S: one sample of the K window. */
        public long kSampleNanos;
        /** firstArrival(T) - T * dt / S: one sample of the arrival-offset window. */
        public long offsetSampleNanos;
    }

    /**
     * One {@link InputEchoClock#summarize} result, owned by the caller (allocate once, reuse). The K pair
     * comes from the persisting window, the spread from the histogram block since the previous summarize.
     */
    public static final class Summary {
        /** Valid timed pairs in the K window, [0, {@link InputEchoClock#WINDOW_PAIRS}]. */
        public int windowPairs;
        /** K: the nearest-rank median of the window's sendNanos(hi(T)) - T * dt / S; 0 when the window is empty. */
        public long kNanos;
        /** The nearest-rank p10 of the window's firstArrival(T) - T * dt / S; 0 when the window is empty. */
        public long offsetNanos;
        /** The window's wall tick period (nanos); NaN before the first timed pair. */
        public double wallTickNanos = Double.NaN;
        /** Loop-age samples in this block, clamped ones included. */
        public long samples;
        /** Loop-age percentiles (nearest rank), each the lower edge of its 1 ms bin, in ms; 0 with no samples. */
        public int p50Ms;
        public int p90Ms;
        public int p99Ms;
        /** Clusters of non-empty bins, split by an empty run of half a wall tick period or longer. */
        public int clusters;
        /** The second-largest cluster's share of the block's samples, [0, 0.5]; 0 below two clusters. */
        public double mode2Share;
        /** The distance between the two largest clusters' medians, ms; 0 below two clusters. */
        public int modeGapMs;
        /** One of the QUALITY_ words, tested thin, bimodal, wide, else ok. */
        public String quality = QUALITY_THIN;
    }

    /**
     * Send-ring writer: records the UP datagram numbered {@code seq} of core {@code generation}, sent at
     * {@code sendNanos} and carrying the values of render frame {@code frameIndex}. A seq outside
     * [0, 0xFFFFFFFF] or a negative generation is refused and counted (it would alias a live slot).
     */
    public void recordSend(long generation, long seq, long sendNanosValue, long frameIndex) {
        if (generation < 0L || seq < 0L || seq > U32_MAX) {
            bump(C_SEND_REFUSED);
            return;
        }
        int slot = (int) (seq & SEND_MASK);
        sendGuard.set(slot, GUARD_WRITING);
        sendGeneration.set(slot, generation);
        sendSeq.set(slot, seq);
        sendNanos.set(slot, sendNanosValue);
        sendFrame.set(slot, frameIndex);
        sendGuard.set(slot, ++sendWrites);
    }

    /**
     * Tick-ring writer: records one SNAP datagram of tick {@code simTick} in round {@code roundId} of core
     * {@code generation}, echoing {@code snapHiSeen}, arrived at {@code arrivalNanos}. SNAP only: a
     * tick's CTRL frames can carry a later hi than its snapshot did, and an ACK has no tick. A datagram
     * whose full key already holds its slot merges in (hi = the minimum, datagrams + 1, the first arrival
     * kept); any other key overwrites the slot. Out-of-domain input is refused and counted.
     */
    public void recordSnap(long generation, int roundId, long simTick, long snapHiSeen, long arrivalNanos) {
        if (generation < 0L || roundId < 0 || roundId > ROUND_MAX || simTick < 0L
                || snapHiSeen < 0L || snapHiSeen > U32_MAX) {
            bump(C_TICK_REFUSED);
            return;
        }
        int slot = (int) (simTick & TICK_MASK);
        boolean same = tickGuard.get(slot) > 0L
                && tickSimTick.get(slot) == simTick
                && tickRound.get(slot) == roundId
                && tickGeneration.get(slot) == generation;
        long hi = same ? Math.min(tickHiMin.get(slot), snapHiSeen) : snapHiSeen;
        long datagrams = same ? tickDatagrams.get(slot) + 1L : 1L;
        tickGuard.set(slot, GUARD_WRITING);
        if (!same) {
            tickGeneration.set(slot, generation);
            tickRound.set(slot, roundId);
            tickSimTick.set(slot, simTick);
            tickFirstArrival.set(slot, arrivalNanos);
        }
        tickHiMin.set(slot, hi);
        tickDatagrams.set(slot, datagrams);
        tickGuard.set(slot, ++tickWrites);
    }

    /**
     * Pairing setting: the delivered snapshot stride k (the server sends a snapshot every k ticks). The
     * bracket partner of tick T is tick T - k under the same (generation, round); hi is monotone, so an
     * equal hi at T - k still pins c(T) exactly. A k outside [1, {@link #MAX_STRIDE}] is refused and
     * counted, and the last k stays. A stride change clears nothing.
     */
    public void setStride(int k) {
        if (k < 1 || k > MAX_STRIDE) {
            bump(C_STRIDE_REFUSED);
            return;
        }
        stride = k;
    }

    /**
     * Pairing setting: the sim tick length {@code tickSeconds} (dt) and the sim speed {@code simSpeed}
     * (S), giving the wall tick period dt / S every K sample uses. Each must be finite and &gt; 0, else the
     * call is refused and counted and the last period stays. A changed period clears the K window at the
     * next {@link #add} (pairs from two periods never share a median).
     */
    public void setTickTiming(double tickSeconds, double simSpeed) {
        double period = tickSeconds * NANOS_PER_SECOND / simSpeed;
        if (!(tickSeconds > 0.0) || !(simSpeed > 0.0) || !(period > 0.0) || Double.isInfinite(period)) {
            bump(C_TIMING_REFUSED);
            return;
        }
        wallTickNanos = period;
    }

    /**
     * Pairs delivered snapshot tick {@code simTick} of round {@code roundId} under core
     * {@code generation} into {@code out}: O(1), two tick slots and one send slot. Returns
     * {@code out.valid}. A miss reading T counts a tick miss and leaves the state NONE; otherwise the
     * state is tallied (HELD, MOVED or GAP) and a hi below the partner's (a fault: the server's stamp is
     * monotone) reads GAP and counts a tick miss. hi 0 or a send-slot miss counts a send miss. Every
     * miss leaves the pair invalid with no sample.
     */
    public boolean pair(long generation, int roundId, long simTick, Pair out) {
        out.tick = simTick;
        out.generation = generation;
        out.roundId = roundId;
        out.hi = 0L;
        out.state = STATE_NONE;
        out.datagrams = 0L;
        out.firstArrivalNanos = 0L;
        out.valid = false;
        out.sendNanos = 0L;
        out.matchedFrame = 0L;
        out.loopAgeNanos = 0L;
        out.wallTickNanos = Double.NaN;
        out.kSampleNanos = 0L;
        out.offsetSampleNanos = 0L;
        if (tickEnd(generation, roundId, simTick, tickBegin(simTick), true) != READ_OK) {
            return false;
        }
        long hi = readTickHi;
        long arrival = readTickArrival;
        out.hi = hi;
        out.datagrams = readTickDatagrams;
        out.firstArrivalNanos = arrival;
        long partner = simTick - stride;
        boolean fault = false;
        int state;
        if (partner < 0L || tickEnd(generation, roundId, partner, tickBegin(partner), false) != READ_OK) {
            state = STATE_GAP;
        } else if (readTickHi > hi) {
            state = STATE_GAP;
            fault = true;
            bump(C_TICK_MISS_ORDER);
        } else {
            state = readTickHi == hi ? STATE_HELD : STATE_MOVED;
        }
        out.state = state;
        bump(state == STATE_HELD ? C_HELD : state == STATE_MOVED ? C_MOVED : C_GAP);
        if (fault) {
            return false;
        }
        if (hi == 0L) {
            bump(C_SEND_MISS_NO_ECHO);
            return false;
        }
        if (sendEnd(generation, hi, sendBegin(hi)) != READ_OK) {
            return false;
        }
        long sent = readSendNanos;
        out.sendNanos = sent;
        out.matchedFrame = readSendFrame;
        out.loopAgeNanos = arrival - sent;
        double period = wallTickNanos;
        if (period > 0.0) {
            long tickWall = Math.round(simTick * period);
            out.wallTickNanos = period;
            out.kSampleNanos = sent - tickWall;
            out.offsetSampleNanos = arrival - tickWall;
        }
        out.valid = true;
        return true;
    }

    /**
     * Accumulator: offers one pair. An invalid pair is ignored. A valid pair's loop age lands in the 1 ms
     * histogram (below 0 into bin 0, past the last bin into it, each counted as clamped, never dropped)
     * and counts as added; a timed pair also enters the K window, which first empties when the pair's
     * wall tick period differs from the window's.
     */
    public void add(Pair p) {
        if (!p.valid) {
            return;
        }
        long loopAge = p.loopAgeNanos;
        int bin;
        if (loopAge < 0L) {
            bin = 0;
            bump(C_CLAMPED);
        } else if (loopAge / BIN_NANOS >= HIST_BINS) {
            bin = HIST_BINS - 1;
            bump(C_CLAMPED);
        } else {
            bin = (int) (loopAge / BIN_NANOS);
        }
        bins[bin]++;
        binTotal++;
        double period = p.wallTickNanos;
        if (period > 0.0 && !Double.isInfinite(period)) {
            if (period != windowTickNanos) {
                windowHead = 0;
                windowCount = 0;
                windowTickNanos = period;
            }
            kWindow[windowHead] = p.kSampleNanos;
            offsetWindow[windowHead] = p.offsetSampleNanos;
            windowHead = (windowHead + 1) % WINDOW_PAIRS;
            if (windowCount < WINDOW_PAIRS) {
                windowCount++;
            }
        }
        bump(C_PAIRS_ADDED);
    }

    /**
     * Accumulator: writes K, the arrival offset, the block's loop-age spread and the quality word into
     * {@code out}, then empties the histogram (one block per call); the K window persists until a period
     * change or {@link #clear}. Off the frame: a 64-entry insertion sort plus two 256-bin walks.
     */
    public void summarize(Summary out) {
        int n = windowCount;
        out.windowPairs = n;
        out.wallTickNanos = windowTickNanos;
        out.kNanos = n == 0 ? 0L : windowRank(kWindow, n, P50);
        out.offsetNanos = n == 0 ? 0L : windowRank(offsetWindow, n, P10);
        long total = binTotal;
        out.samples = total;
        int p50 = total == 0L ? 0 : binRank(0, HIST_BINS - 1, total, P50);
        int p99 = total == 0L ? 0 : binRank(0, HIST_BINS - 1, total, P99);
        out.p50Ms = binMs(p50);
        out.p90Ms = total == 0L ? 0 : binMs(binRank(0, HIST_BINS - 1, total, P90));
        out.p99Ms = binMs(p99);

        double halfTick = windowTickNanos / 2.0;
        int clusters = 0;
        long count1 = 0L;
        long count2 = 0L;
        int start1 = 0;
        int end1 = 0;
        int start2 = 0;
        int end2 = 0;
        int runStart = -1;
        int runEnd = -1;
        long runCount = 0L;
        int empty = 0;
        for (int i = 0; i <= HIST_BINS; i++) {
            long c = i < HIST_BINS ? bins[i] : 0L;
            boolean close = runStart >= 0
                    && (i == HIST_BINS || (c != 0L && (double) (empty * BIN_NANOS) >= halfTick));
            if (close) {
                clusters++;
                if (runCount > count1) {
                    count2 = count1;
                    start2 = start1;
                    end2 = end1;
                    count1 = runCount;
                    start1 = runStart;
                    end1 = runEnd;
                } else if (runCount > count2) {
                    count2 = runCount;
                    start2 = runStart;
                    end2 = runEnd;
                }
                runStart = -1;
            }
            if (c == 0L) {
                empty++;
                continue;
            }
            if (runStart < 0) {
                runStart = i;
                runCount = 0L;
            }
            runEnd = i;
            runCount += c;
            empty = 0;
        }
        out.clusters = clusters;
        double share = 0.0;
        int gapBins = 0;
        if (clusters >= 2) {
            share = (double) count2 / (double) total;
            gapBins = Math.abs(binRank(start1, end1, count1, P50) - binRank(start2, end2, count2, P50));
        }
        out.mode2Share = share;
        out.modeGapMs = binMs(gapBins);

        if (n < THIN_PAIRS) {
            out.quality = QUALITY_THIN;
        } else if (share >= BIMODAL_SHARE && (double) (gapBins * BIN_NANOS) >= halfTick) {
            out.quality = QUALITY_BIMODAL;
        } else if ((double) ((p99 - p50) * BIN_NANOS) > windowTickNanos) {
            out.quality = QUALITY_WIDE;
        } else {
            out.quality = QUALITY_OK;
        }

        for (int i = 0; i < HIST_BINS; i++) {
            bins[i] = 0L;
        }
        binTotal = 0L;
    }

    /**
     * Accumulator: empties the K window and the histogram block (a round reset or a pending reset; the
     * caller summarizes first when it wants the partial block). The rings are left alone: their keys
     * already carry the round and the generation, and each ring has its own writer.
     */
    public void clear() {
        windowHead = 0;
        windowCount = 0;
        for (int i = 0; i < HIST_BINS; i++) {
            bins[i] = 0L;
        }
        binTotal = 0L;
    }

    /** The delivered snapshot stride in force, [1, {@link #MAX_STRIDE}] (pairing thread). */
    public int stride() {
        return stride;
    }

    /** The wall tick period dt / S in nanos, NaN before the first accepted timing (pairing thread). */
    public double wallTickNanos() {
        return wallTickNanos;
    }

    /** Valid timed pairs in the K window, [0, {@link #WINDOW_PAIRS}] (accumulator thread). */
    public int windowPairs() {
        return windowCount;
    }

    /** Send misses: the slot held another seq or none (stale, never sent, lapped). */
    public long sendMissStale() {
        return counters.get(C_SEND_MISS_STALE);
    }

    /** Send misses: the slot's guard moved or was mid-write across the read. */
    public long sendMissTorn() {
        return counters.get(C_SEND_MISS_TORN);
    }

    /** Send misses: the slot held the seq under another core generation. */
    public long sendMissGeneration() {
        return counters.get(C_SEND_MISS_GENERATION);
    }

    /** Send misses: hi(T) was 0, the server had echoed nothing yet. */
    public long sendMissNoEcho() {
        return counters.get(C_SEND_MISS_NO_ECHO);
    }

    /** Every send miss, the four reasons summed. */
    public long sendMisses() {
        return sendMissStale() + sendMissTorn() + sendMissGeneration() + sendMissNoEcho();
    }

    /** Tick misses: tick T was absent or its slot held another (generation, round, tick) key. */
    public long tickMissKey() {
        return counters.get(C_TICK_MISS_KEY);
    }

    /** Tick misses: T's slot guard moved or was mid-write across the read. */
    public long tickMissTorn() {
        return counters.get(C_TICK_MISS_TORN);
    }

    /** Tick misses: hi(T) below the partner tick's hi (a fault: the server's stamp is monotone). */
    public long tickMissOrder() {
        return counters.get(C_TICK_MISS_ORDER);
    }

    /** Every tick miss, the three reasons summed. */
    public long tickMisses() {
        return tickMissKey() + tickMissTorn() + tickMissOrder();
    }

    /** Ticks paired HELD. */
    public long heldTicks() {
        return counters.get(C_HELD);
    }

    /** Ticks paired MOVED. */
    public long movedTicks() {
        return counters.get(C_MOVED);
    }

    /** Ticks paired GAP (order faults included). */
    public long gapTicks() {
        return counters.get(C_GAP);
    }

    /** Valid pairs taken by {@link #add} (each one histogrammed). */
    public long pairsAdded() {
        return counters.get(C_PAIRS_ADDED);
    }

    /** Loop-age samples clamped into an end bin (below 0, or past the last bin). */
    public long clampedSamples() {
        return counters.get(C_CLAMPED);
    }

    /** {@link #setStride} calls refused (k outside [1, {@link #MAX_STRIDE}]). */
    public long strideRefusals() {
        return counters.get(C_STRIDE_REFUSED);
    }

    /** {@link #setTickTiming} calls refused (a non-finite or non-positive input or period). */
    public long timingRefusals() {
        return counters.get(C_TIMING_REFUSED);
    }

    /** {@link #recordSend} calls refused (seq outside [0, 0xFFFFFFFF] or a negative generation). */
    public long sendRecordRefusals() {
        return counters.get(C_SEND_REFUSED);
    }

    /** {@link #recordSnap} calls refused (any input outside its domain). */
    public long tickRecordRefusals() {
        return counters.get(C_TICK_REFUSED);
    }

    /**
     * First half of a send-slot read: the first guard read, then the key and fields copied. Split from
     * {@link #sendEnd} so a game-free row can drive a write between the two guard reads.
     */
    long sendBegin(long seq) {
        int slot = (int) (seq & SEND_MASK);
        long guard = sendGuard.get(slot);
        readSendGeneration = sendGeneration.get(slot);
        readSendSeq = sendSeq.get(slot);
        readSendNanos = sendNanos.get(slot);
        readSendFrame = sendFrame.get(slot);
        return guard;
    }

    /** Second half of a send-slot read: the second guard read and the key compare; counts every miss. */
    int sendEnd(long generation, long seq, long firstGuard) {
        long guard = sendGuard.get((int) (seq & SEND_MASK));
        int reason;
        if (firstGuard == GUARD_WRITING || guard != firstGuard) {
            reason = READ_TORN;
            bump(C_SEND_MISS_TORN);
        } else if (firstGuard == GUARD_EMPTY || readSendSeq != seq) {
            reason = READ_KEY;
            bump(C_SEND_MISS_STALE);
        } else if (readSendGeneration != generation) {
            reason = READ_GENERATION;
            bump(C_SEND_MISS_GENERATION);
        } else {
            reason = READ_OK;
        }
        return reason;
    }

    /** First half of a tick-slot read (see {@link #sendBegin}). */
    long tickBegin(long simTick) {
        int slot = (int) (simTick & TICK_MASK);
        long guard = tickGuard.get(slot);
        readTickGeneration = tickGeneration.get(slot);
        readTickRound = tickRound.get(slot);
        readTickSimTick = tickSimTick.get(slot);
        readTickHi = tickHiMin.get(slot);
        readTickArrival = tickFirstArrival.get(slot);
        readTickDatagrams = tickDatagrams.get(slot);
        return guard;
    }

    /**
     * Second half of a tick-slot read. {@code countMiss} = this is tick T's own read (a miss counts as a
     * tick miss); a partner read's miss is the GAP tally instead.
     */
    int tickEnd(long generation, int roundId, long simTick, long firstGuard, boolean countMiss) {
        long guard = tickGuard.get((int) (simTick & TICK_MASK));
        if (firstGuard == GUARD_WRITING || guard != firstGuard) {
            if (countMiss) {
                bump(C_TICK_MISS_TORN);
            }
            return READ_TORN;
        }
        if (firstGuard == GUARD_EMPTY || readTickSimTick != simTick || readTickRound != roundId
                || readTickGeneration != generation) {
            if (countMiss) {
                bump(C_TICK_MISS_KEY);
            }
            return READ_KEY;
        }
        return READ_OK;
    }

    /** Samples in histogram bin {@code bin} of the current block (accumulator thread; for the rows). */
    long binCount(int bin) {
        return bins[bin];
    }

    /** One more on counter {@code slot}; safe because each slot has exactly one writing thread. */
    private void bump(int slot) {
        counters.lazySet(slot, counters.get(slot) + 1L);
    }

    /** Nearest-rank percentile of the first {@code n} window entries (an insertion sort of a copy). */
    private long windowRank(long[] window, int n, int pct) {
        for (int i = 0; i < n; i++) {
            long v = window[i];
            int j = i - 1;
            while (j >= 0 && sortCopy[j] > v) {
                sortCopy[j + 1] = sortCopy[j];
                j--;
            }
            sortCopy[j + 1] = v;
        }
        return sortCopy[(int) (rank(n, pct) - 1L)];
    }

    /** Nearest-rank percentile over bins [from, to] holding {@code count} samples: a bin index. */
    private int binRank(int from, int to, long count, int pct) {
        long target = rank(count, pct);
        long seen = 0L;
        for (int i = from; i < to; i++) {
            seen += bins[i];
            if (seen >= target) {
                return i;
            }
        }
        return to;
    }

    /** The nearest rank ceil(pct * n / 100), in [1, n], in integer arithmetic (no 0.1 * n drift). */
    private static long rank(long n, int pct) {
        long r = (n * pct + 99L) / 100L;
        return r < 1L ? 1L : r;
    }

    /** A bin index (or a count of bins) as whole ms. */
    private static int binMs(int binIndex) {
        return (int) (binIndex * BIN_NANOS / NANOS_PER_MS);
    }
}
