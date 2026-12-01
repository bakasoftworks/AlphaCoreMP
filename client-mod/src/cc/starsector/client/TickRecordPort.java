package cc.starsector.client;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The one seam between the tick-record wiring and its sink. Four threads meet here
 * and nowhere else: the render thread (the per-frame sample, the per-snapshot record, the reconcile's write
 * bookings), the net writer (one send-ring store per UP), the net reader (one tick-ring store per SNAP
 * datagram) and the sink's daemon (the clock's accumulator and its counters).
 *
 * <p>INVARIANT (off costs one read and one branch): {@link #out} is {@link TickRecordOut#NOOP} until a sink
 * installs itself, and {@link #clock} and {@link #ring} are null whenever the recorder is off for the
 * current admit. Nothing here allocates, locks, logs or waits.
 *
 * <p>java.* only (no game type).
 */
public final class TickRecordPort {

    /** The sink: installed once at application load, {@link TickRecordOut#NOOP} until then. */
    public static volatile TickRecordOut out = TickRecordOut.NOOP;

    /**
     * The echo clock, or null = the recorder is off for this admit. Published at bind, fully built. Every
     * reader copies it into a local first: the net writer ({@code recordSend}), the net reader
     * ({@code recordSnap}), the render thread ({@code pair}) and the sink's daemon ({@code add},
     * {@code summarize}, {@code clear}, the counters).
     */
    public static volatile InputEchoClock clock;

    /**
     * The own-state ring, or null = off. RENDER THREAD ONLY, a plain field on purpose: the ring's arrays
     * have one writer and one reader, both the render thread, and a volatile here would promise a
     * cross-thread reader that must not exist.
     */
    static OwnStateRing ring;

    /** The sink's cumulative refused records (a full hand-off, the rate cap): the sink writes, the record reads. */
    public static volatile long sinkDrops;

    /** Nanos of the frame sample's first execution; 0 = not measured yet. */
    public static volatile long sampleFirstNanos;
    /** Nanos of one warm frame sample (its 1024th execution); 0 = not measured yet. */
    public static volatile long sampleWarmNanos;
    /** Nanos of the record build's first execution; 0 = not measured yet. */
    public static volatile long recordFirstNanos;
    /** Nanos of one warm record build (its 1024th execution); 0 = not measured yet. */
    public static volatile long recordWarmNanos;

    /**
     * The record builder's three cumulative counters (values that did not fit their slot, valid pairs whose
     * matched frame was gone, refused fills), then the delivered snapshots that built no record (no own hull on
     * the wire, or no sample that frame) and the record builds that threw. The render thread publishes each
     * when it moves; the sink's daemon prints them on the drops row.
     */
    public static volatile long buildSaturations;
    public static volatile long buildMatchedMisses;
    public static volatile long buildRefused;
    public static volatile long recordSkips;
    public static volatile long recordFaults;

    private static final AtomicLong GENERATION = new AtomicLong();

    private TickRecordPort() {
    }

    /** The next generation, from 1: one per admitted core, so nothing pairs across a re-admit. */
    public static long nextGeneration() {
        return GENERATION.incrementAndGet();
    }

    /**
     * Render thread: books one velocity write under a velocity law id of {@link OwnStateRing}
     * ({@code dvx}, {@code dvy} = what the write changed, new minus old); a no-op while off.
     */
    static void bookVelocity(int lawId, float dvx, float dvy) {
        OwnStateRing r = ring;
        if (r != null) {
            r.bookVelocity(lawId, dvx, dvy);
        }
    }

    /** Render thread: counts one write under a count-only law id of {@link OwnStateRing}; a no-op while off. */
    static void bookCount(int lawId) {
        OwnStateRing r = ring;
        if (r != null) {
            r.bookCount(lawId);
        }
    }

    /**
     * Render thread: loads a count-only law id's total from a counter its writer already keeps (read,
     * never duplicated); a no-op while off.
     */
    static void loadCount(int lawId, long total) {
        OwnStateRing r = ring;
        if (r != null) {
            r.loadCount(lawId, total);
        }
    }
}
