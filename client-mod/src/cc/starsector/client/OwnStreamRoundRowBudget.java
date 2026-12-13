package cc.starsector.client;

import java.util.function.LongSupplier;

/**
 * The round row's own budget: a token bucket in chars on a clock the caller hands in.
 * WHY its own: one row per round at a gun's rate of fire is the densest row family the kit writes, and it must
 * neither starve the shared log gate's other rows nor be starved by them. A row is charged its exact length
 * BEFORE the shared gate; one that does not fit is refused and counted, never queued. While rows are refused,
 * {@link #censusOwed()} hands out the count since the last census at most once a second. Render thread only.
 *
 * <p>WHY a file of its own: {@link OwnAutofireStreamLane} is long and
 * is read in slices, while this budget holds none of that class's state and reads whole on its own.
 *
 */
final class OwnStreamRoundRowBudget {
    private static final long NANOS_PER_SEC = 1_000_000_000L;

    private final LongSupplier nanoClock;
    private final long charsPerSec;
    private final long depthChars;
    private long tokens;
    private long lastNanos;
    private boolean primed;
    private long dropped;
    private long droppedAtCensus;
    private long censusNanos;
    private boolean censusPrimed;

    /**
     * @param nanoClock   a monotonic nanosecond clock
     * @param charsPerSec the refill, chars a second ({@code > 0}; 0 or less never refills)
     * @param depthChars  the bucket's depth, chars ({@code 0..Integer.MAX_VALUE}); it starts full
     */
    OwnStreamRoundRowBudget(LongSupplier nanoClock, long charsPerSec, long depthChars) {
        this.nanoClock = nanoClock;
        this.charsPerSec = charsPerSec;
        this.depthChars = Math.max(0L, Math.min(depthChars, Integer.MAX_VALUE));
        this.tokens = this.depthChars;
    }

    /** Charges one row of {@code chars}. False = refused and counted (nothing is charged). */
    boolean admit(int chars) {
        refill(nanoClock.getAsLong());
        if (chars >= 0 && chars <= tokens) {
            tokens -= chars;
            return true;
        }
        dropped++;
        return false;
    }

    private void refill(long now) {
        if (!primed) {
            primed = true;
            lastNanos = now;
            return;
        }
        long elapsed = now - lastNanos;
        if (elapsed <= 0L || charsPerSec <= 0L) {
            return; // a clock that stood still or stepped back refills nothing
        }
        if (elapsed >= depthChars * NANOS_PER_SEC / charsPerSec) {
            tokens = depthChars; // long enough to fill it from empty
            lastNanos = now;
            return;
        }
        long add = elapsed * charsPerSec / NANOS_PER_SEC;
        if (add > 0L) {
            tokens = Math.min(depthChars, tokens + add);
            lastNanos += add * NANOS_PER_SEC / charsPerSec; // the part of a char not yet earned stays owed
        }
    }

    /** The rows refused since the last census, handed out at most once a second; 0 = no census row now. */
    long censusOwed() {
        long owed = dropped - droppedAtCensus;
        if (owed <= 0L) {
            return 0L;
        }
        long now = nanoClock.getAsLong();
        long since = now - censusNanos;
        if (censusPrimed && since >= 0L && since < NANOS_PER_SEC) {
            return 0L;
        }
        censusPrimed = true;
        censusNanos = now;
        droppedAtCensus = dropped;
        return owed;
    }

    /** Rows refused so far ({@code >= 0}, cumulative). */
    long dropped() {
        return dropped;
    }
}
