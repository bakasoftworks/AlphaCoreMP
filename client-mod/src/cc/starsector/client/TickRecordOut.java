package cc.starsector.client;

/**
 * The one written interface from the render thread to a tick
 * record sink: one fixed-width int record per DELIVERED snapshot.
 *
 * <p>CONTRACT (the frame pays one boolean test and one copy): {@link #enabled} false = the caller
 * does not build the record at all. The caller builds each record into ONE array it reuses for every
 * snapshot, so nothing is allocated on the frame; {@link #offer} therefore copies {@code rec} before
 * it returns (the caller overwrites it at the next snapshot). offer never blocks, never takes a lock
 * and never throws on the frame; a full sink drops the record and counts the drop in its own
 * counter. No record width lives here: the field table belongs to the codec its encoder and decoder
 * share, so the two can never drift.
 *
 * <p>java.* only (no game type), so the game-free verifier keeps it.
 */
public interface TickRecordOut {

    /** The default sink: never enabled, and an offer is ignored. */
    TickRecordOut NOOP = new Noop();

    /** True when a record offered now would be kept; false = skip building it. */
    boolean enabled();

    /** Takes one record: copies {@code rec} before returning; never blocks, locks or throws. */
    void offer(int[] rec);

    /** The {@link #NOOP} implementation, a named final class (no lambda). */
    final class Noop implements TickRecordOut {

        private Noop() {
        }

        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public void offer(int[] rec) {
            // the default sink keeps nothing
        }
    }
}
