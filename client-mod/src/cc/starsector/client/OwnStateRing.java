package cc.starsector.client;

/**
 * The own-state ring, one slot per render frame of the own
 * ship's local state as sampled before that frame's reconcile, plus the per-law write totals that
 * tell the reconcile's own writes from a free error.
 *
 * <p>WHY: the reconcile writes wire values into the local own state on the render thread, so a
 * local frame compared against the snapshot it is matched to agrees with itself wherever a law has
 * just copied the wire in. Every writer therefore books into a cumulative per-law total, and each
 * sample copies all of them into its slot: a law wrote in frame f exactly when its total moved
 * between the samples of f and f + 1. A velocity writer books its (dvx, dvy) through the ONE method
 * {@link #bookVelocity}, so an offline census subtracts the booked sum and reads the free error; a
 * count-only writer books a count through {@link #bookCount}; a count-only writer that already
 * counts its writes is READ through {@link #loadCount}, never counted twice.
 *
 * <p>INVARIANTS: a slot stores its FULL key (the frame index), so a read of a frame the ring never
 * held or has since overwritten (the same slot, {@link #CAPACITY} frames later) is a counted MISS,
 * never another frame's values. The ring stores EVERY sampled frame whatever its edge class or life
 * epoch: a reader skips a dive, cursor-teleport or fly-in-hold frame by the class in its flags word,
 * the ring never filters. The totals are cumulative and no sample resets them.
 *
 * <p>THREADING (one-thread contract): the render thread is the only writer AND the only reader (it
 * samples at the snapshot deposit, books at each writer, and reads when it builds a tick record at a
 * fresh snapshot), so the arrays are plain and unguarded. A read still copies the slot and re-checks
 * its key. A reader on another thread would need an atomic publication protocol (a re-checked
 * sequence under volatile stores), which this class does not provide.
 *
 * <p>RESIDENCY: every array is allocated in the constructor. A sample, a booking and a read are
 * primitive stores and copies into fixed arrays: no allocation, no lock, no lambda, no string.
 * java.* only (no game type), so the game-free verifier keeps this class and its smoke runs without
 * the engine jars; whatever reads the engine for a sample lives outside it.
 */
final class OwnStateRing {

    /** Slots: 2048 frames (about 17 s at 120 fps, 34 s at 60 fps). A power of two, so the slot of a
     *  frame is {@code frameIndex & (CAPACITY - 1)}. */
    static final int CAPACITY = 2048;
    private static final int MASK = CAPACITY - 1;

    /** The key of a slot never written. A sampled frame index is never negative. */
    private static final long EMPTY = -1L;

    /** The largest UP seq a sample takes: the wire seq is an unsigned 32-bit value; 0 = no UP sent
     *  yet. */
    static final long UP_SEQ_MAX = 0xFFFFFFFFL;

    // ---- law ids. The ids name the ring's total slots; a caller may book several writers onto one
    // id. Velocity laws are [0, VELOCITY_LAW_COUNT) and book (dvx, dvy); count-only laws are
    // [VELOCITY_LAW_COUNT, LAW_COUNT) and book a count only.

    /** Velocity: {@code PredictReconcileCombatPlugin.maintainOwnVelReconcile}, the OwnVelReconcileLaw
     *  slew. */
    static final int LAW_VEL_RECONCILE_SLEW = 0;
    /** Velocity: {@code PredictReconcileCombatPlugin.maintainStepRebase}. */
    static final int LAW_VEL_STEP_REBASE = 1;
    /** Velocity: {@code PredictReconcileCombatPlugin.maintainVelocityGlide}. */
    static final int LAW_VEL_GLIDE = 2;
    /** Velocity: {@code PredictReconcileCombatPlugin.maintainGlideEscape}. */
    static final int LAW_VEL_GLIDE_ESCAPE = 3;
    /** Velocity: {@code PredictReconcileCombatPlugin.maintainPreMatchHold}. */
    static final int LAW_VEL_PRE_MATCH_HOLD = 4;
    /** Velocity: {@code RejoinRebaselineLane.onFirstOwnSight}. */
    static final int LAW_VEL_REJOIN_FIRST_SIGHT = 5;
    /** Velocity: {@code RejoinRebaselineLane.maintainPreAdoptBurnKill}. */
    static final int LAW_VEL_PRE_ADOPT_BURN_KILL = 6;
    /** Velocity: {@code RejoinRebaselineLane.hardSnapToPose}. */
    static final int LAW_VEL_HARD_SNAP = 7;
    /** The velocity law count: ids below it carry a dv pair. */
    static final int VELOCITY_LAW_COUNT = 8;

