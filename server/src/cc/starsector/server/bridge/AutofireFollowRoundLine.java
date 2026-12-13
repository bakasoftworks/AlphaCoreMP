package cc.starsector.server.bridge;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * The autofire follow meters of one round, as ONE {@code npeer-serve af_follow} line printed at the round's close:
 * every {@link AutofireFollowProxy.Seat} minted this round with its landed meters summed token by token, the derived
 * gun-ticks, the failed install-home calls and the fence refusals by clause. The line prints every round, with the
 * follow mode off too ({@code seats=0}, every count 0): a meter that never reaches a line cannot be read.
 *
 * <p>The proxy's meters count step PASSES (a fast-time tick passes a gun more than once) and stay passes here;
 * {@code repeat_pass} counts the passes after the first in one sim tick, so {@code gun_ticks} = the passes (meters
 * {@code 0..FOLLOW}: every pass ends in exactly one of them) minus {@code repeat_pass}.
 *
 * <p>Token names come from {@link AutofireFollowProxy#meterName} in meter order, never a second list: a renamed meter
 * renames its token. A count the round did not fill prints 0 and never drops out; only the clause tokens are sparse
 * ({@code fence_cC}, one per clause code with a non-zero sum, ascending; {@code fence_c0} = codes outside
 * {@code 1..CLAUSE_CODES-1}).
 *
 * <p>Sim thread only: Seats are added and the line is built there. Cost: {@link #add}
 * runs once per Seat mint (a hull take), never per tick; the String is built once a round. A Seat's meters are
 * lifetime counts, so a Seat belongs to the one round it was minted in (added again in a later round it would print
 * its earlier passes twice).
 *
 *
 */
public final class AutofireFollowRoundLine {

    /** This round's Seats by identity: the same Seat added twice counts once. */
    private final Set<AutofireFollowProxy.Seat> seats = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Failed install-home calls this round ({@code >= 0}). */
    private long homeFailures;

    /** Adds a Seat minted this round (identity; a repeat is a no-op); {@code null} is refused with a throw. */
    public void add(AutofireFollowProxy.Seat seat) {
        if (seat == null) {
            throw new NullPointerException("af_round_seat");
        }
        seats.add(seat);
    }

    /** Counts one failed install-home call this round. */
    public void noteHomeFailure() {
        homeFailures++;
    }

    /**
     * The round's line, then forgets this round's Seats and its home-failure count (a Seat keeps its own meters).
     *
     * @param round the closing round's index ({@code >= 0}), printed as given
     */
    public String lineAndReset(int round) {
        long[] sums = new long[AutofireFollowProxy.METERS];
        long[] clauses = new long[AutofireFollowFence.CLAUSE_CODES];
        for (AutofireFollowProxy.Seat s : seats) {
            for (int m = 0; m < sums.length; m++) {
                sums[m] += s.count(m);
            }
            for (int c = 0; c < clauses.length; c++) {
                clauses[c] += s.fenceRefusals(c);
            }
        }
        long passes = 0;
        for (int m = 0; m <= AutofireFollowProxy.FOLLOW; m++) {
            passes += sums[m];
        }
        StringBuilder line = new StringBuilder(512);
        line.append("npeer-serve af_follow round=").append(round)
                .append(" seats=").append(seats.size())
                .append(" gun_ticks=").append(passes - sums[AutofireFollowProxy.REPEAT_PASS]);
        for (int m = 0; m < sums.length; m++) {
            line.append(' ').append(AutofireFollowProxy.meterName(m)).append('=').append(sums[m]);
        }
        line.append(" home_fail=").append(homeFailures);
        for (int c = 0; c < clauses.length; c++) {
            if (clauses[c] != 0) {
                line.append(" fence_c").append(c).append('=').append(clauses[c]);
            }
        }
        seats.clear();
        homeFailures = 0;
        return line.toString();
    }
}
