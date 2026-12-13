package cc.starsector.server.runtime;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;

/**
 * The adopt-serve ray hand-off: the serve loop's driver closure
 * ({@code EngineCombatBinding.mountFireDriverForShip}) posts the DECLARED ray here in the same
 * tick it force-fires the named mount; the engine's synchronous onFire dispatch
 * then hands {@code CcOnFireEmitter} the newborn projectile, which
 * consumes the matching entry (ship IDENTITY + mount ordinal — the {@link FireBirthSink} keying
 * idiom: the emitter's {@code weapon.getShip()} IS the serve loop's engine ship instance) and
 * re-poses the newborn onto exactly this ray BEFORE {@link FireBirthSink#record}, so GPEE
 * muzzle-truth carries the ADOPTED ray to victims for free.
 *
 * <p>Static + synchronized like {@link FireBirthSink}: posts and consumes both run on the serve
 * thread (the engine dispatch is single-threaded), the lock is for the round-line reader.
 * Bounded allocation (security standing rule): at most {@link #MAX_PENDING} entries — a post
 * beyond the cap drains the OLDEST as a capture miss (never unbounded growth, never a throw),
 * WHOEVER posted it: the deque is one for every seat.
 *
 * <p>An entry the dispatch never consumed is a CAPTURE MISS — an engine-refused force-fire
 * (resource race; the head retries on its ε-clock) or an identity/mount mismatch. Stale entries
 * (posted before the current tick) are drained at each post; {@link #roundCaptureMisses} drains
 * everything at round end and returns-and-resets the counter for the round line
 * ({@code adopt_capture_miss=}).
 *
 * <p>The HOP METERS of the re-pose live here too (the emitter's compile unit is not visible from
 * this tree): the hop gate records one birth with {@link #recordHop}, the emitter's speed rule
 * with {@link #recordSpeedClamped}; {@link #hopRoundTokens} is a PURE read for the round line and
 * {@link #resetHopRound} the separate per-round reset the serve calls after each printed line.
 *
 * <p>Two more things live here because this is the one class both sides of the re-pose already
 * load (the serve's fences, and the emitter inside the engine's fire dispatch, which must load
 * no apply-state class there): the bound on a declared bearing ({@link #declaredBearingInBound})
 * and the serve stamp ({@link #stampServeTick}) the hop gate keys its body list and its per-tick
 * meter on.
 *
 * <p>The hop's track bound keeps its state here as well, and that state is the one exception to
 * the lock: the seat rings ({@link #recordSeatPose}, {@link #hopTrackResidual},
 * {@link #resetHopTrack}) are plain statics with their own unsynchronized methods, written and
 * read on the serve thread only, so the per-tick fill and the per-birth read take no monitor.
 * Its four settings are volatile, read lock-free.
 */
public final class AdoptServeRegistry {

    /**
     * The pending bound, ONE deque for every seat. A seat posts at most one ray a ready mount a
     * tick and an entry lives one tick, so the lawful load is the sum of the seats' projectile
     * mounts that fire in the same tick. Sized so that sum does not reach it: at the old 64, three
     * large hulls' volleys served in one tick passed it, and a later-applied seat's posts then
     * drained an earlier seat's rays (its shots born unadopted, and {@link #pendingFor} reading
     * each drained entry as a birth on that seat's charge ledger).
     * 1024 = about 34 hulls of 30 projectile mounts each, every
     * mount firing in ONE tick; past it the eldest still goes, whoever owns it. The walks in
     * {@link #consume} and {@link #pendingFor} are linear in what pends, which stays the tick's
     * own posts.
     */
    public static final int MAX_PENDING = 1024;

    private static final class Entry {
        final Object ship;
        final int mountIndex;
        final float muzzleX;
        final float muzzleY;
        final float bearingDeg;
        final float speed;
        final long postTick;
        /** The track values of the 12-argument {@link #post}, carried to the hop gate by {@link #consume}. */
        final long seatWireId;
        final long clientTick;
        final long arrivalTick;
        final int echoMaxTicks;
        final long oldestTick;

        Entry(Object ship, int mountIndex, float muzzleX, float muzzleY,
                float bearingDeg, float speed, long postTick, long seatWireId, long clientTick,
                long arrivalTick, int echoMaxTicks, long oldestTick) {
            this.ship = ship;
            this.mountIndex = mountIndex;
            this.muzzleX = muzzleX;
            this.muzzleY = muzzleY;
            this.bearingDeg = bearingDeg;
            this.speed = speed;
            this.postTick = postTick;
            this.seatWireId = seatWireId;
            this.clientTick = clientTick;
            this.arrivalTick = arrivalTick;
            this.echoMaxTicks = echoMaxTicks;
            this.oldestTick = oldestTick;
        }
    }

    private static final ArrayDeque<Entry> pending = new ArrayDeque<>();
    private static long captureMisses;
    private static long serveTick;

    /** {@code adopt_hop_hist}: the upper bound (su, exclusive) of every bucket but the open last one. */
    private static final float[] HOP_HIST_BOUNDS_SU = {10f, 25f, 50f, 100f, 200f, 300f};
    private static final long[] hopHist = new long[HOP_HIST_BOUNDS_SU.length + 1];
    private static long hopSwept;
    private static long hopShield;
    private static long hopHull;
    private static long hopInside;
    private static long hopUnswept;
    private static int hopBodiesMax;
    private static long hopNsMax;
    private static long hopNsSum;
    private static long hopNsSamples;
    private static long hopTickNsMax;
    private static long hopTickNanos;
    private static long hopTickKey;
    private static boolean hopTickOpen;
    private static long speedClamped;
    private static float hopMaxSu;
    private static long hopFar;
    private static float hopOverMaxSu;
    private static long hopFacingKept;
    /** The passing hops' figures: the largest residual, the largest matched age, the smallest spare (-1 = none yet). */
    private static float hopRMaxSu;
    private static int hopAgeMax;
    private static int hopSpareMin = -1;
    /** The JVM's first sweep sample, kept apart from every ns meter; -1 until taken. Never reset. */
    private static long hopColdNanos = -1L;