    /** Count-only: the angular-velocity zero in {@code PredictReconcileCombatPlugin.advanceBody}
     *  (the drone facing apply). */
    static final int LAW_ANGVEL_DRONE_FACING = 8;
    /** Count-only: the angular-velocity zero in {@code PredictReconcileCombatPlugin.maintainPreMatchHold}
     *  (the hold park). */
    static final int LAW_ANGVEL_PRE_MATCH_HOLD = 9;
    /** Count-only: the hard-flux pin in {@code PredictReconcileCombatPlugin.maintainOwnFlux}. */
    static final int LAW_HARD_FLUX_PIN = 10;
    /** Count-only: the own fire-lock flux re-base in {@code FireLaneCoordinator}. */
    static final int LAW_FIRE_LANE_FLUX_PIN = 11;
    /** Count-only: the own overload / vent slave in {@code PredictReconcileCombatPlugin}. */
    static final int LAW_OVERLOAD_VENT_SLAVE = 12;
    /** Count-only: the CR pin in {@code PredictReconcileCombatPlugin.maintainOwnCr}. */
    static final int LAW_CR_PIN = 13;
    /** Count-only: the own hull write in {@code OwnDetLane}. */
    static final int LAW_OWN_HULL = 14;
    /** Count-only: the angular-velocity write in {@code RejoinRebaselineLane.hardSnapToPose} (own body only). */
    static final int LAW_ANGVEL_HARD_SNAP = 15;
    /** Every law id is in [0, LAW_COUNT). */
    static final int LAW_COUNT = 16;

    // ---- the flags word: single bits from bit 0, then three CODE_BITS-wide code fields; bits 16-31
    // stay 0.

    /** Flags bit: the own flux tracker is overloaded. */
    static final int FLAG_OVERLOADED = 1;
    /** Flags bit: the own flux tracker is venting. */
    static final int FLAG_VENTING = 1 << 1;
    /** Flags bit: the own ship is phased. */
    static final int FLAG_PHASED = 1 << 2;
    /** Flags bit: the own shield is on. */
    static final int FLAG_SHIELD_ON = 1 << 3;
    /** Flags bit: an own weapon burst is live. */
    static final int FLAG_BURST_LIVE = 1 << 4;
    /** Flags bit: the own ship took a hit this frame. */
    static final int FLAG_OWN_HIT = 1 << 5;
    /** Flags bit, RESERVED for a per-frame nudged mark:
     *  {@link #packFlags} never sets it, so it reads 0 until a writer ORs it into the word. */
    static final int FLAG_NUDGED_RESERVED = 1 << 6;

    /** Each code field is 3 bits wide: a code is in [0, 7]; a wider value is masked to its field. */
    static final int CODE_BITS = 3;
    static final int CODE_MASK = (1 << CODE_BITS) - 1;
    /** The ship-system state code field (bits 7-9). Its values are the caller's mapping. */
    static final int SYSTEM_SHIFT = 7;
    /** The cloak state code field (bits 10-12). Its values are the caller's mapping. */
    static final int CLOAK_SHIFT = 10;
    /** The edge-class code field (bits 13-15), one of the {@code EDGE_*} codes. */
    static final int EDGE_SHIFT = 13;

    /** Edge class: no known pose edge. */
    static final int EDGE_NONE = 0;
    /** Edge class: the phase dive still playing out ({@link OwnReconEdgeLaw#known}'s dive key). */
    static final int EDGE_DIVE = 1;
    /** Edge class: the wire pose parked off-map ({@link OwnReconEdgeLaw#offMap} on the wire y). */
    static final int EDGE_WIRE_OFF_MAP = 2;
    /** Edge class: the LOCAL body parked off-map first ({@link OwnReconEdgeLaw#offMap} on the local
     *  y). */
    static final int EDGE_LOCAL_PARKED_FIRST = 3;
    /** Edge class: a cursor-teleport send inside its latch window
     *  ({@link OwnReconEdgeLaw#teleportLatched}). */
    static final int EDGE_TELEPORT_LATCHED = 4;
    /** Edge class: the local body parked while the wire holds the hull on the map
     *  ({@link OwnReconEdgeLaw#localParkOnly}). */
    static final int EDGE_LOCAL_PARK_ONLY = 5;
    /** Edge class: the fly-in hold. A frame carries ONE class; which one a frame with several keys
     *  carries is the caller's precedence. */
    static final int EDGE_FLY_IN_HOLD = 6;

