package cc.starsector.client;

import java.lang.ref.WeakReference;

/**
 * Fighter LIFT-OFF bind meter: how a bay-born fighter copy's bind stands against the server's launch,
 * measured before any lift-off window is built.
 *
 *
 * <p>WHY: vanilla's bay-launched fighter cannot be hit for its first second (the engine's own lift-off
 * window: an animated launch whose timer is still at most 1.0 s reads collision class NONE). Our fighter
 * copies mint through the member-first spawn, never the bay's launch call, so a copy collides from its
 * first frame and a local bolt can hit a copy the server's bolt passes through. The planned remedy arms
 * the engine's own window on the copy at its bind, with the bind snapshot's tick as the launch tick. That
 * tick is only as good as the bind is prompt, so this class measures, per bay-born bind, what the client
 * cannot otherwise see: whether the roster-append row reached the client AFTER a snapshot that already
 * carried its id (the bind is then late), and whether the bind came inside an admission / re-admit
 * catch-up (a replayed row of a fighter launched before the client could see it, which must never get
 * the window). No engine write, no wire change.
 *
 * <p>Buckets, exactly one per bay-born bind ({@link #classify}): CATCH-UP when the caller's admission
 * predicate holds (the bind falls inside an open admission / re-admit take, or the bound id is in the
 * closed take's snapshot, same round: {@link AdmissionTake}); else LATE when the newest snapshot held at the row's net-thread arrival already carried
 * the id; else ON-TIME (the row was in hand before any held snapshot carried it). A bind with no arrival
 * stamp (overwritten, or the stamp read failed) is ON-TIME only when the spawn pass saw a fresh snapshot
 * without the id after the row folded ({@code awaitFrames > 0}), else LATE with its first sight unknown:
 * an unknown never reads on time. This build reads ONE held snapshot (the newest), so a late bind's first
 * sight is that snapshot's tick, at or after the true first sight: its late ticks are a LOWER bound and
 * every late bind is counted {@code _trunc}.
 *
 * <p>Knob {@code cc.predict.fighterLiftoffClass} = {@code off|meter}, default {@code off}; {@code apply}
 * is REFUSED at class load (the window itself is not built). Client-only, not a WireKnob. Game-free (ids
 * and ticks only) so {@code FighterLiftoffClassLawSmoke} drives it with no engine jars. Value domain: entity
 * and carrier wire ids are hull holders (&gt; 0); a bay index is 0..254 (255 = none, never metered); ticks
 * are server sim ticks (&gt;= 0), {@link #NO_TICK} = none, printed -1.
 *
 * <p>Cost: nothing per entity per frame. Per bay-born roster row ONE id lookup in the newest held
 * snapshot at its arrival (net thread, {@link IntakeStamps}); per bay-born bind one bounded stamp scan and
 * one id lookup in the admission snapshot (render thread, once per mint). A bind row builds its String only
 * under {@link #LOG_MAX}. Meters ride the PRCP {@code predict v6 engine-meter} line via
 * {@link #meterTokens(Object)}; that line is silent under {@code cc.predict.foeEngineState=off}, and so are
 * these totals (the bind rows still print).
 */
final class FighterLiftoffClassLaw {

    static final String KNOB = "cc.predict.fighterLiftoffClass";
    static final int MODE_OFF = 0;
    static final int MODE_METER = 1;
    /** The mode a kit runs with when the knob is absent: off (the meter is a measuring tool, armed by the knob). */
    static final String DEFAULT_MODE_NAME = "off";
    static final String MODE_NAME = parseName(System.getProperty(KNOB, DEFAULT_MODE_NAME));
    static final int MODE = modeOf(MODE_NAME);

    /** The row was in hand before any held snapshot carried its id. */
    static final int BUCKET_ONTIME = 0;
    /** A held snapshot carried the id before the row arrived (or the arrival is unknown). */
    static final int BUCKET_LATE = 1;
    /** Bound inside an admission / re-admit catch-up: never a fresh launch to the client. */
    static final int BUCKET_CATCHUP = 2;