    private AdoptServeRegistry() {
    }

    /**
     * The widest declared bearing either side of the
     * re-pose accepts, degrees, either sign.
     *
     * <p>WHY a bound at all: the declared bearing is client input that reaches an engine facing
     * write. The fence turns it into a direction in double radians; the engine does so in float
     * radians and never normalises a facing, so a huge finite bearing would pass the fence on
     * one line and be flown on another (at 1e9 degrees the two lines lie about 30 degrees apart).
     * Inside this bound the two agree to under 1e-4 degrees.
     *
     * <p>WHY two turns and not one: the honest bearing is the client newborn's own facing, which
     * the engine composes as the mount's angle (normalised to one turn) plus the spread draw plus
     * the barrel's angle offset, so it may sit a little outside [0, 360); a bound that tight
     * would refuse real shots. A bearing outside the bound is REFUSED, never wrapped into range:
     * a wrap would write a number the client did not declare.
     *
     */
    public static final float DECLARED_BEARING_MAX_DEG = 720f;

    /**
     * Is a declared bearing (degrees, either sign) inside {@link #DECLARED_BEARING_MAX_DEG}:
     * false for NaN and for both infinities. A pure test of its argument: it reads no state, so
     * it takes no lock. The arc read both fences share and the hop gate each ask it before any
     * trigonometry on the bearing.
     */
    public static boolean declaredBearingInBound(float deg) {
        return Math.abs(deg) <= DECLARED_BEARING_MAX_DEG;
    }

    /**
     * Post one adopted ray for the force-fired mount's newborn (drains stale entries first), with
     * no track values: the hop gate then has no seat ring to read and measures the declaration
     * against the firing ship's live centre only, inside the age cap.
     */
    public static synchronized void post(Object ship, int mountIndex, float muzzleX,
            float muzzleY, float bearingDeg, float speed, long simTick) {
        post(ship, mountIndex, muzzleX, muzzleY, bearingDeg, speed, simTick, 0L, -1L, -1L, 0, Long.MIN_VALUE);
    }

    /**
     * Post one adopted ray with the values the hop's track
     * bound reads at the birth (drains stale entries first). None of the five is tested here: the
     * seat id only selects a ring, which is then checked against the firing ship's identity, and
     * the gate re-applies the age cap against the birth's own tick.
     *
     * @param seatWireId the firing seat's wire id, above 0; 0 or negative = no seat ring
     * @param clientTick the declaration's own tick (client input, printed on a far row only,
     *     never read by the gate); negative = none
     * @param arrivalTick the serve tick the declaration arrived on; negative = not known, read
     *     as the birth's tick
     * @param echoMaxTicks the seat's largest recent echo age, ticks (a far row prints it)
     * @param oldestTick the oldest serve tick whose track row may be matched
     *     ({@link ShotSweepLaw#oldestHonouredTick}); {@code Long.MIN_VALUE} = the age cap alone
     */
    public static synchronized void post(Object ship, int mountIndex, float muzzleX, float muzzleY,
            float bearingDeg, float speed, long simTick, long seatWireId, long clientTick, long arrivalTick,
            int echoMaxTicks, long oldestTick) {
        drainStaleLocked(simTick);
        if (pending.size() >= MAX_PENDING) {
            pending.pollFirst();
            captureMisses++;
        }
        pending.addLast(new Entry(ship, mountIndex, muzzleX, muzzleY, bearingDeg, speed, simTick, seatWireId,
                clientTick, arrivalTick, echoMaxTicks, oldestTick));
    }