    // ---- the slots (structure of arrays, index = slot)
    private final long[] slotKey;
    private final long[] slotNanos;
    private final float[] slotDt;
    private final float[] slotLocX;
    private final float[] slotLocY;
    private final float[] slotVelX;
    private final float[] slotVelY;
    private final float[] slotFacing;
    private final float[] slotAngVel;
    private final float[] slotCurrFlux;
    private final float[] slotHardFlux;
    private final int[] slotFlags;
    private final int[] slotHeld;
    private final long[] slotUpSeq;
    private final int[] slotEpoch;
    /** CAPACITY x LAW_COUNT: each slot's copy of every law count at its sample. */
    private final long[] slotCount;
    /** CAPACITY x VELOCITY_LAW_COUNT: each slot's copy of every velocity law's dv sums. */
    private final double[] slotDvx;
    private final double[] slotDvy;

    // ---- the live cumulative totals, booked between samples
    private final long[] lawCount;
    private final double[] lawDvx;
    private final double[] lawDvy;

    // ---- meters (each a cumulative count >= 0)
    private long hits;
    private long misses;
    private long rejectedSamples;
    private long rejectedBookings;
    private long nonFiniteDv;

    OwnStateRing() {
        slotKey = new long[CAPACITY];
        java.util.Arrays.fill(slotKey, EMPTY);
        slotNanos = new long[CAPACITY];
        slotDt = new float[CAPACITY];
        slotLocX = new float[CAPACITY];
        slotLocY = new float[CAPACITY];
        slotVelX = new float[CAPACITY];
        slotVelY = new float[CAPACITY];
        slotFacing = new float[CAPACITY];
        slotAngVel = new float[CAPACITY];
        slotCurrFlux = new float[CAPACITY];
        slotHardFlux = new float[CAPACITY];
        slotFlags = new int[CAPACITY];
        slotHeld = new int[CAPACITY];
        slotUpSeq = new long[CAPACITY];
        slotEpoch = new int[CAPACITY];
        slotCount = new long[CAPACITY * LAW_COUNT];
        slotDvx = new double[CAPACITY * VELOCITY_LAW_COUNT];
        slotDvy = new double[CAPACITY * VELOCITY_LAW_COUNT];
        lawCount = new long[LAW_COUNT];
        lawDvx = new double[VELOCITY_LAW_COUNT];
        lawDvy = new double[VELOCITY_LAW_COUNT];
    }

    /**
     * Stores one frame into slot {@code frameIndex & (CAPACITY - 1)}, with a copy of every law total
     * as it stands now, and returns true. Domains: {@code frameIndex} >= 0 (the render frame
     * counter); {@code sampleNanos} SIGNED ({@code System.nanoTime}, a negative value is normal);
     * {@code dt} the frame's seconds; locations in su, velocities in su/s, facing in degrees, angVel
     * in degrees/s, flux in the tracker's own units; {@code flags} a {@link #packFlags} word;
     * {@code heldMask} a bit set (any int, the sign bit included); {@code upSeqLastSent} in
     * [0, {@link #UP_SEQ_MAX}], 0 = none sent yet; {@code lifeEpoch} >= 0, bumped at each respawn. A
     * value outside its domain writes NOTHING, counts into {@link #rejectedSamples} and returns
     * false; a frame's edge class or epoch never refuses it.
     */
    boolean sample(long frameIndex, long sampleNanos, float dt, float locX, float locY, float velX,
            float velY, float facing, float angVel, float currFlux, float hardFlux, int flags,
            int heldMask, long upSeqLastSent, int lifeEpoch) {
        if (frameIndex < 0L || upSeqLastSent < 0L || upSeqLastSent > UP_SEQ_MAX || lifeEpoch < 0) {
            rejectedSamples++;
            return false;
        }
        int s = (int) (frameIndex & MASK);
        slotNanos[s] = sampleNanos;
        slotDt[s] = dt;
        slotLocX[s] = locX;
        slotLocY[s] = locY;
        slotVelX[s] = velX;
        slotVelY[s] = velY;
        slotFacing[s] = facing;
        slotAngVel[s] = angVel;
        slotCurrFlux[s] = currFlux;
        slotHardFlux[s] = hardFlux;
        slotFlags[s] = flags;
        slotHeld[s] = heldMask;
        slotUpSeq[s] = upSeqLastSent;
        slotEpoch[s] = lifeEpoch;
        System.arraycopy(lawCount, 0, slotCount, s * LAW_COUNT, LAW_COUNT);
        System.arraycopy(lawDvx, 0, slotDvx, s * VELOCITY_LAW_COUNT, VELOCITY_LAW_COUNT);
        System.arraycopy(lawDvy, 0, slotDvy, s * VELOCITY_LAW_COUNT, VELOCITY_LAW_COUNT);
        slotKey[s] = frameIndex;
        return true;
    }

