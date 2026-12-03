package cc.starsector.server.runtime;

import cc.starsector.server.bridge.ModuleMountRefused;
import cc.starsector.server.bridge.SeatRebind;
import cc.starsector.server.match.MatchDescriptors;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * W2b E3: the serve loop's module-seat engine seam —
 * MOUNT-EXISTING (re-point a seat's fixed wire id at a live station weapon module, AI yielded)
 * and its voluntary-dismount reverse (AI restored, module lives on unpiloted). The ONE real hook
 * ({@code PilotIntentCombatServerMain.buildModuleMountHook}) fronts
 * {@code SeatRebind.mountStationModule}/{@code dismountStationModule}; contract fakes
 * bind none (a null hook keeps the arbiter un-armed — {@code /module} honestly replies
 * "unavailable"). A THROW is fatal (an engine re-key failure is never per-session — the
 * fly-in/wave-spawn law), with ONE exception: a {@link ModuleMountRefused} from {@link #mount} (the
 * claimed slot's module died or left before the seat's fly-in, or carries another variant than the
 * census row) is a stale claim that {@link #mountOrStale} turns into a dead slot, the stale line
 * and the hull fly-in.
 *
 * <p>Also the home of the module-DEATH seam's two pure statics ({@link #mintModuleTokens} at the
 * round mint, {@link #noteModuleDespawn} in the despawn pass), public for the same reason as
 * {@link #mountOrStale}: contract rows drive them from the tests package.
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
     * (unchecked, unwrapped) when the slot's module is gone or carries another variant than the
     * census row, before any engine mutation; every other failure is the fatal {@code IOException}.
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
     * taken at chat dispatch and consumed at the seat's next fly-in. The despawn pass deadens a
     * slot at its module's death ({@link #noteModuleDespawn}), yet a claim can still reach the
     * engine on a slot the arbiter reads live (a station walk that came back empty at the round
     * mint, a module a mod swapped for another variant), and the engine refuses it.
     *
     * <p>On that refusal ONLY: the slot is deadened ({@link SeatRebindArbiter#noteSlotDead} —
     * later claims deny "destroyed", a pending one takes stale), ONE line is logged —
     * {@code npeer-serve module_claim_stale seat=<seatId> reason="mount_refused:<kind word>"
     * round=<round> tick=<tick>}, constant words and ints only, never the refusal's message (it
     * carries engine slot text) — the claimant is told ONE chat line through {@code notice},
     * {@code module <token> unavailable - normal respawn} (never "destroyed": a refusal can be a
     * living module a mod swapped for another variant) — and
     * null is returned: the caller runs no re-key and flies the seat's hull. A granted mount
     * logs and tells nothing. Any other throw ({@code IOException}, any other unchecked) propagates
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
     * @param claimantSessionId the claimant's seat-tenure id: the door session that began its hold
     *        of the seat ({@link SeatRebindArbiter.ClaimTake#claimantSessionId}; 0 = an unbound
     *        fixture claim)
     * @param notice the claimant's chat sink (the door's seat notice on the serve), its own
     *        sink: never the log sink; addressed HERE with {@code seatId} + the claimant session
     * @return the mount result, or null on a refusal
     */
    static SeatRebind.ModuleMountResult mountOrStale(ModuleMountHook hook,
            SeatRebindArbiter moduleSeats, int seatId, long seatWireId, String token,
            String slotId, String expectedModuleVariantId, int round, long tick,
            Consumer<String> log, long claimantSessionId, ClaimantNotice notice)
            throws IOException {
        try {
            return hook.mount(seatId, seatWireId, slotId, expectedModuleVariantId);
        } catch (ModuleMountRefused refused) {
            moduleSeats.noteSlotDead(token);
            log.accept("npeer-serve module_claim_stale seat=" + seatId
                    + " reason=\"mount_refused:" + refused.kind().word() + "\""
                    + " round=" + round + " tick=" + tick);
            notice.send(seatId, claimantSessionId,
                    "module " + token + " unavailable - normal respawn");
            return null;
        }
    }

    /**
     * The fly-in claim consume's ARBITER-stale arm: a take
     * the arbiter's re-check already found stale (its slot is dead, or another seat mounted it)
     * logs ONE row and tells the claimant ONE chat line, and the caller flies the hull. WHY the
     * line: a stale claimant used to fly a hull with no word. The row prints the take's log
     * reason, {@code npeer-serve module_claim_stale seat=<seatId> reason="<log reason>"
     * round=<round> tick=<tick>} (census token, constants, the other seat's int id), never its
     * chat reason, which can carry a player-chosen seat name inside the row's quotes; the line
     * IS the chat reason (chat to a player, as the module listing already relays seat labels).
     * Static on this public interface for the same reason as {@link #mountOrStale}.
     *
     * @param take the consumed claim (non-null; a grant carries no stale reason)
     * @param seatId the claimant seat (&gt;= 1)
     * @param round the serve's round number (log only)
     * @param tick the fly-in sim tick (log only, &gt;= 0)
     * @param log the line sink ({@code System.out::println} on the serve)
     * @param notice the claimant's chat sink, its own sink: never the log sink; addressed HERE
     *        with {@code seatId} + the take's claimant session
     * @return true when the take was stale (logged and told); false = a grant, nothing done
     */
    static boolean tellStaleTake(SeatRebindArbiter.ClaimTake take, int seatId, int round,
            long tick, Consumer<String> log, ClaimantNotice notice) {
        if (take.staleReason() == null) {
            return false;
        }
        log.accept("npeer-serve module_claim_stale seat=" + seatId
                + " reason=\"" + take.logReason() + "\""
                + " round=" + round + " tick=" + tick);
        notice.send(seatId, take.claimantSessionId(), take.staleReason());
        return true;
    }

    /**
     * The claimant's chat sink (the module-claim): one line
     * to the claimant, on the seat it claimed from: the live session holding the seat tenure the
     * claim recorded, the one that typed it or its same-key reconnect. The serve passes the
     * door's {@code PilotIntentDatagramServer#sendSeatNotice} by method reference. WHY an
     * interface and not a {@code Consumer<String>}: the seat and the session are chosen inside
     * the rowed statics above, never by a lambda at the call site (the first cut's lambda
     * addressed the seat alone, so a stranger on a just-vacated seat could be told the leaver's
     * line, and no row drove it). Never throws.
     */
    @FunctionalInterface
    interface ClaimantNotice {
        /** @return true when the line was handed to the claimant's session */
        boolean send(int seatId, long claimantSessionId, String line);
    }

    /**
     * The round mint's half of the module-death seam: the
     * census token of each census slot's live module, keyed by the module's STABLE id. WHY: the
     * arbiter used to learn a slot was dead only at a refused mount, so an unseated module that
     * died kept listing "(free)"; the despawn pass now resolves a non-seat despawn through this
     * map ({@link #noteModuleDespawn}) and tells the arbiter at the death tick. Stable-keyed,
     * never wire-keyed: a mount retires the module's own wire id, and that id leaving the roster
     * is no death.
     *
     * <p>A census slot the walk found NO module in is deadened here (it lists destroyed from the
     * round's start and a claim on it is denied), with one row
     * {@code npeer-serve module_slot_dead token=<token> wire_id=0 round=<round> tick=<tick>} (wire
     * id 0 = no body). A slot two modules share keeps the FIRST the walk lists, the child the
     * mount takes, and is not deadened. An EMPTY walk deadens nothing: it cannot tell a station
     * that is not deployed from one whose every slot drifted, and a claim on either still ends at
     * the mount's refusal ({@link #mountOrStale}). Pure (no engine): the caller hands it the walk.
     *
     * @param census the station's module-seat census, census order (at most 6 rows)
     * @param walk the live station walk ({@link TransferRekeyHook#stationModuleCensus}) in the
     *        engine's child order; empty = nothing known
     * @param moduleSeats the round's arbiter, minted from the same census
     * @param round the serve's round number (log only)
     * @param tick the serve's last sim tick at the mint (log only)
     * @param log the line sink ({@code System.out::println} on the serve)
     * @return module stable id to census token, unmodifiable, at most one entry a census slot
     */
    static Map<String, String> mintModuleTokens(List<MatchDescriptors.ModuleSeat> census,
            List<SeatRebind.StationModuleCensusRow> walk, SeatRebindArbiter moduleSeats,
            int round, long tick, Consumer<String> log) {
        if (walk.isEmpty()) {
            return Map.of();
        }
        Map<String, String> tokenByStable = new HashMap<>();
        for (MatchDescriptors.ModuleSeat seat : census) {
            String stableId = null;
            for (SeatRebind.StationModuleCensusRow row : walk) {
                if (seat.slotId().equals(row.slotId())) {
                    stableId = row.stableId();
                    break;
                }
            }
            if (stableId != null) {
                tokenByStable.put(stableId, seat.token());
            } else {
                moduleSeats.noteSlotDead(seat.token());
                log.accept(slotDeadRow(seat.token(), 0L, round, tick));
            }
        }
        return Map.copyOf(tokenByStable);
    }

    /**
     * The despawn pass's half (sim thread, a despawn no seat
     * owns): when {@code despawnWireId} is, AT THIS DESPAWN, the registry's wire id of a module in
     * {@code tokenByStable}, the module's slot is deadened ({@link SeatRebindArbiter#noteSlotDead}:
     * it lists destroyed, a claim on it is denied, a pending one takes stale) and ONE row is
     * logged, {@code npeer-serve module_slot_dead token=<token> wire_id=<despawnWireId>
     * round=<round> tick=<tick>}, a census token and ints only; any other id deadens and logs
     * nothing. Resolved through the registry at the despawn, never a wire id kept from the mint:
     * after a mount the module's stable id resolves to its seat's wire id (a seat despawn, which
     * the seat branch handles), after a dismount to its fresh id. Cost: one registry lookup a map
     * entry (6 at most), no engine read.
     *
     * @param tokenByStable the round's map ({@link #mintModuleTokens}); empty = nothing to tell
     * @param registry the serve's stable-id registry (current wire ids)
     * @param moduleSeats the round's arbiter
     * @param despawnWireId the despawned entity's wire id (&gt; 0)
     * @param round the serve's round number (log only)
     * @param tick the despawn's sim tick (log only, &gt;= 0)
     * @param log the line sink ({@code System.out::println} on the serve)
     * @return the deadened census token, or null when the id is no mapped module's
     */
    static String noteModuleDespawn(Map<String, String> tokenByStable,
            ShipNetworkIdRegistry registry, SeatRebindArbiter moduleSeats, long despawnWireId,
            int round, long tick, Consumer<String> log) {
        for (Map.Entry<String, String> entry : tokenByStable.entrySet()) {
            Long wireId = registry.networkIdForOrNull(entry.getKey());
            if (wireId != null && wireId == despawnWireId) {
                moduleSeats.noteSlotDead(entry.getValue());
                log.accept(slotDeadRow(entry.getValue(), despawnWireId, round, tick));
                return entry.getValue();
            }
        }
        return null;
    }

    /** The module-death row: a census token (our constant) and ints only. */
    private static String slotDeadRow(String token, long wireId, int round, long tick) {
        return "npeer-serve module_slot_dead token=" + token + " wire_id=" + wireId
                + " round=" + round + " tick=" + tick;
    }
}
