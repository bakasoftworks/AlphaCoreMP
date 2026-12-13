package cc.starsector.server.bridge;

import cc.starsector.server.runtime.AutofireFollowBlock;

/**
 * The autofire follow's LIVE-rows read seam: what the follow step asks, a gun a sim
 * tick, to learn the seat kit's current autofire choice. WHY an interface: the reader (the proxy around
 * the engine's autofire plugin, which lives as long as its HULL) and the holder (the seat's apply state,
 * minted anew every ROUND) have different lifetimes, so the proxy must never keep the holder: it asks
 * through this seam by the seat's wire id each time, and the implementation resolves the holder per call.
 */
public interface AutofireFollowRows {

    /**
     * The LIVE block for the seat at this sim tick, or null = the seat's guns are FREE (vanilla decides,
     * exactly the pre-follow behaviour): the mode is off, no block has arrived, or the last one is stale.
     * Never {@link AutofireFollowBlock#NONE}. Called on the sim thread.
     *
     * @param seatWireId the seat's ship wire id (fixed for the seat, re-pointed onto every hull it flies)
     * @param simTick    the server sim tick the step runs in ({@code >= 0})
     */
    AutofireFollowBlock liveBlockFor(long seatWireId, long simTick);
}