    /**
     * THE one velocity booking: velocity law {@code lawId} (in [0, {@link #VELOCITY_LAW_COUNT}))
     * wrote the own velocity, changing it by ({@code dvx}, {@code dvy}) su/s. Its count moves by 1
     * and its dv sums by the pair, so the count and the dv of a velocity law can never disagree. A
     * count-only or out-of-range id books nothing and counts into {@link #rejectedBookings}; a
     * non-finite component still counts the write but adds neither component (one NaN would poison
     * the cumulative sum for the rest of the session) and counts into {@link #nonFiniteDv}.
     */
    void bookVelocity(int lawId, float dvx, float dvy) {
        if (lawId < 0 || lawId >= VELOCITY_LAW_COUNT) {
            rejectedBookings++;
            return;
        }
        lawCount[lawId]++;
        if (Float.isFinite(dvx) && Float.isFinite(dvy)) {
            lawDvx[lawId] += dvx;
            lawDvy[lawId] += dvy;
        } else {
            nonFiniteDv++;
        }
    }

    /** One write by count-only law {@code lawId} (in [{@link #VELOCITY_LAW_COUNT},
     *  {@link #LAW_COUNT})). A velocity or out-of-range id books nothing (a velocity write books its
     *  dv through {@link #bookVelocity}) and counts into {@link #rejectedBookings}. */
    void bookCount(int lawId) {
        if (lawId < VELOCITY_LAW_COUNT || lawId >= LAW_COUNT) {
            rejectedBookings++;
            return;
        }
        lawCount[lawId]++;
    }

    /** READS an existing cumulative counter (>= 0) as count-only law {@code lawId}'s total, in place
     *  of booking each write again: the next sample stores {@code total} as is. A caller loads it
     *  before each sample. A velocity id is refused (its count rides its dv booking), as are an
     *  out-of-range id and a negative total; each refusal counts into {@link #rejectedBookings}. */
    void loadCount(int lawId, long total) {
        if (lawId < VELOCITY_LAW_COUNT || lawId >= LAW_COUNT || total < 0L) {
            rejectedBookings++;
            return;
        }
        lawCount[lawId] = total;
    }

    /**
     * Copies frame {@code frameIndex} into {@code out} and returns true, or returns false and counts
     * a MISS when the slot holds another frame (stale, or never written) or the index is negative;
     * on a miss before the copy {@code out} is left untouched. The key is re-checked after the copy,
     * so a slot overwritten during it is a miss too, never a wrong pairing. A caller reads
     * {@code out} only after true.
     */
    boolean read(long frameIndex, Frame out) {
        if (frameIndex < 0L) {
            misses++;
            return false;
        }
        int s = (int) (frameIndex & MASK);
        if (slotKey[s] != frameIndex) {
            misses++;
            return false;
        }
        out.frameIndex = frameIndex;
        out.sampleNanos = slotNanos[s];
        out.dt = slotDt[s];
        out.locX = slotLocX[s];
        out.locY = slotLocY[s];
        out.velX = slotVelX[s];
        out.velY = slotVelY[s];
        out.facing = slotFacing[s];
        out.angVel = slotAngVel[s];
        out.currFlux = slotCurrFlux[s];
        out.hardFlux = slotHardFlux[s];
        out.flags = slotFlags[s];
        out.heldMask = slotHeld[s];
        out.upSeqLastSent = slotUpSeq[s];
        out.lifeEpoch = slotEpoch[s];
        System.arraycopy(slotCount, s * LAW_COUNT, out.counts, 0, LAW_COUNT);
        System.arraycopy(slotDvx, s * VELOCITY_LAW_COUNT, out.dvx, 0, VELOCITY_LAW_COUNT);
        System.arraycopy(slotDvy, s * VELOCITY_LAW_COUNT, out.dvy, 0, VELOCITY_LAW_COUNT);
        if (slotKey[s] != frameIndex) {
            misses++;
            return false;
        }
        hits++;
        return true;
    }