    /** No tick (never seen / no stamp); printed -1. */
    static final long NO_TICK = Long.MIN_VALUE;
    /** Late past this many ticks = more than 0.1 s at 60 ticks a second. */
    static final long LATE_GT6_TICKS = 6L;
    /** Late past this many ticks = the whole 1 s window gone at 60 ticks a second. */
    static final long LATE_GT60_TICKS = 60L;
    /** Bind-row cap per owner (its own refused counter continues past it). */
    static final int LOG_MAX = 200;
    /** An admission take closes this many ticks past its first snapshot at the latest (0.5 s at 60 ticks a second). */
    static final long ADMISSION_SETTLE_MAX_TICKS = 30L;
    /** Admission-take row cap per roster-append owner (a host can reset rounds without limit; takes count on). */
    static final int ADMISSION_LOG_MAX = 64;
    /** A held snapshot past this many entities is not scanned for arrival stamps: its rows bind unstamped
     *  (counted), so the net thread's stamp cost stays bounded against a host that fills the merger (a lawful
     *  world holds hundreds). */
    static final int STAMP_SCAN_MAX_ENTITIES = 4096;

    private static final FighterLiftoffClassLaw LIVE = new FighterLiftoffClassLaw(MODE);
    private static final FighterLiftoffClassLaw IDLE = new FighterLiftoffClassLaw(MODE);
    private static WeakReference<Object> liveOwner;

    private final int mode;

    long bayBinds;
    long ontime;
    long late;
    long lateSumTicks;
    long lateMaxTicks;
    long lateGt6;
    long lateGt60;
    long lateTrunc;
    long catchup;
    long awaitFramesSum;
    long unstamped;
    long failed;
    long logRefused;
    private int logRows;

    private long rowEntity;
    private long rowCarrier;
    private int rowBay;
    private long rowTick;
    private long rowFirst;
    private long rowLate;
    private int rowAwait;
    private int rowBucket;
    private long rowWindowEnd;
    private long rowIntake;

    FighterLiftoffClassLaw(int mode) {
        this.mode = mode;
    }

    /**
     * The knob value: the shared {@code off|meter|apply} validator (anything else THROWS), then {@code apply}
     * refused, so a launch that asks for the unbuilt window fails at class load instead of metering silently.
     */
    static String parseName(String raw) {
        String name = PredictReconcileCombatPlugin.PredictLane.parseMode(KNOB, raw);
        if ("apply".equals(name)) {
            throw new IllegalArgumentException(KNOB + "=apply is refused: the lift-off window is not built"
                    + " (this build only meters); use off|meter");
        }
        return name;
    }

    /** {@code off|meter} (already validated by {@link #parseName}) to a MODE_* code. */
    static int modeOf(String name) {
        if ("meter".equals(name)) {
            return MODE_METER;
        }
        if ("off".equals(name)) {
            return MODE_OFF;
        }
        throw new IllegalArgumentException(KNOB + " must be off|meter, got: " + name);
    }

    /** The whole knob parse, as class load runs it. */
    static int parseKnob(String raw) {
        return modeOf(parseName(raw));
    }

    /**
     * The process's live meter for {@code owner} (the PRCP instance): a different owner (a new combat plugin)
     * resets every counter and the row cap. One WeakReference per owner change, never per call. Render thread.
     */
    static FighterLiftoffClassLaw live(Object owner) {
        WeakReference<Object> ref = liveOwner;
        if (ref == null || ref.get() != owner) {
            LIVE.reset();
            liveOwner = new WeakReference<Object>(owner);
        }
        return LIVE;
    }

    /** The meter tokens for {@code owner}; read-only (a flush never rebinds): zeros for an unbound owner. */
    static String meterTokens(Object owner) {
        WeakReference<Object> ref = liveOwner;
        return (ref != null && ref.get() == owner ? LIVE : IDLE).tokens();
    }

