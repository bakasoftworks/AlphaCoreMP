package cc.starsector.server.runtime;

import cc.starsector.server.bridge.AutofireFollowRows;
import cc.starsector.server.bridge.PilotApplyState;
import java.util.Objects;

/**
 * The autofire follow's LIVE rows, answered from the round's pilot intent step: each seat's LIVE block, held in its
 * apply state.
 *
 * <p>WHY a per-call resolve: the proxy around a gun lives as long as its hull, the seat's apply state lives one
 * round, so this keeps only the round's pilot intent step (minted with its own state map every round) and looks the
 * seat's state up on every call. A new round's rows therefore see only that round's states: no block crosses a
 * round wrap.
 *
 * <p>No mode read here: every apply with the mode off drops the seat's LIVE block before the world advance runs any
 * proxy. Never mints a state (a seat with no state this round reads FREE), never answers
 * {@link AutofireFollowBlock#NONE}, keeps nothing between calls. Sim thread only, like the state map it reads.
 *
 * <p>Cost a call: one hash get keyed by the seat's wire id plus one subtraction, no allocation (a seat wire id is
 * its deploy position, a small positive number inside the boxed-long cache while a match has fewer than 128 seats).
 */
public final class AutofireFollowLiveRows implements AutofireFollowRows {

    private final PersistentPilotIntentCombatServer.PilotIntentStep step;

    /** @param step the round's pilot intent step (non-null); the rows answer from its apply states only */
    AutofireFollowLiveRows(PersistentPilotIntentCombatServer.PilotIntentStep step) {
        this.step = Objects.requireNonNull(step, "step");
    }

    @Override
    public AutofireFollowBlock liveBlockFor(long seatWireId, long simTick) {
        PilotApplyState state = step.applyStateOrNull(seatWireId);
        return state == null ? null : state.autofireLiveBlockAt(simTick);
    }
}