    /** Packs a flags word: the six state bits from bit 0, then the system, cloak and edge-class code
     *  fields, each code masked to its {@link #CODE_BITS} bits (a code of 9 lands as 1, a code of -1
     *  as 7, never in a neighbour). The reserved nudged bit is never set here. */
    static int packFlags(boolean overloaded, boolean venting, boolean phased, boolean shieldOn,
            boolean burstLive, boolean ownHit, int systemCode, int cloakCode, int edgeClass) {
        int word = 0;
        if (overloaded) {
            word |= FLAG_OVERLOADED;
        }
        if (venting) {
            word |= FLAG_VENTING;
        }
        if (phased) {
            word |= FLAG_PHASED;
        }
        if (shieldOn) {
            word |= FLAG_SHIELD_ON;
        }
        if (burstLive) {
            word |= FLAG_BURST_LIVE;
        }
        if (ownHit) {
            word |= FLAG_OWN_HIT;
        }
        return word | ((systemCode & CODE_MASK) << SYSTEM_SHIFT)
                | ((cloakCode & CODE_MASK) << CLOAK_SHIFT)
                | ((edgeClass & CODE_MASK) << EDGE_SHIFT);
    }

    /** True when {@code flags} carries the single bit {@code bit} (a {@code FLAG_*} constant). */
    static boolean has(int flags, int bit) {
        return (flags & bit) != 0;
    }

    /** The ship-system state code in [0, 7]. */
    static int systemCode(int flags) {
        return (flags >>> SYSTEM_SHIFT) & CODE_MASK;
    }

    /** The cloak state code in [0, 7]. */
    static int cloakCode(int flags) {
        return (flags >>> CLOAK_SHIFT) & CODE_MASK;
    }

    /** The edge class in [0, 7], one of the {@code EDGE_*} codes. */
    static int edgeClass(int flags) {
        return (flags >>> EDGE_SHIFT) & CODE_MASK;
    }

    /** Reads that hit. */
    long hits() {
        return hits;
    }

    /** Reads that missed: a stale or never-written slot, or a negative index. */
    long misses() {
        return misses;
    }

    /** Samples refused for a value outside its domain (they wrote nothing). */
    long rejectedSamples() {
        return rejectedSamples;
    }

    /** Bookings and loads refused for a wrong-kind or out-of-range id, or a negative loaded total. */
    long rejectedBookings() {
        return rejectedBookings;
    }

    /** Velocity bookings counted with a non-finite dv component (the pair was not added). */
    long nonFiniteDv() {
        return nonFiniteDv;
    }

    /** A reader's copy of one frame. A reader allocates one once and reuses it for every read, so a
     *  read allocates nothing; its fields mean what {@link #sample}'s parameters mean, and
     *  {@code counts} / {@code dvx} / {@code dvy} are the law totals as they stood at that sample. */
    static final class Frame {
        long frameIndex = EMPTY;
        long sampleNanos;
        float dt;
        float locX;
        float locY;
        float velX;
        float velY;
        float facing;
        float angVel;
        float currFlux;
        float hardFlux;
        int flags;
        int heldMask;
        long upSeqLastSent;
        int lifeEpoch;
        final long[] counts = new long[LAW_COUNT];
        final double[] dvx = new double[VELOCITY_LAW_COUNT];
        final double[] dvy = new double[VELOCITY_LAW_COUNT];
    }
}
