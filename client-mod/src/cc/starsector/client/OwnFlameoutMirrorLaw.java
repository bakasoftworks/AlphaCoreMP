package cc.starsector.client;

/**
 * The own ship's flameout START mirror, and the meter for a flameout only the client rolled.
 *
 * <p><b>Why.</b> A burning ship that rams flames out through the engine's own
 * {@code forceFlameout()}, on a plain random roll per collision.
 * The server rolls it and sends the result as the
 * per-engine disabled bits plus the controller code. The client applies the bits, but while the
 * local burn is still live the engine will not switch off the last lit engine (the per-engine
 * health tracker returns before the flip while the system is active and the glow is shifted), and
 * with a shifted glow the flameout threshold is 0.99, not 0.5.
 * So the local controller never flamed out: a measured flight read 859
 * disagreeing ticks, then a held server press and a late server burn.
 *
 * <p><b>The mirror.</b> On the wire code's edge from running (0) to flaming out (1) or flamed out
 * (2), the plugin makes that same engine call once: {@code forceFlameout()} arms a one-shot flag, the
 * next disabled-fraction read returns 1.0, and the controller enters FLAMING_OUT past both the
 * threshold and the re-flameout lockout. The no-argument
 * form keeps the engine's own "Flameout!" text.
 *
 * <p><b>Only the start, only an edge.</b> The END keeps riding the per-engine repair edges, which
 * follow the server's own repair clock (its random repair factor cannot be derived locally). The
 * forced entry skips the re-flameout lockout, so a LEVEL retry could flame the ship out again and
 * again: one call an edge, never a retry, never the end, never a replica (a replica derives its
 * flameout from the bits alone). An
 * edge needs a KNOWN previous code: {@link #UNKNOWN} (no carried frame yet this round) is never an
 * edge, so a round start or a join inside a server flameout forces nothing. The spawn settle window
 * suppresses the call (a fresh hull at the same wire id must not inherit a residual code) while the
 * memory still advances, so the window's end never fires a late flameout.
 *
 * <p><b>Local-only flameouts.</b> The predicted own body collides and rolls its own copy of the ram
 * draw, so the client can flame out where the server did not. That is COUNTED, never acted on (the
 * per-engine repair edges already bring the engines back): a local flameout that begins while the
 * wire reads 0 and ends with the wire at 0 on every carried frame of it. The wire turning non-zero
 * inside it means the client merely led the server's own flameout.
 *
 * <p>Pure and game-free (the {@link BurstCarryLaw} pattern), so the reel-free law rows drive the
 * arithmetic the plugin ships. Value domains: the wire's controller code is an unsigned byte with
 * 0 (running), 1 (flaming out), 2 (flamed out) in use; the local code is the same 0..2 read off the
 * local controller; the edge memory is a wire code or {@link #UNKNOWN} (-1).
 *
 */
public final class OwnFlameoutMirrorLaw {

    /** The edge memory before the round's first carried frame, and after an out-of-domain code. */
    public static final int UNKNOWN = -1;

    /** Local-only classifier: no local flameout open. */
    public static final int LOCAL_IDLE = 0;
    /** Local-only classifier: a local flameout open, the wire at 0 on every carried frame of it so far. */
    public static final int LOCAL_ONLY = 1;
    /** Local-only classifier: a local flameout open that the wire also showed (never counted). */
    public static final int LOCAL_SHARED = 2;

    private OwnFlameoutMirrorLaw() {
    }

    /**
     * True on exactly the carried frame where the plugin calls {@code forceFlameout()}: the previous
     * carried frame's wire code was 0 (running), this frame's is 1 or 2, the local controller still
     * reads running, and the spawn settle window is not open. {@code prevWireCode} {@link #UNKNOWN}
     * never makes an edge.
     */
    public static boolean force(int prevWireCode, int wireCode, boolean localFlamedOut, boolean settleActive) {
        return prevWireCode == 0 && (wireCode == 1 || wireCode == 2) && !localFlamedOut && !settleActive;
    }

    /**
     * The edge memory the NEXT carried frame reads: this frame's wire code, on every carried frame
     * (settle and meter mode included), or {@link #UNKNOWN} for a code outside 0..2. The plugin stores
     * it before it acts on {@link #force}, so a failure after the decision cannot repeat the call.
     */
    public static int nextPrev(int wireCode) {
        return wireCode >= 0 && wireCode <= 2 ? wireCode : UNKNOWN;
    }

    /**
     * True on the carried frame that closes a local-only flameout: the classifier was
     * {@link #LOCAL_ONLY}, the local controller reads running again and the wire reads 0.
     */
    public static boolean localOnlyEnds(int state, int localCode, int wireCode) {
        return state == LOCAL_ONLY && localCode == 0 && wireCode == 0;
    }

    /**
     * The classifier after this carried frame: a local flameout that begins with the wire at 0 opens
     * {@link #LOCAL_ONLY}, one that begins with the wire non-zero opens {@link #LOCAL_SHARED}, the
     * wire turning non-zero inside a {@code LOCAL_ONLY} one demotes it to {@code LOCAL_SHARED}, and
     * the local controller reading running closes either.
     */
    public static int localOnlyStep(int state, int localCode, int wireCode) {
        if (localCode == 0) {
            return LOCAL_IDLE;
        }
        if (state == LOCAL_IDLE) {
            return wireCode == 0 ? LOCAL_ONLY : LOCAL_SHARED;
        }
        if (state == LOCAL_ONLY && wireCode != 0) {
            return LOCAL_SHARED;
        }
        return state;
    }
}
