package cc.starsector.client;

/**
 * The own-system burst latch's CARRIED input: the {@code systemActive} value a fresh frame feeds
 * {@link BurstWindowLaw#advance(boolean, long, long)}, and which arms rest on the carry alone.
 *
 * <p><b>Why.</b> The latch advances only on frames that bring a fresh snapshot, but a short own
 * system reads {@code isActive()} true for exactly ONE engine frame (the Orion Device: charge-up /
 * active / charge-down 0 / 0.001 / 0, and the charge tracker spends one frame per state). At a
 * render rate above the served tick rate most frames bring no new snapshot, so an activation that
 * landed on a non-fresh frame was never sampled: the window never armed and STEP-16 re-based the
 * lunge the local engine really ran back onto the stale authoritative track. The plugin therefore
 * ORs the local read into a flag on every fed frame ({@code ownBurstActiveSinceFresh}) and the next
 * fresh frame consumes it here.
 *
 * <p><b>Lifetime: one own life.</b> The latch expiry is bounded in time (one tail past the last
 * active read); a boolean is not, so {@link #kept} drops it on any frame with no live own row.
 *
 * <p><b>The premise is unchanged.</b> Only the LOCAL engine's own system read arms the window,
 * never the server's wire edge: a wire arm would silence STEP-16 on a lunge the local ship refused
 * (flux, ammo), which is a masked fork. The 300-su snap hatch stays armed either way.
 *
 * <p>Pure and game-free, so the offline replay harness drives the exact arithmetic the plugin
 * ships (the {@link BurstWindowLaw} extraction pattern).
 *
 */
public final class BurstCarryLaw {

    private BurstCarryLaw() {
    }

    /**
     * The {@code systemActive} a fresh frame passes to the latch: the local read on that frame, OR
     * any local active read on a fed frame since the previous fresh one ({@code activeSinceFresh},
     * which already includes this frame's read, since the plugin sets the flag before it consumes).
     */
    public static boolean consumed(boolean activeNow, boolean activeSinceFresh) {
        return activeNow || activeSinceFresh;
    }

    /**
     * The carry a frame keeps: only a frame WITH a live own row (own hull bound, its id in the
     * roster, authoritative hull above zero) carries it on. The latch that consumes the carry runs
     * only on such frames, so without this a death with the system active left the flag set through
     * the whole death gap and the respawned hull's first fresh frame armed a full window it never
     * earned (STEP-16 suppressed, the escape frozen, the weak tether, for the whole tail).
     *
     */
    public static boolean kept(boolean activeSinceFresh, boolean ownLiveRow) {
        return activeSinceFresh && ownLiveRow;
    }

    /**
     * True when this fresh frame's arm rests ONLY on the carried flag: the local read is false on
     * the fresh frame itself, an earlier fed frame since the last fresh one read true, and the
     * window was not already live at {@code tickNow} (re-arming a live window is an extension, not
     * a new arm). The disclosure counter {@code own_burst_arm_carried} counts exactly these.
     * {@code tickNow} / {@code prevUntilTick} are the latch's sim-tick clock (signed;
     * {@code Long.MIN_VALUE} = never armed).
     */
    public static boolean carriedArm(boolean activeNow, boolean activeSinceFresh, long tickNow, long prevUntilTick) {
        return !activeNow && activeSinceFresh && !BurstWindowLaw.live(tickNow, prevUntilTick);
    }
}
