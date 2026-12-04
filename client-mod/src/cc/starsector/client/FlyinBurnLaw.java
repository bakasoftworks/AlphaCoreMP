package cc.starsector.client;

/**
 * The API-free home of {@link PredictReconcileCombatPlugin#flyinBurnFor}'s law.
 * a top-level class free of API types loads WITHOUT
 * {@link PredictReconcileCombatPlugin} (whose superclass is the API's
 * {@code BaseEveryFrameCombatPlugin}), so the no-API {@code RosterAppendOfficerRowSmoke} JVM
 * ({@code client-mod/build.ps1}: selftest + mod jar + server classes only) pins it as C-AT3.
 * Moved verbatim out of the plugin, where it was nested. The replica falling-edge watch's pure law
 * ({@link ReplicaDriveEdge}) lives here for the same reason.
 *
 */
final class FlyinBurnLaw {
    private FlyinBurnLaw() {
    }

    static float burnFor(boolean appended, boolean remounted, boolean atRest, boolean fighter,
            float burnSec) {
        if (!(appended || remounted)) {
            return 0f;
        }
        if (appended && !remounted && atRest) {
            return 0f;
        }
        return fighter ? 0f : burnSec;
    }

    /**
     * The replica falling-edge watch, the pure law ({@link RemoteFlyinLane#replicaDriveEdge} is its handler).
     * WHY: a replica minted with a local fly-in burn (a wave hull, a remounted seat, a reset seat re-bind: one
     * rule, watched whenever the mint burn is positive) runs its OWN engine travel-drive timer, which can
     * outlast the server's twin (the engine's own random tail, or a collision cut on the server only).
     *The server's drive-lock pose bit (the "travel drive blocks firing"
     * stamp, {@code FLAG_DRIVE_LOCK}) falling is the server's drive ending, so the copy's drive is turned off
     * once at that edge with the engine's own verb (the own-ship drive-lock idiom).
     *
     * <p>States: {@link #UNWATCHED} (no watch, or ended), {@link #ARMED} (watching, no SET seen yet),
     * {@link #SEEN_SET} (a SET seen: the next fresh, flags-known CLEAR is the edge, which ends the watch even
     * when the copy's drive is already off). A stale or flags-unknown pose never advances the state, and no SET
     * ever means no edge, so a server that never stamps the bit on that hull changes nothing.
     *
     * <p>Named residuals: (a) a copy first seen after the server's drive already ended never sees a SET and
     * burns its full local time; (b) a client-only EARLY cut (the copy's drive ending before the server's) is
     * not covered; (c) the edge fires at the server's charge-down start (the bit reads CLEAR while the drive
     * charges down), not at drive-off. No added latency: the edge only ever ends a client-only drive early.
     *
     *
     */
    static final class ReplicaDriveEdge {
        static final int UNWATCHED = 0;
        static final int ARMED = 1;
        static final int SEEN_SET = 2;

        private ReplicaDriveEdge() {
        }

        /** The state a mint starts: watched iff the mint burn &gt; 0; a fresh flags-known SET mint pose starts SEEN_SET. */
        static int atMint(float mintBurn, boolean fresh, boolean flagsKnown, boolean driveBit) {
            if (!(mintBurn > 0f)) {
                return UNWATCHED;
            }
            return fresh && flagsKnown && driveBit ? SEEN_SET : ARMED;
        }

        /** True on exactly the falling edge: a SEEN_SET watch meets a fresh flags-known CLEAR pose. */
        static boolean falls(int state, boolean fresh, boolean flagsKnown, boolean driveBit) {
            return state == SEEN_SET && fresh && flagsKnown && !driveBit;
        }

        /** The state after one pose: SET arms the edge, the falling edge ends the watch, else unchanged. */
        static int next(int state, boolean fresh, boolean flagsKnown, boolean driveBit) {
            if (state == UNWATCHED || !fresh || !flagsKnown) {
                return state;
            }
            if (driveBit) {
                return SEEN_SET;
            }
            return state == SEEN_SET ? UNWATCHED : state;
        }
    }
}
