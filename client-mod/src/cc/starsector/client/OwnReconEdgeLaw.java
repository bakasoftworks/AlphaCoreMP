package cc.starsector.client;

/**
 * The pure cause law that splits the own-ship reconcile
 * residual meters and the foe-interp divergence by cause.
 *
 * <p>WHY: two KNOWN pose edges dominate those meters and mask everything under them. The
 * phase-dive park writes the off-map pose ({@link #PARK_Y}), so a dive enters the residual as one
 * ~1e6 su sample; a debug cursor teleport moves the hull authoritatively, so the first wire pose
 * after it reads a 4-11k su residual before the 300-su hatch snaps. A sum or a max holding either
 * says nothing about the steady reconcile it was built to grade.
 *
 * <p>INVARIANT (split by cause, never drop a sample): only a sample past {@link #gate} that ALSO
 * carries a {@link #known} cause leaves the residual sums and maxes; it is counted into the edge
 * tokens instead, and every count token stays a total (the edge tokens are its classified subset).
 * A large sample or a snap with NO known cause stays in every meter, so a real fork still shows.
 * java.* only (no game type, no game-typed sibling), so the game-free verifier keeps this class
 * and its smoke runs without the engine jars.
 *
 * <p>Reader = the symptom census parser, which reads the meter rows as key=value tokens;
 *
 * delete trigger = the meter row each edge token rides (the edge tokens partition that row's
 * samples and die with it).
 */
final class OwnReconEdgeLaw {

    /** The vanilla off-map park y: the one home, which
     *  {@code PhaseDivePresentLane} re-points to. */
    static final float PARK_Y = -1000000f;

    /** How long a cursor-teleport send may classify one edge. The send leads the server's teleport
     *  by about one round trip, so the stamp is a latch window, never a same-frame key; wall-clock
     *  2.0 s, the same at 60 and 120 Hz. It holds no input: it only classifies a meter sample. */
    static final long TELEPORT_LATCH_NANOS = 2_000_000_000L;

    private OwnReconEdgeLaw() {
    }

    /** True when {@code y} sits in the off-map park half-space, at or below {@code PARK_Y / 2}
     *  (-500,000 su): the complement of the park hold's on-map test for every finite y. NaN reads
     *  false (on-map), so a NaN pose never hides in the edge subset; -Infinity reads off-map, which
     *  no wire pose can carry (the snapshot readers refuse non-finite coordinates). */
    static boolean offMap(float y) {
        return y <= PARK_Y / 2f;
    }

    /** The per-sample gate: the residual is past the snap hatch distance, or the wire pose is parked
     *  off-map. Its two compares are all an ordinary sampled frame pays; the cause lookups
     *  ({@link #known}, {@link #teleportLatched}) run only past it. */
    static boolean gate(float resid, float authY, float snapDistance) {
        return resid > snapDistance || offMap(authY);
    }

    /** True while an unconsumed cursor-teleport send stamp is inside its latch window. Nanos are
     *  signed (a negative {@code System.nanoTime} is normal), so the window is a difference test;
     *  {@code Long.MIN_VALUE} = never sent; a stamp equal to {@code consumedNanos} already classified
     *  its one edge; an expired, unconsumed stamp classifies nothing. */
    static boolean teleportLatched(long sendNanos, long consumedNanos, long nowNanos) {
        return sendNanos != Long.MIN_VALUE && sendNanos != consumedNanos
                && nowNanos - sendNanos >= 0L && nowNanos - sendNanos <= TELEPORT_LATCH_NANOS;
    }

    /** The four known-cause keys of a gated own sample: the dive still playing out; the wire's
     *  off-map park; the LOCAL body parked first (the dive park writes the local pose before the
     *  wire parks it); a latched cursor-teleport send. */
    static boolean known(float authY, float localY, boolean diving, boolean teleportLatched) {
        return diving || offMap(authY) || offMap(localY) || teleportLatched;
    }

    /** True when the LOCAL body is parked off-map while the wire still holds the hull ON the map.
     *A dive's own park leads the wire's by about
     *  one round trip, so a handful of such frames per dive is ordinary; a run of hundreds is a
     *  client-only park (the local body gone while the server flies it), a REAL fork that
     *  {@link #known} files under the edge subset. It is counted into its own token, so the edge
     *  subset can never hide it. */
    static boolean localParkOnly(float authY, float localY) {
        return offMap(localY) && !offMap(authY);
    }
}
