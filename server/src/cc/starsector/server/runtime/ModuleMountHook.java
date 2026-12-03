package cc.starsector.server.runtime;

import cc.starsector.server.bridge.ModuleMountRefused;
import cc.starsector.server.bridge.SeatRebind;

import java.io.IOException;
import java.util.function.Consumer;

/**
 * W2b E3: the serve loop's module-seat engine seam —
 * MOUNT-EXISTING (re-point a seat's fixed wire id at a live station weapon module, AI yielded)
 * and its voluntary-dismount reverse (AI restored, module lives on unpiloted). The ONE real hook
 * ({@code PilotIntentCombatServerMain.buildModuleMountHook}) fronts
 * {@code SeatRebind.mountStationModule}/{@code dismountStationModule}; contract fakes
 * bind none (a null hook keeps the arbiter un-armed — {@code /module} honestly replies
 * "unavailable"). A THROW is fatal (an engine re-key failure is never per-session — the
 * fly-in/wave-spawn law), with ONE exception: a {@link ModuleMountRefused} from {@link #mount} is a
 * LIVENESS refusal (the claimed slot's module died or left before the seat's fly-in), a stale
 * claim that {@link #mountOrStale} turns into a dead slot, the stale line and the hull fly-in.
 *
 * <p>Top-level rather than a {@code NPeerHooks} nested interface DELIBERATELY: the serve loop
 * file sits ~100 lines under its 5000-non-blank deferred-refactors trip, and the E4 drain budget
 * spends that headroom.
 */
public interface ModuleMountHook {

    /**
     * Mount {@code seatId} (fixed wire id {@code seatWireId}) onto the live module in engine
     * slot {@code slotId}, refusing unless it carries {@code expectedModuleVariantId} — the
     * census row's variant pin. Returns the deploy-recorded identity (stable id DIRECT — no
     * mint, so there is no ledger diff to dance around); the caller owns the registry re-key,
     * fire-lane resets, arbiter note and MMNT/RAPP fan. Throws {@link ModuleMountRefused}
     * (unchecked, unwrapped) when the slot's module is gone, before any engine mutation; every
     * other failure is the fatal {@code IOException}.
     */
    SeatRebind.ModuleMountResult mount(int seatId, long seatWireId, String slotId,
            String expectedModuleVariantId) throws IOException;

    /**
     * Voluntary dismount — restore the module's engine AI and vacate the seat's live-map entry.
     * Returns the module's stable id (the caller's registry re-key + MMNT fan key).
     */
    String dismount(int seatId, long seatWireId) throws IOException;

    /**
     * The serve loop's ONE call into {@link #mount}, where a
     * {@link ModuleMountRefused} becomes a STALE claim instead of a serve end. WHY: a claim is
     * taken at chat dispatch and consumed at the seat's next fly-in, and the arbiter learns a
     * slot is dead only when a MOUNTED seat's body leaves; an unseated module that died in
     * combat, or left with its base, still reads free, so its claim reaches the engine and the
     * engine refuses it.
     *
     * <p>On that refusal ONLY: the slot is deadened ({@link SeatRebindArbiter#noteSlotDead} —
     * later claims deny "destroyed", a pending one takes stale), ONE line is logged —
     * {@code npeer-serve module_claim_stale seat=<seatId> reason="mount_refused:<kind word>"
     * round=<round> tick=<tick>}, constant words and ints only, never the refusal's message (it
     * carries engine slot text) — and null is returned: the caller runs no re-key and flies the
     * seat's hull. Any other throw ({@code IOException}, any other unchecked) propagates
     * untouched and deadens nothing — it stays serve-fatal.
     *
     * <p>Static on this PUBLIC interface so contract rows reach it from the tests package with a
     * fake hook and a real arbiter ({@code ModuleSeatServeLane}, the caller, is package-private).
     *
     * @param seatId the claiming seat (&gt;= 1; seat 0 is an observer and never claims)
     * @param seatWireId the seat's fixed hull wire id (&gt; 0)
     * @param token the arbiter-granted census token — the slot deadened on a refusal
     * @param round the serve's round number (log only)
     * @param tick the fly-in sim tick (log only, &gt;= 0)
     * @param log the line sink ({@code System.out::println} on the serve)
     * @return the mount result, or null on a liveness refusal
     */
    static SeatRebind.ModuleMountResult mountOrStale(ModuleMountHook hook,
            SeatRebindArbiter moduleSeats, int seatId, long seatWireId, String token,
            String slotId, String expectedModuleVariantId, int round, long tick,
            Consumer<String> log) throws IOException {
        try {
            return hook.mount(seatId, seatWireId, slotId, expectedModuleVariantId);
        } catch (ModuleMountRefused refused) {
            moduleSeats.noteSlotDead(token);
            log.accept("npeer-serve module_claim_stale seat=" + seatId
                    + " reason=\"mount_refused:" + refused.kind().word() + "\""
                    + " round=" + round + " tick=" + tick);
            return null;
        }
    }
}
