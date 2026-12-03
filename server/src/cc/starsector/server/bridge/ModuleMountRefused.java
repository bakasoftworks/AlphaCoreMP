package cc.starsector.server.bridge;

import java.util.Objects;

/**
 * A LIVENESS refusal of a station-module mount: the claimed
 * slot's body is gone — no live child module in the slot, a child not parented to this round's
 * station base, or a child the engine no longer counts alive.
 *
 * <p>WHY a type of its own: a {@code /module} claim is taken at chat dispatch and consumed at the
 * seat's next fly-in, and the claim table learns a slot is dead only when a MOUNTED seat's body
 * leaves. An UNSEATED module that dies in combat, or leaves with its base, still reads free, so
 * its claim reaches the engine and the engine refuses it here. That refusal is a STALE CLAIM,
 * never a serve end: the serve loop deadens the slot, prints its stale line and flies the seat's
 * hull. Every OTHER mount failure (no station round, a live-mapped wire id, a census/variant
 * disagreement, a reflective break) stays the fatal {@code RealEngineDemoRosterException} — an
 * engine re-key fault is never per-claim. Each refusal is raised BEFORE the mount's first engine
 * mutation, so a refused mount leaves nothing half-mounted.
 *
 * <p>The message keeps the engine-side detail (seat, slot id) for a debugger; it never rides a
 * log line — the caller logs only {@link Kind#word()}.
 */
public final class ModuleMountRefused extends RuntimeException {

    /** Which liveness check refused; {@link #word()} is the bounded, constant log token. */
    public enum Kind {
        /** No live child module carries the claimed slot id. */
        NO_CHILD("no_child"),
        /** The slot's child is not parented to this round's station base. */
        NOT_PARENTED("not_parented"),
        /** The slot's child is no longer engine-alive. */
        NOT_ALIVE("not_alive");

        private final String word;

        Kind(String word) {
            this.word = word;
        }

        public String word() {
            return word;
        }
    }

    private final Kind kind;

    public ModuleMountRefused(Kind kind, String message) {
        super(message);
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    public Kind kind() {
        return kind;
    }
}