    /**
     * The pure bucket of one bay-born bind. {@code stamped} = the row's arrival stamp was found;
     * {@code firstTick} = the stamp's first sight (the held snapshot's tick when it already carried the id,
     * else {@link #NO_TICK}); {@code awaitFrames} = fresh frames the spawn pass found the row with no pose.
     */
    static int classify(boolean catchupBind, boolean stamped, long firstTick, int awaitFrames) {
        if (catchupBind) {
            return BUCKET_CATCHUP;
        }
        if (stamped) {
            return firstTick == NO_TICK ? BUCKET_ONTIME : BUCKET_LATE;
        }
        return awaitFrames > 0 ? BUCKET_ONTIME : BUCKET_LATE;
    }

    /**
     * One bay-born fighter copy's bind, counted into exactly one bucket. {@code bindTick} = the bind
     * snapshot's sim tick; {@code intakeTick} = the newest held snapshot's tick at the row's arrival
     * ({@link #NO_TICK} when none was held or no stamp); {@code windowTicks} = the server's ticks a second
     * (the 1 s window). Returns true when the caller must emit {@link #bindRow()}.
     */
    boolean onBayBind(long entityId, long carrierWireId, int bayIndex, long bindTick, boolean stamped,
            long intakeTick, long firstTick, int awaitFrames, boolean catchupBind, int windowTicks) {
        if (mode == MODE_OFF) {
            return false;
        }
        int bucket = classify(catchupBind, stamped, firstTick, awaitFrames);
        long first;
        if (stamped) {
            first = firstTick == NO_TICK ? bindTick : Math.min(firstTick, bindTick);
        } else {
            first = awaitFrames > 0 ? bindTick : NO_TICK;
        }
        long lateTicks = first == NO_TICK ? 0L : bindTick - first;
        bayBinds++;
        awaitFramesSum += Math.max(0, awaitFrames);
        if (!stamped) {
            unstamped++;
        }
        if (bucket == BUCKET_CATCHUP) {
            catchup++;
        } else if (bucket == BUCKET_LATE) {
            late++;
            lateTrunc++; // one held snapshot read: the true first sight is at or before its tick, so the ticks are a floor
            lateSumTicks += lateTicks;
            if (lateTicks > lateMaxTicks) {
                lateMaxTicks = lateTicks;
            }
            if (lateTicks > LATE_GT6_TICKS) {
                lateGt6++;
            }
            if (lateTicks > LATE_GT60_TICKS) {
                lateGt60++;
            }
        } else {
            ontime++;
        }
        if (logRows >= LOG_MAX) {
            logRefused++;
            return false;
        }
        logRows++;
        rowEntity = entityId;
        rowCarrier = carrierWireId;
        rowBay = bayIndex;
        rowTick = bindTick;
        rowFirst = first;
        rowLate = lateTicks;
        rowAwait = awaitFrames;
        rowBucket = bucket;
        rowWindowEnd = bindTick + windowTicks;
        rowIntake = stamped ? intakeTick : NO_TICK;
        return true;
    }

    /** Counts one meter failure (the bind goes on); true only for the first, so the caller logs once. A throw
     *  after the bind was counted leaves that bind in {@code liftoff_bay_binds} too: the two can overlap. */
    boolean noteFailure() {
        return ++failed == 1L;
    }

    /** The last bind as one bounded key=value row (ids, ticks, counts: no player text). */
    String bindRow() {
        return "predict liftoff-meter bind: entity " + rowEntity + " carrier=" + rowCarrier + " bay=" + rowBay
                + " tick=" + rowTick + " first=" + printTick(rowFirst) + " late=" + rowLate
                + " await=" + rowAwait + " catchup=" + (rowBucket == BUCKET_CATCHUP ? 1 : 0)
                + " window_end=" + rowWindowEnd + " bucket=" + bucketName(rowBucket)
                + " intake=" + printTick(rowIntake);
    }

