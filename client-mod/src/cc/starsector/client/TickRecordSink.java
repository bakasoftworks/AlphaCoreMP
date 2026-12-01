package cc.starsector.client;

import cc.starsector.server.runtime.TickRecordCodec;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The tick-record sink, the daemon encoder behind
 * {@link TickRecordPort#out}. The render thread offers one fixed-width record per delivered snapshot; this class
 * copies it into a pooled block of up to {@link TickRecordCodec#MAX_RECORDS} records and a daemon thread encodes
 * the block, feeds the echo clock's accumulator and writes the rows through {@link PilotWatchLog} into the SAME
 * sidelog (no new file: a second file would sit outside the player's log switch and outside the debrief).
 *
 * <p>WHO RECORDS: {@link #enabled} = the player's log choice is not {@code none} AND the local knob
 * {@code cc.predict.tickRecord} ({@code off | auto | on}, default {@code auto}) is {@code on}, or {@code auto}
 * while the server delivered its debug bit. The bit is read LIVE per call ({@link MatchConfigFromWire#clientDebug},
 * re-seeded at every admit), never the sticky shot-log lift: a server without the bit, joined after one with it,
 * must not record. With logs at {@code none} or the knob at {@code off} nothing is installed, so the frame pays
 * the default sink's one boolean test.
 *
 * <p>FRONT HALF (render thread, inside {@link #offer}; no lock, no allocation, no wait): one clock read for the
 * rate window, then a copy into the open block. A record whose {@link TickRecordCodec#GEN_ROUND} key differs from
 * the open block's seals that block first (a partial block); {@link TickRecordCodec#MAX_RECORDS} records seal it
 * full. Both pooled blocks busy = the record is dropped and counted. RATE CAP: at most {@link #RATE_CAP} records
 * accepted in any fixed one-second window, the excess dropped and counted: a worst-case record is about 427 chars
 * of payload, 444 with its share of a full block's head and clock row: about 114 K chars a second at the cap, a
 * fifth of the log gate's refill. A host that flips the round every tick makes each record its own block (about 954
 * chars, 245 K a second, 47 % of the refill); the log gate's own bucket stays the hard ceiling (lens tickrec-1b A
 * F1). Every drop also lands in
 * {@link TickRecordPort#sinkDrops}, which the next record carries.
 *
 * <p>HAND-OFF (each block's state is one atomic; exactly one side owns a block at a time): FREE -> OPEN (the
 * render thread claims it) -> SEALED (whoever wins the seal CAS: the render thread at full or at a key change,
 * or the quit flush) -> READY (the winner stamps the hand-off ordinal first) -> ENCODING (the daemon) -> FREE.
 * The record count is published AFTER each copy, so a reader of the count reads only whole records. There is no
 * idle flush: an open partial block leaves at the next key change or at quit, never while the render thread may
 * still fill it.
 *
 * <p>QUIT ({@link #flushAtQuit}, the shutdown path, run by {@link PilotWatchLog#closeSidelog} before its drain):
 * claims the open block by CAS, wakes the daemon and waits at most {@link #QUIT_WAIT_MILLIS} for it to encode
 * every sealed block and print the quit drops row. A force-killed window loses at most one partial block
 * (29 records); a record the render thread copies in the instant the quit claim lands is lost too.
 *
 * <p>DAEMON: per block it stamps the codec version, encodes, prints {@code tickrec block v1}, then reads
 * {@link TickRecordPort#clock} into a local: null = the block row still prints and the clock row is skipped and
 * counted; else a key change clears the accumulator first, each record rebuilds one {@link InputEchoClock.Pair}
 * (the offset sample is K plus the loop age by definition, so it is not carried) and {@code tickrec clock v1}
 * prints the block's summary. K and the offset print RELATIVE to the key's base (base=key). Every
 * {@link #DROPS_PERIOD_NANOS} in which a counter moved, and at quit once a record was ever offered, it prints
 * {@code tickrec drops v1} with the port's four first-vs-warm costs. {@code seq=} numbers the blocks of this
 * process: {@link PilotWatchLog#info} cannot report a refused row, so a refused block row reads as a seq gap.
 *
 * <p>VALUE DOMAIN: the key = generation (bits 8-30, [0, 0x7FFFFF]) and round (bits 0-7, [0, 255]); seq and every
 * counter are longs from 0; t0 = the first record's sim tick as the record carries it.
 *
 * <p>Classloader-B legal (java.lang + java.util.concurrent + the codec); started and pre-warmed at application
 * load ({@link #startAtApplicationLoad}), outside the combat SecurityManager that forbids new class loading.
 */
final class TickRecordSink implements TickRecordOut {

    /** The local knob's property (a sysprop only, no env twin). */
    static final String KNOB_PROPERTY = "cc.predict.tickRecord";
    /** Knob values; {@link #KNOB_JUNK} = an unreadable value (treated as the default with one row). */
    static final int KNOB_OFF = 0;
    static final int KNOB_AUTO = 1;
    static final int KNOB_ON = 2;
    static final int KNOB_JUNK = -1;

    /** Records accepted in one rate window, at most. */
    static final int RATE_CAP = 256;
    /** The fixed rate window, nanos. */
    static final long RATE_WINDOW_NANOS = 1_000_000_000L;
    /** The drops row's period, nanos. */
    static final long DROPS_PERIOD_NANOS = 10_000_000_000L;
    /** The quit flush's bound on its wait for the daemon, ms. */
    static final long QUIT_WAIT_MILLIS = 200L;
    static final String THREAD_NAME = "cc-tickrec-sink";

    private static final int W = TickRecordCodec.W;
    private static final int MAX = TickRecordCodec.MAX_RECORDS;

    private static final int FREE = 0;
    private static final int OPEN = 1;
    private static final int SEALED = 2;
    private static final int READY = 3;
    private static final int ENCODING = 4;

    /** Where the rows go: {@link PilotWatchLog#info} in the product, a collector in the selftest. */
    interface Rows {
        void row(String text);
    }

    /** One pooled block: up to {@link TickRecordCodec#MAX_RECORDS} records, flat. */
    static final class Block {
        final int[] recs = new int[MAX * W];
        final AtomicInteger state = new AtomicInteger(FREE);
        /** Records copied so far, published after each copy (render thread writes, the daemon reads). */
        volatile int count;
        /** The block's GEN_ROUND key; written by the render thread before the block is published open. */
        int key;
        /** The hand-off order, written by the seal winner before the READY store. */
        long ordinal;
    }

    private final int knob;
    private final boolean rowsOn;
    private final Rows rows;
    private final int rateCap;
    private final long rateWindowNanos;
    private final long dropsPeriodNanos;
    private final Block[] blocks = {new Block(), new Block()};
    private final AtomicLong handOffs = new AtomicLong();
    private final AtomicBoolean quitClaimed = new AtomicBoolean();
    private final AtomicBoolean quitRowDone = new AtomicBoolean();
    private final CountDownLatch quitDone = new CountDownLatch(1);
    private final InputEchoClock.Pair pair = new InputEchoClock.Pair();
    private final InputEchoClock.Summary summary = new InputEchoClock.Summary();
    private final long[] lastDrops = new long[14];

    private volatile Thread daemon;
    private volatile boolean closed;
    private volatile boolean quitRequested;
    /** The render thread's open block; volatile so the quit flush can claim it. */
    private volatile Block open;

    // render thread only (the rate window)
    private boolean windowArmed;
    private long windowStartNanos;
    private int windowAccepted;

    // render thread writes (single writer), the daemon and the quit flush read
    private volatile long offers;
    private volatile long accepted;
    private volatile long dropBusy;
    private volatile long dropRate;
    private volatile long offerFaults;

    // the daemon writes (single writer), the quit flush reads
    private volatile long blocksEmitted;
    private volatile long clockSkipped;
    private volatile long encodeErrors;
    private volatile long daemonFaults;
    private volatile long quitLate;
    private boolean havePrevKey;
    private int prevKey;

    TickRecordSink(int knob, boolean rowsOn, Rows rows, int rateCap, long rateWindowNanos, long dropsPeriodNanos) {
        this.knob = knob;
        this.rowsOn = rowsOn;
        this.rows = rows;
        this.rateCap = rateCap;
        this.rateWindowNanos = rateWindowNanos;
        this.dropsPeriodNanos = dropsPeriodNanos;
    }

    /**
     * Application load: reads the knob and the player's log choice ONCE, and installs a started sink into
     * {@link TickRecordPort#out} unless logs are {@code none} or the knob is {@code off} (then the default sink
     * stays and nothing runs). Silent at the default knob; an explicit knob prints one row. Never throws.
     */
    static void startAtApplicationLoad() {
        try {
            if (TickRecordPort.out != TickRecordOut.NOOP) {
                return;
            }
            String raw = System.getProperty(KNOB_PROPERTY);
            int k = knobOf(raw);
            if (k == KNOB_JUNK) {
                PilotWatchLog.info("tickrec knob refused (" + KNOB_PROPERTY + " len=" + raw.length() + ") -> auto");
                k = KNOB_AUTO;
            }
            if (!PilotWatchLog.rowsEnabled() || k == KNOB_OFF) {
                return;
            }
            TickRecordSink sink = new TickRecordSink(k, true, new LogRows(), RATE_CAP, RATE_WINDOW_NANOS,
                    DROPS_PERIOD_NANOS);
            sink.start();
            PilotWatchLog.setPreCloseFlush(new QuitFlush(sink));
            TickRecordPort.out = sink;
            if (raw != null) {
                PilotWatchLog.info("tickrec sink v1 installed knob=" + knobName(k));
            }
        } catch (Throwable t) {
            PilotWatchLog.info("tickrec sink start FAILED " + t.getClass().getSimpleName() + " (the port stays off)");
        }
    }

    /** The knob's value: null or blank = auto; off / auto / on in any case; anything else = {@link #KNOB_JUNK}. */
    static int knobOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return KNOB_AUTO;
        }
        String v = raw.trim();
        if ("off".equalsIgnoreCase(v)) {
            return KNOB_OFF;
        }
        if ("auto".equalsIgnoreCase(v)) {
            return KNOB_AUTO;
        }
        if ("on".equalsIgnoreCase(v)) {
            return KNOB_ON;
        }
        return KNOB_JUNK;
    }

    static String knobName(int k) {
        return k == KNOB_OFF ? "off" : k == KNOB_ON ? "on" : "auto";
    }

    /** The recording gate as a pure function: the player's rows, the knob, the server's live debug bit. */
    static boolean enabledFor(boolean rowsEnabled, int knob, boolean clientDebug) {
        return rowsEnabled && (knob == KNOB_ON || (knob == KNOB_AUTO && clientDebug));
    }

    /** Starts the daemon and pre-warms the encode and format paths (one throwaway block, never printed). */
    void start() {
        int[] warm = new int[W];
        warm[TickRecordCodec.VERSION_SLOT] = TickRecordCodec.VERSION;
        blockRow(0L, 0, 0, 1, TickRecordCodec.encode(warm, 1));
        clockRow(0L, 0, null, summary);
        dropsRow("warm");
        Thread t = new Thread(new Daemon(this), THREAD_NAME);
        t.setDaemon(true);
        daemon = t;
        t.start();
    }

    @Override
    public boolean enabled() {
        return !closed && enabledFor(rowsOn, knob, knob == KNOB_AUTO && MatchConfigFromWire.clientDebug());
    }

    @Override
    public void offer(int[] rec) {
        try {
            if (closed) {
                return;
            }
            offers++;
            if (rec == null || rec.length < W) {
                offerFaults++;
                return;
            }
            long now = System.nanoTime();
            if (!windowArmed || now - windowStartNanos >= rateWindowNanos || now - windowStartNanos < 0L) {
                windowArmed = true;
                windowStartNanos = now;
                windowAccepted = 0;
            }
            if (windowAccepted >= rateCap) {
                dropRate++;
                TickRecordPort.sinkDrops++;
                return;
            }
            int key = rec[TickRecordCodec.GEN_ROUND];
            Block b = open;
            if (b != null && b.state.get() != OPEN) {
                b = null;
                open = null;
            }
            if (b != null && b.key != key) {
                seal(b);
                b = null;
                open = null;
            }
            if (b == null) {
                b = claimFree();
                if (b == null) {
                    dropBusy++;
                    TickRecordPort.sinkDrops++;
                    return;
                }
                b.key = key;
                b.count = 0;
                open = b;
            }
            int n = b.count;
            System.arraycopy(rec, 0, b.recs, n * W, W);
            b.count = n + 1;
            windowAccepted++;
            accepted++;
            if (n + 1 >= MAX) {
                seal(b);
                open = null;
            }
        } catch (Throwable t) {
            offerFaults++;
        }
    }

    private Block claimFree() {
        for (Block b : blocks) {
            if (b.state.compareAndSet(FREE, OPEN)) {
                return b;
            }
        }
        return null;
    }

    /** Seals an open block for the daemon; a lost CAS (the other side sealed it first) is a no-op. */
    private void seal(Block b) {
        if (b.state.compareAndSet(OPEN, SEALED)) {
            b.ordinal = handOffs.incrementAndGet();
            b.state.set(READY);
            Thread t = daemon;
            if (t != null) {
                LockSupport.unpark(t);
            }
        }
    }

    /**
     * The shutdown path: closes the sink, claims the open block, wakes the daemon and waits at most
     * {@link #QUIT_WAIT_MILLIS} for it to finish. On a timeout the quit drops row prints from here (late=1).
     * Idempotent; never throws.
     */
    void flushAtQuit() {
        try {
            if (!quitClaimed.compareAndSet(false, true)) {
                return;
            }
            closed = true;
            Block b = open;
            if (b != null && b.count > 0) {
                seal(b);
            }
            quitRequested = true;
            Thread t = daemon;
            if (t != null) {
                LockSupport.unpark(t);
            }
            if (t == null || !quitDone.await(QUIT_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                quitLate = 1L;
                emitQuitRow();
            }
        } catch (Throwable t) {
            quitLate = 1L;
            emitQuitRow();
        }
    }

    /** The daemon body: drain sealed blocks in hand-off order, the periodic drops row, the quit exit. */
    void runDaemon() {
        long nextDrops = System.nanoTime() + dropsPeriodNanos;
        for (;;) {
            try {
                Block b = takeReady();
                if (b != null) {
                    encodeBlock(b);
                    continue;
                }
                if (quitRequested) {
                    b = takeReady();
                    if (b != null) {
                        encodeBlock(b);
                        continue;
                    }
                    emitQuitRow();
                    quitDone.countDown();
                    return;
                }
                long now = System.nanoTime();
                if (now - nextDrops >= 0L) {
                    emitDropsIfMoved();
                    nextDrops = now + dropsPeriodNanos;
                }
                LockSupport.parkNanos(this, Math.max(1L, nextDrops - now));
            } catch (Throwable t) {
                daemonFaults++;
                if (quitRequested) {
                    quitDone.countDown();
                    return;
                }
            }
        }
    }

    private Block takeReady() {
        Block best = null;
        for (Block b : blocks) {
            if (b.state.get() == READY && (best == null || b.ordinal < best.ordinal)) {
                best = b;
            }
        }
        if (best != null && best.state.compareAndSet(READY, ENCODING)) {
            return best;
        }
        return null;
    }

    private void encodeBlock(Block b) {
        try {
            int n = Math.min(b.count, MAX);
            if (n < 1) {
                return;
            }
            int key = b.key;
            int[] recs = b.recs;
            for (int r = 0; r < n; r++) {
                recs[r * W + TickRecordCodec.VERSION_SLOT] = TickRecordCodec.VERSION;
            }
            String b64;
            try {
                b64 = TickRecordCodec.encode(recs, n);
            } catch (RuntimeException e) {
                encodeErrors++;
                return;
            }
            long seq = blocksEmitted;
            blocksEmitted = seq + 1L;
            rows.row(blockRow(seq, key, recs[TickRecordCodec.SIM_TICK], n, b64));
            boolean keyChanged = !havePrevKey || key != prevKey;
            havePrevKey = true;
            prevKey = key;
            InputEchoClock clk = TickRecordPort.clock;
            if (clk == null) {
                clockSkipped++;
                return;
            }
            if (keyChanged) {
                clk.clear();
            }
            for (int r = 0; r < n; r++) {
                rebuildPair(recs, r * W, key, pair);
                clk.add(pair);
            }
            clk.summarize(summary);
            rows.row(clockRow(seq, key, clk, summary));
        } finally {
            b.state.set(FREE);
        }
    }

    /**
     * One record's clock pair, rebuilt: valid = MATCH_VALID != 0; the loop age and K in µs times 1000; the wall
     * tick period in whole µs times 1000.0, 0 = NaN (no timing); the offset sample = K + the loop age.
     */
    static void rebuildPair(int[] recs, int at, int key, InputEchoClock.Pair p) {
        long loopUs = recs[at + TickRecordCodec.LOOP_AGE_US];
        long kUs = recs[at + TickRecordCodec.K_SAMPLE_US];
        int wallUs = recs[at + TickRecordCodec.WALL_TICK_US];
        p.tick = recs[at + TickRecordCodec.SIM_TICK];
        p.generation = key >>> 8;
        p.roundId = key & 0xFF;
        p.valid = recs[at + TickRecordCodec.MATCH_VALID] != 0;
        p.loopAgeNanos = loopUs * 1000L;
        p.wallTickNanos = wallUs == 0 ? Double.NaN : wallUs * 1000.0;
        p.kSampleNanos = kUs * 1000L;
        p.offsetSampleNanos = (kUs + loopUs) * 1000L;
    }

    static String blockRow(long seq, int key, int t0, int n, String b64) {
        return "tickrec block v1 seq=" + seq + " round=" + (key & 0xFF) + " gen=" + (key >>> 8) + " t0=" + t0
                + " n=" + n + " w=" + W + " b64=" + b64;
    }

    /** The clock row; a null clock (the pre-warm) prints its counters as 0. */
    static String clockRow(long seq, int key, InputEchoClock c, InputEchoClock.Summary s) {
        return "tickrec clock v1 seq=" + seq + " round=" + (key & 0xFF) + " gen=" + (key >>> 8)
                + " pairs=" + s.windowPairs + " k_us=" + (s.kNanos / 1000L) + " offset_us=" + (s.offsetNanos / 1000L)
                + " wall_tick_us=" + micros(s.wallTickNanos) + " samples=" + s.samples + " p50_ms=" + s.p50Ms
                + " p90_ms=" + s.p90Ms + " p99_ms=" + s.p99Ms + " clusters=" + s.clusters
                + " mode2_share=" + fixed3(s.mode2Share) + " mode_gap_ms=" + s.modeGapMs + " quality=" + s.quality
                + " bias=" + InputEchoClock.BIAS + " base=key"
                + " send_miss=" + (c == null ? 0L : c.sendMisses()) + " tick_miss=" + (c == null ? 0L : c.tickMisses())
                + " held=" + (c == null ? 0L : c.heldTicks()) + " moved=" + (c == null ? 0L : c.movedTicks())
                + " gap=" + (c == null ? 0L : c.gapTicks()) + " added=" + (c == null ? 0L : c.pairsAdded())
                + " clamped=" + (c == null ? 0L : c.clampedSamples())
                + " stride_refused=" + (c == null ? 0L : c.strideRefusals())
                + " timing_refused=" + (c == null ? 0L : c.timingRefusals())
                + " send_refused=" + (c == null ? 0L : c.sendRecordRefusals())
                + " tick_refused=" + (c == null ? 0L : c.tickRecordRefusals());
    }

    private String dropsRow(String at) {
        return "tickrec drops v1 at=" + at + " handoff=" + dropBusy + " rate=" + dropRate + " sink_drops="
                + TickRecordPort.sinkDrops + " faults=" + offerFaults + " clock_skipped=" + clockSkipped
                + " encode_errors=" + encodeErrors + " daemon_faults=" + daemonFaults + " late=" + quitLate
                + " blocks=" + blocksEmitted + " accepted=" + accepted
                + " sat=" + TickRecordPort.buildSaturations + " matched_miss=" + TickRecordPort.buildMatchedMisses
                + " refused=" + TickRecordPort.buildRefused + " skips=" + TickRecordPort.recordSkips
                + " record_faults=" + TickRecordPort.recordFaults
                + " sample_first_ns=" + TickRecordPort.sampleFirstNanos + " sample_warm_ns="
                + TickRecordPort.sampleWarmNanos + " record_first_ns=" + TickRecordPort.recordFirstNanos
                + " record_warm_ns=" + TickRecordPort.recordWarmNanos;
    }

    /** The periodic row: only when a drop or fault counter, or one of the port's four costs, moved. */
    private void emitDropsIfMoved() {
        long[] now = {dropBusy, dropRate, offerFaults, clockSkipped, encodeErrors, daemonFaults,
            TickRecordPort.sampleFirstNanos + TickRecordPort.sampleWarmNanos,
            TickRecordPort.recordFirstNanos, TickRecordPort.recordWarmNanos,
            TickRecordPort.buildSaturations, TickRecordPort.buildMatchedMisses, TickRecordPort.buildRefused,
            TickRecordPort.recordSkips, TickRecordPort.recordFaults};
        boolean moved = false;
        for (int i = 0; i < now.length; i++) {
            if (now[i] != lastDrops[i]) {
                moved = true;
                lastDrops[i] = now[i];
            }
        }
        if (moved) {
            rows.row(dropsRow("period"));
        }
    }

    /** The quit row, once (the daemon or a timed-out quit flush, whichever comes first); none if never offered. */
    private void emitQuitRow() {
        if (offers == 0L && dropBusy == 0L && dropRate == 0L && offerFaults == 0L) {
            return;
        }
        if (quitRowDone.compareAndSet(false, true)) {
            rows.row(dropsRow("quit"));
        }
    }

    private static String micros(double nanos) {
        if (Double.isNaN(nanos) || Double.isInfinite(nanos)) {
            return "nan";
        }
        return Long.toString(Math.round(nanos / 1000.0));
    }

    /** Three decimals, locale-free; NaN / infinite = "nan". */
    static String fixed3(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return "nan";
        }
        long m = Math.round(v * 1000.0);
        String sign = m < 0L ? "-" : "";
        m = Math.abs(m);
        long frac = m % 1000L;
        return sign + (m / 1000L) + "." + (frac < 10L ? "00" : frac < 100L ? "0" : "") + frac;
    }

    // ---- the selftest's reads (never called by the product) ----

    long acceptedRecords() {
        return accepted;
    }

    long busyDrops() {
        return dropBusy;
    }

    long rateDrops() {
        return dropRate;
    }

    long clockSkips() {
        return clockSkipped;
    }

    boolean daemonAlive() {
        Thread t = daemon;
        return t != null && t.isAlive();
    }

    /** True once no block is sealed, ready or encoding (the open block aside), within {@code timeoutMillis}. */
    boolean awaitDrained(long timeoutMillis) {
        long end = System.nanoTime() + timeoutMillis * 1_000_000L;
        for (;;) {
            boolean busy = false;
            for (Block b : blocks) {
                int s = b.state.get();
                if (s == SEALED || s == READY || s == ENCODING) {
                    busy = true;
                }
            }
            if (!busy) {
                return true;
            }
            if (System.nanoTime() - end >= 0L) {
                return false;
            }
            LockSupport.parkNanos(200_000L);
        }
    }

    /** The product's rows: {@link PilotWatchLog#info} (the char bucket and the ring gate apply). */
    static final class LogRows implements Rows {
        @Override
        public void row(String text) {
            PilotWatchLog.info(text);
        }
    }

    /** The daemon thread's body (a named class, no lambda). */
    static final class Daemon implements Runnable {
        private final TickRecordSink sink;

        Daemon(TickRecordSink sink) {
            this.sink = sink;
        }

        @Override
        public void run() {
            sink.runDaemon();
        }
    }

    /** The pre-close flush {@link PilotWatchLog#closeSidelog} runs first (a named class, no lambda). */
    static final class QuitFlush implements Runnable {
        private final TickRecordSink sink;

        QuitFlush(TickRecordSink sink) {
            this.sink = sink;
        }

        @Override
        public void run() {
            sink.flushAtQuit();
        }
    }
}