    /**
     * Consume the posted ray for this ship (IDENTITY match) + mount, or null when none pends —
     * an organic birth on an un-adopted mount consumes nothing. Returns
     * {@code {muzzleX, muzzleY, bearingDeg, speed}}. The match has NO tick test: an entry that
     * still pends matches whatever tick it was posted on, so nothing downstream may take the post
     * tick for the tick of the birth (the hop gate reads {@link #serveTick} instead). A match also
     * leaves the entry's track values where {@link #hopTrackResidual} takes them, later in the
     * same fire dispatch.
     */
    public static synchronized float[] consume(Object ship, int mountIndex) {
        if (ship == null || mountIndex < 0 || pending.isEmpty()) {
            return null;
        }
        java.util.Iterator<Entry> it = pending.iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.ship == ship && e.mountIndex == mountIndex) {
                it.remove();
                takenShip = e.ship;
                takenSeatWireId = e.seatWireId;
                takenClientTick = e.clientTick;
                takenArrivalTick = e.arrivalTick;
                takenEchoMaxTicks = e.echoMaxTicks;
                takenOldestTick = e.oldestTick;
                return new float[] {e.muzzleX, e.muzzleY, e.bearingDeg, e.speed};
            }
        }
        return null;
    }

    /**
     * Rows a seat's ring holds, one a serve tick. A power of
     * two, since the write index is masked; the age cap setting is held two rows below it.
     */
    public static final int HOP_TRACK_RING_DEPTH = 32;
    private static final int HOP_TRACK_RING_MASK = HOP_TRACK_RING_DEPTH - 1;
    /** Rings at most: one per seat of the largest match the server accepts. A seat past it gets none. */
    private static final int HOP_TRACK_SEATS_MAX = cc.starsector.server.match.MatchDescriptors.MAX_SEATS;

    /** {@link #hopTrackResidual}'s out field: the matched track point's age, ticks (0 = the live centre). */
    public static final int HOP_TRACK_MATCH_AGE = 0;
    /** Out field: the window's age, ticks (the birth's tick minus the tick the window starts at, at least 0). */
    public static final int HOP_TRACK_WINDOW_AGE = 1;
    /** Out field: the birth's tick minus the declaration's own tick, either sign; {@link #HOP_TRACK_NO_AGE} with none. */
    public static final int HOP_TRACK_DECLARED_AGE = 2;
    /** Out field: the seat's echo maximum as posted, ticks. */
    public static final int HOP_TRACK_ECHO_MAX = 3;
    /** The length {@link #hopTrackResidual}'s out array needs. */
    public static final int HOP_TRACK_OUT_FIELDS = 4;
    /** The declared age of an entry posted with no declared tick. */
    public static final int HOP_TRACK_NO_AGE = Integer.MIN_VALUE;

    /**
     * The track values of the entry {@link #consume} last matched. The emitter hands the hop gate
     * consume's four floats and nothing else, so the rest crosses here: written by consume, taken
     * (read and dropped) by {@link #hopTrackResidual} on the same serve thread, in the same fire
     * dispatch. Keyed by the ship's IDENTITY, so a read for any other ship finds no values.
     */
    private static Object takenShip;
    private static long takenSeatWireId;
    private static long takenClientTick;
    private static long takenArrivalTick;
    private static int takenEchoMaxTicks;
    private static long takenOldestTick;

    /** The seat rings: a slot per seat seen this round, {@link #trackSlots} in use, each ring allocated once. */
    private static final long[] trackSeat = new long[HOP_TRACK_SEATS_MAX];
    private static final Object[] trackShip = new Object[HOP_TRACK_SEATS_MAX];
    private static final int[][] trackTick = new int[HOP_TRACK_SEATS_MAX][];
    private static final float[][] trackX = new float[HOP_TRACK_SEATS_MAX][];
    private static final float[][] trackY = new float[HOP_TRACK_SEATS_MAX][];
    /** Per slot: the index the next row is written at, and the rows held (at most the depth). */
    private static final int[] trackHead = new int[HOP_TRACK_SEATS_MAX];
    private static final int[] trackCount = new int[HOP_TRACK_SEATS_MAX];
    private static int trackSlots;
    /** Where the slot search starts: the slot after the last hit, so a fill in a steady seat order hits at once. */
    private static int trackHint;
    /** Totals since the JVM started (never reset); one writer, the serve thread. */
    private static volatile long trackRefusedSeats;
    private static volatile long trackRefusedPoses;
    private static volatile long trackDroppedSeats;

    private static final Object HOP_TRACK_SETTINGS_LOCK = new Object();
    private static boolean trackSettingsLoaded;
    private static volatile float trackSlackSu = ShotSweepLaw.TRACK_SLACK_DEFAULT_SU;
    private static volatile int trackAgeCapTicks = ShotSweepLaw.TRACK_AGE_CAP_DEFAULT_TICKS;
    private static volatile int trackJitterTicks = ShotSweepLaw.TRACK_JITTER_DEFAULT_TICKS;
    private static volatile boolean trackGateOn;

    /**
     * One seat hull's centre after a serve tick, written by the serve's capture; the hop gate
     * reads it back inside a later tick's fire dispatch. Serve thread only and NOT synchronized:
     * the fill, the read and the clears all run on that one thread, so no lock rides the frame.
     * Never throws; allocates once per ring (three arrays), then nothing.
     *
     * <p>Refused and counted, with no row written: a seat id that is not above 0, or a null ship
     * ({@link #hopTrackRefusedSeats}); a centre that is not finite or lies past the sweep law's
     * coordinate bound, a tick outside the int range, or a throw ({@link #hopTrackRefusedPoses});
     * a new seat once every ring is taken ({@link #hopTrackDroppedSeats}: never allocated). A ring
     * is emptied first when the ship's identity is not the ring's (which then adopts it), and when
     * its newest row's tick is not below {@code tick} (a restarted tick count): a ring's ticks
     * always ascend.
     *
     * @param seatWireId the seat's wire id, above 0 (0 = an observer, negative = no seat)
     * @param ship the seat's engine ship, compared by IDENTITY only
     * @param tick the serve tick the centre belongs to (signed, in the domain the hop gate's
     *     tick is stamped in); tick 0 is a plain row
     * @param x the centre, engine su
     */
    public static void recordSeatPose(long seatWireId, Object ship, long tick, float x, float y) {
        try {
            if (seatWireId <= 0L || ship == null) {
                trackRefusedSeats = trackRefusedSeats + 1L;
                return;
            }
            if (!(Math.abs(x) <= ShotSweepLaw.MAX_ABS_SU) || !(Math.abs(y) <= ShotSweepLaw.MAX_ABS_SU)
                    || tick != (int) tick) {
                trackRefusedPoses = trackRefusedPoses + 1L;
                return;
            }
            int slot = trackSlotOf(seatWireId);
            if (slot < 0) {
                if (trackSlots >= HOP_TRACK_SEATS_MAX) {
                    trackDroppedSeats = trackDroppedSeats + 1L;
                    return;
                }
                slot = trackSlots;
                if (trackY[slot] == null) {
                    trackTick[slot] = new int[HOP_TRACK_RING_DEPTH];
                    trackX[slot] = new float[HOP_TRACK_RING_DEPTH];
                    trackY[slot] = new float[HOP_TRACK_RING_DEPTH];
                }
                trackSeat[slot] = seatWireId;
                trackShip[slot] = ship;
                trackHead[slot] = 0;
                trackCount[slot] = 0;
                trackSlots = slot + 1;
            } else if (trackShip[slot] != ship) {
                trackShip[slot] = ship;
                trackHead[slot] = 0;
                trackCount[slot] = 0;
            }
            int head = trackHead[slot];
            int count = trackCount[slot];
            int[] ticks = trackTick[slot];
            if (count > 0 && ticks[(head - 1) & HOP_TRACK_RING_MASK] >= tick) {
                head = 0;
                count = 0;
            }
            ticks[head] = (int) tick;
            trackX[slot][head] = x;
            trackY[slot][head] = y;
            trackHead[slot] = (head + 1) & HOP_TRACK_RING_MASK;
            trackCount[slot] = count < HOP_TRACK_RING_DEPTH ? count + 1 : HOP_TRACK_RING_DEPTH;
        } catch (Throwable failure) {
            trackRefusedPoses = trackRefusedPoses + 1L;
        }
    }

    /** The slot holding this seat's ring, or -1: a walk of the slots in use, at most the ring count. */
    private static int trackSlotOf(long seatWireId) {
        int used = trackSlots;
        int from = trackHint < used ? trackHint : 0;
        for (int i = 0; i < used; i++) {
            int slot = from + i < used ? from + i : from + i - used;
            if (trackSeat[slot] == seatWireId) {
                trackHint = slot + 1;
                return slot;
            }
        }
        return -1;
    }

    /**
     * The track residual of one adopted birth, su: the distance from the ship centre its
     * declaration implies to the firing ship's recorded track ({@link ShotSweepLaw#trackResidual}),
     * over the window the consumed entry posted, cut to the age cap against THIS tick (consume
     * has no tick test, so a late birth is capped by its own tick). Takes the values
     * {@link #consume} left for this ship; with none (another ship's, or no consume), with no
     * ring for the posted seat, or with a ring that holds another ship's identity, only the live
     * centre is honoured. Serve thread only, no lock, no allocation; it does not throw.
     *
     * @param ship the firing ship, compared by IDENTITY (the entry's and the ring's)
     * @param x the implied centre ({@link ShotSweepLaw#impliedCentre}), su
     * @param liveX the firing ship's live centre, su
     * @param tick the serve tick of the birth ({@link #serveTick})
     * @param out null, or at least {@link #HOP_TRACK_OUT_FIELDS} long: receives the
     *     {@code HOP_TRACK_*} out fields
     * @return r, at least 0, or {@link ShotSweepLaw#TRACK_UNSWEPT} for a refused centre
     */
    public static float hopTrackResidual(Object ship, float x, float y, float liveX, float liveY, long tick,
            int[] out) {
        long seatWireId = 0L;
        long clientTick = -1L;
        long arrivalTick = -1L;
        int echoMaxTicks = 0;
        long oldestTick = Long.MIN_VALUE;
        if (ship != null && takenShip == ship) {
            seatWireId = takenSeatWireId;
            clientTick = takenClientTick;
            arrivalTick = takenArrivalTick;
            echoMaxTicks = takenEchoMaxTicks;
            oldestTick = takenOldestTick;
        }
        takenShip = null;
        long capTick = tick - trackAgeCapTicks;
        long windowStart = Math.max(oldestTick, capTick > tick ? Long.MIN_VALUE : capTick);
        int slot = seatWireId > 0L ? trackSlotOf(seatWireId) : -1;
        boolean ringed = slot >= 0 && trackShip[slot] == ship;
        float residual = ShotSweepLaw.trackResidual(x, y, liveX, liveY, tick, ringed ? trackTick[slot] : null,
                ringed ? trackX[slot] : null, ringed ? trackY[slot] : null,
                ringed ? (trackHead[slot] - 1) & HOP_TRACK_RING_MASK : 0, ringed ? trackCount[slot] : 0,
                windowStart, arrivalTick, trackJitterTicks, out);
        if (out != null && out.length >= HOP_TRACK_OUT_FIELDS) {
            long declared = tick - clientTick;
            out[HOP_TRACK_DECLARED_AGE] = clientTick < 0L ? HOP_TRACK_NO_AGE
                    : declared > tick ? -Integer.MAX_VALUE
                    : (int) Math.max(-Integer.MAX_VALUE, Math.min(Integer.MAX_VALUE, declared));
            out[HOP_TRACK_ECHO_MAX] = echoMaxTicks;
        }
        return residual;
    }

    /**
     * Empties every seat ring and forgets every seat, every ship identity and the values
     * {@link #consume} last left; the arrays stay for the next round's seats. Called where a round
     * closes. NOT part of {@link #resetHopRound}: that one also runs at the mid-round receipt,
     * where a clear would empty every seat's track. Serve thread only, like the fill.
     */
    public static void resetHopTrack() {
        for (int slot = 0; slot < trackSlots; slot++) {
            trackSeat[slot] = 0L;
            trackShip[slot] = null;
            trackHead[slot] = 0;
            trackCount[slot] = 0;
        }
        trackSlots = 0;
        trackHint = 0;
        takenShip = null;
    }

    /** Seat poses refused for their seat id or a null ship, since the JVM started. */
    public static long hopTrackRefusedSeats() {
        return trackRefusedSeats;
    }

    /** Seat poses refused for their centre or tick, or lost to a throw, since the JVM started. */
    public static long hopTrackRefusedPoses() {
        return trackRefusedPoses;
    }

    /** Seat poses dropped because every ring was taken, since the JVM started. */
    public static long hopTrackDroppedSeats() {
        return trackDroppedSeats;
    }

    /**
     * Resolves the track bound's four settings and prints them, once per JVM; a later call does
     * nothing. Until it runs the getters answer the defaults. The values are volatile, so the
     * serve thread sees them whenever the load ran.
     *
     * <p>{@code cc.server.adoptHopSlack} = the slack, su (default 30); {@code cc.server.adoptHopAgeCap}
     * = the window's hard age cap, ticks (default 30); {@code cc.server.adoptHopJitter} = the
     * arrival jitter allowance, ticks (default 2); {@code cc.server.adoptHopGate} = {@code shadow}
     * (default: a far hop is only counted) or {@code gate} (a far hop's location write is
     * withheld). A bad value never refuses the boot: see {@link #applyHopTrackSettings}.
     */
    public static void loadHopTrackSettings() {
        synchronized (HOP_TRACK_SETTINGS_LOCK) {
            if (trackSettingsLoaded) {
                return;
            }
            String notes = applyHopTrackSettings(
                    ServerConfig.resolve("cc.server.adoptHopSlack", "CC_SERVER_ADOPT_HOP_SLACK",
                            "server.adoptHopSlack", "30"),
                    ServerConfig.resolve("cc.server.adoptHopAgeCap", "CC_SERVER_ADOPT_HOP_AGE_CAP",
                            "server.adoptHopAgeCap", "30"),
                    ServerConfig.resolve("cc.server.adoptHopJitter", "CC_SERVER_ADOPT_HOP_JITTER",
                            "server.adoptHopJitter", "2"),
                    ServerConfig.resolve("cc.server.adoptHopGate", "CC_SERVER_ADOPT_HOP_GATE",
                            "server.adoptHopGate", "shadow"));
            trackSettingsLoaded = true;
            System.out.println("adopt_hop_track slack_su=" + trackSlackSu + " age_cap_ticks=" + trackAgeCapTicks
                    + " jitter_ticks=" + trackJitterTicks + " mode=" + (trackGateOn ? "gate" : "shadow"));
            if (!notes.isEmpty()) {
                System.out.println(notes);
            }
        }
    }

    /**
     * Parses, bounds and publishes the four settings: {@link #loadHopTrackSettings} feeds it the
     * resolved texts once; a test may feed it any, any number of times. A null text is the
     * default. The slack is held to [0, 300] su, the age cap to [0, the ring depth - 2] ticks,
     * the jitter to [0, the age cap in force]; an out-of-range value takes the bound, a text that
     * does not parse (or a slack that is not finite) takes the default, and a mode word that is
     * neither {@code shadow} nor {@code gate} (any case) reads as shadow.
     *
     * @return the note lines, newline-joined, empty with none: one per key whose value in force
     *     is not the value its text asked for, naming the key and the value used and never the
     *     text itself (operator input stays out of the log)
     */
    public static String applyHopTrackSettings(String slackSu, String ageCapTicks, String jitterTicks,
            String mode) {
        StringBuilder notes = new StringBuilder();
        float askedSlack = ShotSweepLaw.TRACK_SLACK_DEFAULT_SU;
        if (slackSu != null) {
            try {
                askedSlack = Float.parseFloat(slackSu.trim());
            } catch (NumberFormatException unparseable) {
                askedSlack = Float.NaN; // logged once: NaN takes the default and the key's note below says so
            }
        }
        float slack = ShotSweepLaw.clampTrackSlack(askedSlack);
        if (!(askedSlack == slack)) {
            noteHopTrackSetting(notes, "cc.server.adoptHopSlack", Float.toString(slack));
        }
        long askedCap = parseTicks(ageCapTicks, ShotSweepLaw.TRACK_AGE_CAP_DEFAULT_TICKS);
        int ageCap = ShotSweepLaw.clampTrackAgeCap(
                askedCap == TICKS_UNPARSED ? ShotSweepLaw.TRACK_AGE_CAP_DEFAULT_TICKS : (int) askedCap,
                HOP_TRACK_RING_DEPTH);
        if (askedCap != ageCap) {
            noteHopTrackSetting(notes, "cc.server.adoptHopAgeCap", Integer.toString(ageCap));
        }
        long askedJitter = parseTicks(jitterTicks, ShotSweepLaw.TRACK_JITTER_DEFAULT_TICKS);
        int jitter = ShotSweepLaw.clampTrackJitter(
                askedJitter == TICKS_UNPARSED ? ShotSweepLaw.TRACK_JITTER_DEFAULT_TICKS : (int) askedJitter, ageCap);
        if (askedJitter != jitter) {
            noteHopTrackSetting(notes, "cc.server.adoptHopJitter", Integer.toString(jitter));
        }
        String word = mode == null ? "shadow" : mode.trim();
        boolean gate = word.equalsIgnoreCase("gate");
        if (!gate && !word.equalsIgnoreCase("shadow")) {
            noteHopTrackSetting(notes, "cc.server.adoptHopGate", "shadow");
        }
        trackSlackSu = slack;
        trackAgeCapTicks = ageCap;
        trackJitterTicks = jitter;
        trackGateOn = gate;
        return notes.toString();
    }

    /** {@link #parseTicks}'s answer for a text that is not an int: outside the int range, so no int equals it. */
    private static final long TICKS_UNPARSED = Long.MIN_VALUE;

    /** A tick setting's text as an int: {@code fallback} for null, {@link #TICKS_UNPARSED} for a text that does not parse. */
    private static long parseTicks(String text, int fallback) {
        if (text == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException unparseable) {
            return TICKS_UNPARSED; // logged once: the caller's note line for this key
        }
    }

    private static void noteHopTrackSetting(StringBuilder notes, String key, String used) {
        if (notes.length() > 0) {
            notes.append('\n');
        }
        notes.append("adopt_hop_track_setting key=").append(key).append(" used=").append(used);
    }

    /** The track slack in force, su, in [0, 300]. Lock-free. */
    public static float hopTrackSlackSu() {
        return trackSlackSu;
    }

    /** The window's hard age cap in force, ticks, in [0, the ring depth - 2]. Lock-free. */
    public static int hopTrackAgeCapTicks() {
        return trackAgeCapTicks;
    }

    /** The arrival jitter allowance in force, ticks, in [0, the age cap]. Lock-free. */
    public static int hopTrackJitterTicks() {
        return trackJitterTicks;
    }

    /** Whether a far hop's location write is withheld (the gate) or only counted (shadow, the default). Lock-free. */
    public static boolean hopTrackGateOn() {
        return trackGateOn;
    }

    /**
     * Whether a posted ray for this ship (IDENTITY) + mount still pends: the {@link #consume}
     * match, with no removal. For the charge-cadence ledger's birth read on the tick after a serve:
     * an entry the engine's onFire dispatch consumed means the force-fire produced a birth. Sound only
     * when read BEFORE the tick's first {@link #post}, since stale entries drain inside
     * {@link #post} and {@link #roundCaptureMisses}; an entry drained early (the cap, the round
     * line) reads as a birth, an over-debit on the cheat-safe side. At the cap that drained entry
     * may be ANOTHER seat's ({@link #MAX_PENDING} is sized so lawful play does not reach it).
     *
     */
    public static synchronized boolean pendingFor(Object ship, int mountIndex) {
        if (ship == null || mountIndex < 0 || pending.isEmpty()) {
            return false;
        }
        for (Entry e : pending) {
            if (e.ship == ship && e.mountIndex == mountIndex) {
                return true;
            }
        }
        return false;
    }

    /** Round end: drain EVERYTHING as stale, then return-and-reset the miss counter. */
    public static synchronized long roundCaptureMisses() {
        captureMisses += pending.size();
        pending.clear();
        long misses = captureMisses;
        captureMisses = 0L;
        return misses;
    }

    /**
     * Stamps the serve tick the coming engine advance
     * belongs to. Called ONCE per tick by whatever drives the engine, BEFORE the advance, so every
     * birth of that advance reads one value. A signed long as the driver counts its ticks (a
     * serve's sim tick is at least 0).
     *
     * <p>WHY a stamp and not the consumed entry's post tick: {@link #consume} has no tick test, so
     * a birth the engine delivers late carries the tick of an older post. Keyed on that, the hop
     * gate would walk a body list filled for another tick, and {@code adopt_hop_tick_ns_max}
     * would sum sweeps of different ticks.
     */
    public static synchronized void stampServeTick(long simTick) {
        serveTick = simTick;
    }

    /**
     * The last stamped serve tick (signed, as stamped); 0 before the first stamp. A driver that
     * never stamps reads one value for good, which is why the hop gate keys its body list on the
     * engine's own clock as well.
     */
    public static synchronized long serveTick() {
        return serveTick;
    }

    /**
     * One adopted birth's hop against a scalar reach bound,
     * recorded on the serve thread (the lock is for the round-line reader, as for the rest of this
     * class). The hop counts far when it is longer than {@code reachSu}. The hop gate itself
     * records through the track form
     * {@link #recordHop(int, int, long, long, float, float, float, int, int)}; the two forms share
     * every count but far and over_max, and this one leaves the passing figures alone.
     *
     * @param verdict a {@link ShotSweepLaw} verdict: CLEAR = swept; SHIELD, HULL, INSIDE = swept
     *     and blocked by that kind; anything else (UNSWEPT included) = unswept
     * @param bodies the size of the gate's body list at this birth, at least 0
     * @param sweepNanos the sweep's wall time, at least 0; negative = no sweep ran (no sample).
     *     The JVM's FIRST sample is kept apart (it times class loading and cold code, not the
     *     sweep) and never enters ns_max, ns_avg or tick_ns_max
     * @param tick the serve tick the birth belongs to: the gate passes {@link #serveTick}
     *     (signed, as stamped); the samples of one tick are summed for tick_ns_max
     * @param hopSu the hop's length, su, at least 0; NaN or infinite = no measure (no histogram
     *     bucket, no maximum, no reach compare)
     * @param reachSu the reach bound D, su, at least 0; negative or NaN (the law's
     *     {@link ShotSweepLaw#REACH_UNSWEPT}) = this birth adds nothing to far / over_max
     */
    public static synchronized void recordHop(int verdict, int bodies, long sweepNanos, long tick,
            float hopSu, float reachSu) {
        countHopLocked(verdict, bodies, sweepNanos, tick, hopSu);
        if (hopSu >= 0f && hopSu <= Float.MAX_VALUE && reachSu >= 0f && hopSu > reachSu) {
            hopFar++;
            if (hopSu - reachSu > hopOverMaxSu) {
                hopOverMaxSu = hopSu - reachSu;
            }
        }
    }

    /**
     * One adopted birth's hop with its track residual,
     * recorded by the hop gate on the serve thread. Every count but far and over_max is the
     * scalar form's. Far is the track bound's: {@link ShotSweepLaw#trackFar} of the residual
     * against the slack, so a residual that did not read ({@link ShotSweepLaw#TRACK_UNSWEPT})
     * counts far, with no excess. A hop that is not far is a PASSING hop and feeds the three
     * figures a slack or a window is re-set from: the largest residual, the largest matched age
     * and the smallest spare (the window's age minus the matched age).
     *
     * @param verdict as the scalar form's
     * @param bodies as the scalar form's
     * @param sweepNanos as the scalar form's
     * @param tick as the scalar form's
     * @param hopSu as the scalar form's (the histogram and the maximum stay the hop's length)
     * @param residualSu r, su; NaN = no residual was taken (the hop did not measure): the birth
     *     then adds nothing to far, over_max or the passing figures
     * @param slackSu the slack in force, su, at least 0
     * @param matchAgeTicks the matched track point's age, ticks, at least 0
     * @param windowAgeTicks the window's age, ticks, at least {@code matchAgeTicks} (a smaller
     *     one reads as no spare)
     * @return true when this birth counted far: the one answer the far row is recorded on
     */
    public static synchronized boolean recordHop(int verdict, int bodies, long sweepNanos, long tick,
            float hopSu, float residualSu, float slackSu, int matchAgeTicks, int windowAgeTicks) {
        countHopLocked(verdict, bodies, sweepNanos, tick, hopSu);
        if (Float.isNaN(residualSu)) {
            return false;
        }
        if (ShotSweepLaw.trackFar(residualSu, slackSu)) {
            hopFar++;
            float over = residualSu - slackSu;
            if (over <= Float.MAX_VALUE && over > hopOverMaxSu) {
                hopOverMaxSu = over;
            }
            return true;
        }
        if (residualSu > hopRMaxSu) {
            hopRMaxSu = residualSu;
        }
        if (matchAgeTicks > hopAgeMax) {
            hopAgeMax = matchAgeTicks;
        }
        int spare = Math.max(0, windowAgeTicks - matchAgeTicks);
        if (hopSpareMin < 0 || spare < hopSpareMin) {
            hopSpareMin = spare;
        }
        return false;
    }

    /** The counts both forms of {@link #recordHop} share; the caller holds the class monitor. */
    private static void countHopLocked(int verdict, int bodies, long sweepNanos, long tick, float hopSu) {
        switch (verdict) {
            case ShotSweepLaw.CLEAR:
                hopSwept++;
                break;
            case ShotSweepLaw.SHIELD:
                hopSwept++;
                hopShield++;
                break;
            case ShotSweepLaw.HULL:
                hopSwept++;
                hopHull++;
                break;
            case ShotSweepLaw.INSIDE:
                hopSwept++;
                hopInside++;
                break;
            default:
                hopUnswept++;
                break;
        }
        if (bodies > hopBodiesMax) {
            hopBodiesMax = bodies;
        }
        if (sweepNanos >= 0L) {
            if (hopColdNanos < 0L) {
                hopColdNanos = sweepNanos;
            } else {
                hopNsSamples++;
                hopNsSum += sweepNanos;
                if (sweepNanos > hopNsMax) {
                    hopNsMax = sweepNanos;
                }
                if (!hopTickOpen || tick != hopTickKey) {
                    hopTickOpen = true;
                    hopTickKey = tick;
                    hopTickNanos = 0L;
                }
                hopTickNanos += sweepNanos;
                if (hopTickNanos > hopTickNsMax) {
                    hopTickNsMax = hopTickNanos;
                }
            }
        }
        if (hopSu >= 0f && hopSu <= Float.MAX_VALUE) {
            int bucket = 0;
            while (bucket < HOP_HIST_BOUNDS_SU.length && hopSu >= HOP_HIST_BOUNDS_SU[bucket]) {
                bucket++;
            }
            hopHist[bucket]++;
            if (hopSu > hopMaxSu) {
                hopMaxSu = hopSu;
            }
        }
    }

    /**
     * The emitter's speed rule wrote a speed more than 1 su/s off the declared one
     * ({@code adopt_speed_clamped}); serve thread.
     */
    public static synchronized void recordSpeedClamped() {
        speedClamped++;
    }

    /**
     * A withheld adopted birth whose declared bearing did
     * not hold from the engine's spawn point, so nothing was written and the newborn stayed the
     * engine's own birth ({@code adopt_hop_facing_kept}); serve thread. The same birth is also
     * in {@link #recordHop}'s counts, by its sweep verdict.
     */
    public static synchronized void recordFacingKept() {
        hopFacingKept++;
    }

    /**
     * The far-hop row's field indices, in print order. One
     * row = one adopted birth that counted far. The hop gate fills it for a birth whose track
     * residual passed the slack or did not read: the residual with its ages, and what the ship
     * was doing, so a re-shaped bound is graded against recorded rows. Numbers only: no id, no
     * name, no text. This field: the hop's length |M - S|, su.
     */
    public static final int FAR_HOP = 0;
    /** The bound the birth passed, su (at least 0): for the hop gate's rows, the track slack in force. */
    public static final int FAR_REACH = 1;
    /** b = |S - mount|, su. */
    public static final int FAR_B = 2;
    /** The declared bearing minus the mount's current angle, degrees, unwrapped. */
    public static final int FAR_DELTA = 3;
    /** The firing ship's speed, su a second. */
    public static final int FAR_V = 4;
    /** The firing ship's turn rate, degrees a second, signed as the engine reports it. */
    public static final int FAR_W = 5;
    /** a = |S - ship centre|, su. */
    public static final int FAR_A = 6;
    /** The hop M - S along the ship's unit velocity, su (signed; 0 below 1 su/s). */
    public static final int FAR_ALONG = 7;
    /** The hop M - S on the velocity's left normal, su (signed; 0 below 1 su/s). */
    public static final int FAR_ACROSS = 8;
    /** The ship system: 0 none, 1 IDLE, 2 IN, 3 ACTIVE, 4 OUT, 5 COOLDOWN, 9 other or unread. */
    public static final int FAR_SYS = 9;
    /** The system's effect level, 0..1 (0 with no system). */
    public static final int FAR_LEVEL = 10;
    /** The ship is phased: 1, else 0. */
    public static final int FAR_PHASED = 11;
    /** The ship's time multiplier (1 = normal time). */
    public static final int FAR_TMULT = 12;
    /** The newborn is a ray (beam or ballistic-as-beam spawn): 1, else 0. */
    public static final int FAR_RAY = 13;
    /** The sweep verdict, a {@link ShotSweepLaw} verdict int. */
    public static final int FAR_VERDICT = 14;
    /** The track residual r, su ({@link ShotSweepLaw#TRACK_UNSWEPT} = it did not read). */
    public static final int FAR_R = 15;
    /** The matched track point's age, ticks (0 = the ship's live centre). */
    public static final int FAR_MATCH_AGE = 16;
    /** The birth's tick minus the declaration's own tick, either sign. */
    public static final int FAR_DECLARED_AGE = 17;
    /** The seat's echo maximum as posted, ticks. */
    public static final int FAR_ECHO_MAX = 18;
    /** The field count of one far row. */
    public static final int FAR_FIELDS = 19;
    /** Far rows kept a round; later far births still count in far but leave no row. */
    public static final int FAR_ROWS_MAX = 16;
    /**
     * One printed row at its widest: ';' and a long tick, then per field ',' and a %.2f float at
     * its widest. So the far rows add at most {@link #FAR_ROWS_MAX} times this to the round line:
     * 16 rows of 857 chars = 13712 bytes (every char is ASCII), whatever a client declares.
     */
    private static final int FAR_ROW_CHARS_MAX = 21 + FAR_FIELDS * 44;
    private static final float[] farRows = new float[FAR_ROWS_MAX * FAR_FIELDS];
    private static final long[] farTicks = new long[FAR_ROWS_MAX];
    private static int farKept;

    /**
     * One far birth's row, recorded by the hop gate on the
     * serve thread ({@code adopt_hop_far_rows}). The first {@link #FAR_ROWS_MAX} of a round are
     * kept and later ones dropped, so a client cannot grow the round line past the cap; the far
     * count holds every far birth, so far minus kept = births with no row. Copies, never keeps,
     * the caller's array.
     *
     * @param tick the serve tick the birth belongs to (signed, as stamped)
     * @param fields the row in {@link #FAR_HOP} ... {@link #FAR_ECHO_MAX} order; null or shorter
     *     than {@link #FAR_FIELDS} = ignored; any value (NaN = a read that was missing)
     */
    public static synchronized void recordFarHop(long tick, float[] fields) {
        if (fields == null || fields.length < FAR_FIELDS || farKept >= FAR_ROWS_MAX) {
            return;
        }
        System.arraycopy(fields, 0, farRows, farKept * FAR_FIELDS, FAR_FIELDS);
        farTicks[farKept] = tick;
        farKept++;
    }

    /**
     * The hop meters as round-line tokens, leading space
     * included. A PURE read: nothing is drained or reset, so the warm pre-build, the receipt and
     * the round line can each carry it; {@link #resetHopRound} is the separate reset. Counts and
     * measures only (no player text); su to one decimal under the root locale.
     *
     * <p>{@code swept} = births whose sweep completed (clear or blocked); {@code blocked} = those
     * a body stopped, by kind; {@code unswept} = births the gate could not judge (a declaration
     * that is not finite or whose bearing is out of bound, a refused input, a throw);
     * {@code ns_avg} = the warm mean; {@code tick_ns_max}
     * = the worst tick's summed sweep time; {@code hist} = hop lengths in the buckets 0-10, 10-25,
     * 25-50, 50-100, 100-200, 200-300 and 300+ su; {@code far} = births past their bound (for the
     * hop gate: a track residual past the slack, or one that did not read), {@code over_max} =
     * the largest finite excess over the bound (0.0 with none); {@code facing_kept}
     * = withheld births left exactly as the engine spawned them, because the declared bearing did
     * not hold from the spawn point (appended after every earlier token, so each keeps its
     * position); {@code r_max} = the largest track residual of a passing hop, su, {@code age_max}
     * = the largest matched age of a passing hop, ticks, {@code spare_min} = the smallest spare
     * of a passing hop (its window's age minus its matched age), ticks, -1 with no passing hop;
     * {@code far_rows} = the far rows kept this round, then per row {@code ;} the
     * tick and its {@link #FAR_FIELDS} fields comma-joined in index order (su, speeds and degrees
     * to one decimal, level and time multiplier to two, the coded fields and the tick ages as
     * integers, a non-finite value as the formatter writes it), no space inside it (appended
     * LAST, after spare_min).
     */
    public static synchronized String hopRoundTokens() {
        StringBuilder out = new StringBuilder(448 + farKept * FAR_ROW_CHARS_MAX);
        out.append(" adopt_hop_swept=").append(hopSwept)
                .append(" adopt_hop_blocked=").append(hopShield + hopHull + hopInside)
                .append("(shield:").append(hopShield)
                .append(",hull:").append(hopHull)
                .append(",inside:").append(hopInside).append(')')
                .append(" adopt_hop_unswept=").append(hopUnswept)
                .append(" adopt_hop_bodies_max=").append(hopBodiesMax)
                .append(" adopt_hop_ns_max=").append(hopNsMax)
                .append(" adopt_hop_ns_avg=").append(hopNsSamples == 0L ? 0L : hopNsSum / hopNsSamples)
                .append(" adopt_hop_tick_ns_max=").append(hopTickNsMax)
                .append(" adopt_speed_clamped=").append(speedClamped)
                .append(" adopt_hop_hist=");
        for (int i = 0; i < hopHist.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(hopHist[i]);
        }
        out.append(" adopt_hop_max=").append(String.format(Locale.ROOT, "%.1f", hopMaxSu))
                .append(" adopt_hop_far=").append(hopFar)
                .append(" adopt_hop_over_max=").append(String.format(Locale.ROOT, "%.1f", hopOverMaxSu))
                .append(" adopt_hop_facing_kept=").append(hopFacingKept)
                .append(" adopt_hop_r_max=").append(String.format(Locale.ROOT, "%.1f", hopRMaxSu))
                .append(" adopt_hop_age_max=").append(hopAgeMax)
                .append(" adopt_hop_spare_min=").append(hopSpareMin);
        // The far rows, formatted here at round cadence only.
        out.append(" adopt_hop_far_rows=").append(farKept);
        for (int r = 0; r < farKept; r++) {
            out.append(';').append(farTicks[r]);
            for (int f = 0; f < FAR_FIELDS; f++) {
                float v = farRows[r * FAR_FIELDS + f];
                out.append(',');
                if (Float.isFinite(v) && (f == FAR_SYS || f == FAR_PHASED || f == FAR_RAY || f == FAR_VERDICT
                        || f == FAR_MATCH_AGE || f == FAR_DECLARED_AGE || f == FAR_ECHO_MAX)) {
                    out.append((int) v);
                } else {
                    out.append(String.format(Locale.ROOT, f == FAR_LEVEL || f == FAR_TMULT ? "%.2f" : "%.1f", v));
                }
            }
        }
        return out.toString();
    }

    /**
     * The per-round reset of the hop meters, called by the
     * serve right after each line that printed {@link #hopRoundTokens} and never at the warm
     * pre-build. The cold-sample latch is NOT reset: it marks the JVM's first sweep, not a round's.
     * The seat rings are NOT touched either: one of those lines is the mid-round receipt, and a
     * track must outlive it ({@link #resetHopTrack} is the rings' clear).
     */
    public static synchronized void resetHopRound() {
        Arrays.fill(hopHist, 0L);
        hopSwept = 0L;
        hopShield = 0L;
        hopHull = 0L;
        hopInside = 0L;
        hopUnswept = 0L;
        hopBodiesMax = 0;
        hopNsMax = 0L;
        hopNsSum = 0L;
        hopNsSamples = 0L;
        hopTickNsMax = 0L;
        hopTickNanos = 0L;
        hopTickKey = 0L;
        hopTickOpen = false;
        speedClamped = 0L;
        hopMaxSu = 0f;
        hopFar = 0L;
        hopOverMaxSu = 0f;
        hopFacingKept = 0L;
        hopRMaxSu = 0f;
        hopAgeMax = 0;
        hopSpareMin = -1;
        farKept = 0;
    }

    /** The JVM's first sweep sample, ns, kept apart from the round meters; -1 until taken. */
    public static synchronized long hopColdNanos() {
        return hopColdNanos;
    }

    private static void drainStaleLocked(long simTick) {
        while (!pending.isEmpty() && pending.peekFirst().postTick < simTick) {
            pending.pollFirst();
            captureMisses++;
        }
    }
}