    String tokens() {
        return " fighter_liftoff_mode=" + (mode == MODE_METER ? "meter" : "off")
                + " liftoff_bay_binds=" + bayBinds
                + " liftoff_bind_ontime=" + ontime
                + " liftoff_bind_late=" + late
                + " liftoff_bind_late_sum_ticks=" + lateSumTicks
                + " liftoff_bind_late_max_ticks=" + lateMaxTicks
                + " liftoff_bind_late_gt6=" + lateGt6
                + " liftoff_bind_late_gt60=" + lateGt60
                + " liftoff_bind_late_trunc=" + lateTrunc
                + " liftoff_bind_catchup=" + catchup
                + " liftoff_bind_await_frames_sum=" + awaitFramesSum
                + " liftoff_bind_unstamped=" + unstamped
                + " liftoff_meter_failed=" + failed
                + " liftoff_log_refused=" + logRefused;
    }

    static String bucketName(int bucket) {
        return bucket == BUCKET_CATCHUP ? "catchup" : bucket == BUCKET_LATE ? "late" : "ontime";
    }

    private static long printTick(long tick) {
        return tick == NO_TICK ? -1L : tick;
    }

    private void reset() {
        bayBinds = 0;
        ontime = 0;
        late = 0;
        lateSumTicks = 0;
        lateMaxTicks = 0;
        lateGt6 = 0;
        lateGt60 = 0;
        lateTrunc = 0;
        catchup = 0;
        awaitFramesSum = 0;
        unstamped = 0;
        failed = 0;
        logRefused = 0;
        logRows = 0;
    }

    /**
     * The catch-up predicate's admission take: which held snapshot stands for "the world at this owner's
     * admission" (the meter's lens, finding 1).
     *
     * <p>WHY a take and not "the newest snapshot held at the edge": that one was published BEFORE the edge (a
     * re-admit's pre-blackout snapshot; a round reset's last snapshot of the old round, whose wire ids the new
     * round uses again), and the first one published after it can be partial (the merger refills entity by
     * entity after its clear). Either, kept as the admission snapshot, files a replayed fighter as a fresh
     * launch. So the take skips the snapshot held at the edge, then follows the newest one until the world
     * stops growing: the first look at a later tick whose entity count did not grow, or
     * {@link #ADMISSION_SETTLE_MAX_TICKS} past the first look, whichever comes first. While an admission or
     * re-admit take is open every bind is a replay ({@link #replaySpan}); a round reset's open take is not (a
     * round the client is present for opens with its fighters in their bays).
     *
     * <p>Limits: a fighter launched inside an admission / re-admit take's open span reads catch-up (the span
     * is at most the settle cap past the first snapshot); a replayed fighter whose pose first arrives after
     * the take closed reads on time or late. Every take prints one capped row with its ticks, so a log shows
     * each span. Render thread only. Game-free: the snapshot is an opaque reference compared by identity.
     */
    static final class AdmissionTake {

        static final int EDGE_ADMIT = 0;
        static final int EDGE_READMIT = 1;
        static final int EDGE_ROUND = 2;

        private final boolean on;
        private boolean armed;
        private int edge = EDGE_ADMIT;
        private Object frame;
        private Object seen;
        private long firstTick = NO_TICK;
        private long takeTick = NO_TICK;
        private int entities;
        private int looks;
        private long takes;
        private int logRows;

        /** {@code on} = the meter is not off; an off take never arms and never holds a snapshot. */
        AdmissionTake(boolean on) {
            this.on = on;
            this.armed = on;
        }

        /** Opens a new take at {@code edge}; {@code heldAtEdge} (may be null) was published before it and is skipped. */
        void arm(int edge, Object heldAtEdge) {
            this.edge = edge;
            armed = on;
            frame = null;
            seen = on ? heldAtEdge : null;
            firstTick = NO_TICK;
            takeTick = NO_TICK;
            entities = 0;
            looks = 0;
        }

        boolean armed() {
            return armed;
        }

        /** An admission or re-admit take is still open: every bind inside it is a replay. */
        boolean replaySpan() {
            return armed && edge != EDGE_ROUND;
        }

        /** The snapshot the predicate reads: the newest looked at while open, the take once closed; null = none yet. */
        Object frame() {
            return frame;
        }

        long takes() {
            return takes;
        }

        /**
         * One look at the newest held snapshot ({@code held}, its tick and entity count). A snapshot already
         * looked at, or the one held at the edge, is no look. Returns true when this look closed the take and
         * the caller must emit {@link #row()} (false past {@link #ADMISSION_LOG_MAX} rows).
         */
        boolean look(Object held, long tick, int entityCount) {
            if (!armed || held == null || held == seen) {
                return false;
            }
            boolean first = firstTick == NO_TICK;
            if (first) {
                firstTick = tick;
            }
            boolean settled = !first && tick != firstTick && (entityCount <= entities || tick < firstTick
                    || tick - firstTick >= ADMISSION_SETTLE_MAX_TICKS);
            frame = held;
            seen = held;
            entities = entityCount;
            takeTick = tick;
            looks++;
            if (!settled) {
                return false;
            }
            armed = false;
            seen = null;
            takes++;
            if (logRows >= ADMISSION_LOG_MAX) {
                return false;
            }
            logRows++;
            return true;
        }

        /** The closed take as one bounded key=value row (an edge name, ticks, counts: no player text). */
        String row() {
            return "predict liftoff-meter admission: edge=" + (edge == EDGE_ROUND ? "round" : edge == EDGE_READMIT
                    ? "readmit" : "admit") + " first=" + printTick(firstTick) + " take=" + printTick(takeTick)
                    + " looks=" + looks + " entities=" + entities + " takes=" + takes;
        }
    }

    /**
     * The row-arrival stamps: per bay-born roster-append row, the newest held snapshot's tick at its
     * net-thread arrival and whether that snapshot already carried the row's id. A fixed ring (no
     * allocation) written on the net thread and read once at the bind on the render thread; the newest
     * stamp of an id wins and a read consumes every stamp of that id. A stamp overwritten before its bind
     * leaves the bind unstamped (counted at the bind). One instance per roster-append owner.
     */
    static final class IntakeStamps {

        /** Far above the bay-born rows a live match lands between one row's arrival and its bind. */
        static final int CAPACITY = 256;

        private final long[] ids = new long[CAPACITY];
        private final long[] held = new long[CAPACITY];
        private final boolean[] seen = new boolean[CAPACITY];
        private final boolean[] used = new boolean[CAPACITY];
        private int next;
        private boolean failureLogged;

        /** Net thread: one row's arrival ({@code heldTick} = {@link #NO_TICK} when no snapshot was held). */
        synchronized void note(long entityId, long heldTick, boolean seenInHeld) {
            ids[next] = entityId;
            held[next] = heldTick;
            seen[next] = seenInHeld && heldTick != NO_TICK;
            used[next] = true;
            next = (next + 1) % CAPACITY;
        }

        /**
         * Render thread, once per bind: the newest stamp of {@code entityId} into {@code out[0]} = the held
         * tick at arrival and {@code out[1]} = the first sight (that tick when the held snapshot carried the
         * id, else {@link #NO_TICK}); every stamp of the id is consumed. False when none is left.
         */
        synchronized boolean take(long entityId, long[] out) {
            boolean found = false;
            for (int k = 1; k <= CAPACITY; k++) {
                int i = (next - k + CAPACITY) % CAPACITY;
                if (!used[i] || ids[i] != entityId) {
                    continue;
                }
                if (!found) {
                    out[0] = held[i];
                    out[1] = seen[i] ? held[i] : NO_TICK;
                    found = true;
                }
                used[i] = false;
            }
            return found;
        }

        /** True for the first stamp-read failure only (the caller logs once; its rows read unstamped). */
        synchronized boolean firstFailure() {
            if (failureLogged) {
                return false;
            }
            failureLogged = true;
            return true;
        }
    }
}
