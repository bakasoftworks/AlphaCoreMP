package cc.starsector.server.runtime;

import cc.starsector.server.bridge.EngineCombatBinding;
import cc.starsector.server.bridge.SeatRebind;
import cc.starsector.server.match.MatchDescriptors;
import cc.starsector.server.match.MatchSeatAuthority;
import cc.starsector.server.match.WaveSchedule;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The serve loop's module-seat drain
 * family — voluntary-dismount execution and the fly-in drain's pre-mint MOUNT-EXISTING branch
 * (the TRUE-vacate consume moved to {@link CommandTransferServeLane})
 * — extracted own-file when the landing fired the
 * {@code PersistentPilotIntentCombatServer} 5000-nb whole-class trip (deferred-refactors PPICS
 * row; the {@code ServeBootWarm} precedent: extract the actual growth). One lane object per
 * ROUND (every field is round- or serve-scoped there), so the serve loop keeps thin call sites:
 * {@link #drainVacatesAndDismounts} pre-advance beside the (c) seat drain, {@link #tryMountClaim}
 * at the top of each fly-in, {@link #mintModuleDeathMap} at the round mint and
 * {@link #noteNonSeatDespawn} in the despawn pass. The arbitration LAW lives in
 * {@link SeatRebindArbiter}; the engine
 * verbs live in {@code SeatRebind} behind {@link ModuleMountHook}; this class is the
 * decided ORDERING of existing seams and the W3 rebind's future extension point.
 *
 * <p>Constructed only when the serve armed the arbiter ({@code stationRowPresent} and a bound
 * mount hook), so {@code moduleSeats}/{@code mountHook} are never null here. A mount/dismount
 * THROW is serve-fatal by design (an engine re-key failure is never per-session — the
 * fly-in/wave-spawn law). The one exception is a mount's refusal (the claimed slot's module is
 * gone, or carries another variant than the census row): {@link ModuleMountHook#mountOrStale} turns it into a stale claim — the slot
 * deadened, the LOUD stale line, the hull fly-in.
 */
final class ModuleSeatServeLane {

    private final SeatRebindArbiter moduleSeats;
    private final ModuleMountHook mountHook;
    private final PilotIntentDatagramServer door;
    private final MatchSeatAuthority authority;
    /** seatId → the seat's FIXED wire id (the drains run with no session/fly-in result in hand). */
    private final Map<Integer, Long> seatWireIdBySeatId;
    /** Nullable — shapes without a wave schedule. */
    private final WaveSchedule waveSchedule;
    private final EngineCombatBinding binding;
    private final PersistentPilotIntentCombatServer.PilotIntentStep pilotStep;
    private final GameplayEdgeEventDetector fireLaneDischargeDetector;
    private final AutofireTargetLane afTargetLane;
    private final ShipNetworkIdRegistry stableIdRegistry;
    private final Map<Integer, SeatAnnounceTracker.SeatAnnounce> lastAnnouncedVariantBySeat;
    private final List<byte[]> roundRosterAppendFrames;
    private final int round;
    /** The DEPLOYED station variant id — the per-family census key. */
    private final String stationVariantId;
    /** Module stable id → census token (at most 6), set once a round by {@link #mintModuleDeathMap}. */
    private Map<String, String> moduleTokenByStable = Map.of();

    ModuleSeatServeLane(SeatRebindArbiter moduleSeats, ModuleMountHook mountHook,
            PilotIntentDatagramServer door, MatchSeatAuthority authority,
            Map<Integer, Long> seatWireIdBySeatId, WaveSchedule waveSchedule,
            EngineCombatBinding binding,
            PersistentPilotIntentCombatServer.PilotIntentStep pilotStep,
            GameplayEdgeEventDetector fireLaneDischargeDetector, AutofireTargetLane afTargetLane,
            ShipNetworkIdRegistry stableIdRegistry,
            Map<Integer, SeatAnnounceTracker.SeatAnnounce> lastAnnouncedVariantBySeat,
            List<byte[]> roundRosterAppendFrames, int round, String stationVariantId) {
        this.moduleSeats = moduleSeats;
        this.mountHook = mountHook;
        this.door = door;
        this.authority = authority;
        this.seatWireIdBySeatId = seatWireIdBySeatId;
        this.waveSchedule = waveSchedule;
        this.binding = binding;
        this.pilotStep = pilotStep;
        this.fireLaneDischargeDetector = fireLaneDischargeDetector;
        this.afTargetLane = afTargetLane;
        this.stableIdRegistry = stableIdRegistry;
        this.lastAnnouncedVariantBySeat = lastAnnouncedVariantBySeat;
        this.roundRosterAppendFrames = roundRosterAppendFrames;
        this.round = round;
        this.stationVariantId = stationVariantId;
    }

    /**
     * The round mint's module-death map: ONE live station
     * walk a round ({@code censusHook}'s census, the walk the transfer census runs), called after
     * the arbiter's round reset and the station redeploy; a census slot with no module is
     * deadened here ({@link ModuleMountHook#mintModuleTokens}). A null hook (contract fakes)
     * walks nothing and keeps the map empty: a module's death then reads only at a refused mount.
     * A reflective failure throws like the transfer census's own walk (wiring, never a race).
     */
    void mintModuleDeathMap(TransferRekeyHook censusHook, long tick) throws IOException {
        if (censusHook == null) {
            return;
        }
        List<MatchDescriptors.ModuleSeat> census =
                MatchDescriptors.moduleSeatCensus(stationVariantId);
        List<String> slotIds = new ArrayList<>(census.size());
        for (MatchDescriptors.ModuleSeat seat : census) {
            slotIds.add(seat.slotId());
        }
        moduleTokenByStable = ModuleMountHook.mintModuleTokens(census,
                censusHook.stationModuleCensus(slotIds), moduleSeats, round, tick,
                System.out::println);
    }

    /**
     * The despawn pass's no-seat branch (sim thread): a
     * despawned id that is a mapped module's CURRENT wire id deadens its slot at the death tick
     * ({@link ModuleMountHook#noteModuleDespawn}). Per call: at most 6 registry lookups, no
     * engine read; it runs once a despawn no seat owns, never per tick.
     */
    void noteNonSeatDespawn(long despawnWireId, long tick) {
        ModuleMountHook.noteModuleDespawn(moduleTokenByStable, stableIdRegistry, moduleSeats,
                despawnWireId, round, tick, System.out::println);
    }

    /**
     * Pre-advance beside the (c) seat drain — voluntary dismounts execute: AI restore +
     * reverse re-key (fresh above-band id) + mount-loss DEPARTED, no kill — hull respawn then
     * follows the normal policy. The TRUE-seat-vacate consume that used to lead this drain
     * MOVED to {@link CommandTransferServeLane#pump} (the arbiter mints on
     * every serve, so vacate footprints must drain fortress or not); that lane pumps FIRST, so
     * a vacated MOUNTED seat's dismount deposit is already queued when this drain runs.
     * Returns the dismount count — a nonzero drain re-shapes the W3 transfer census
     * (it sets the census dirty mark).
     */
    int drainVacatesAndDismounts(long tick) throws IOException {
        int dismounts = 0;
        for (int seatId : moduleSeats.takeAllDismountRequests()) {
            dismounts++;
            long wireId = seatWireIdBySeatId.get(seatId);
            String token = moduleSeats.mountedTokenOrNull(seatId);
            String moduleStable = mountHook.dismount(seatId, wireId);
            stableIdRegistry.releaseForRebind(moduleStable);
            long freshModuleId = stableIdRegistry.networkIdFor(moduleStable);
            // The ECHO-arming loss record — this tick's despawn pass will see the
            // seat's wire id leave the roster (the re-key above) and must skip its seat block,
            // not re-record a loss the drain already recorded (doing so crashed a run).
            authority.recordVoluntaryDismount(seatId, tick);
            moduleSeats.noteDismounted(seatId);
            // The despawn twin's fire-lane hygiene (decl FIFO + staged frame) — the seat id has
            // no body until its next fly-in.
            // Keyed by the seat's FIXED wire id
            // (applyStateByShipId), never the seat id.
            int flushedDecls = pilotStep.flushDeclarationsOnHullLoss(wireId);
            pilotStep.clearStagedIntentOnHullLoss(wireId);
            binding.onSeatHullLeft(wireId); // the follow leaves the module recorded at the take (re-keyed above)
            fanModuleMountHandover(seatId, wireId, freshModuleId,
                    censusRowFor(token, stationVariantId).slotId(), false);
            System.out.println("npeer-serve module_dismount seat=" + seatId
                    + " wire_id=" + wireId + " token=" + token
                    + " stable_id=" + moduleStable + " fresh_module_id=" + freshModuleId
                    + " flushed_decls=" + flushedDecls
                    + " round=" + round + " tick=" + tick);
        }
        return dismounts;
    }

    /**
     * The fly-in drain's pre-mint claim consume: returns true when a valid claim
     * MOUNT-EXISTING replaced the hull deploy (the caller skips its mint path); a stale claim —
     * the arbiter's re-check, or the engine refusing a slot whose module is gone — prints LOUD
     * and returns false: hull fly-in fallback, never silent.
     */
    boolean tryMountClaim(int seatId, long tick) throws IOException {
        SeatRebindArbiter.ClaimTake take = moduleSeats.takeClaim(seatId);
        if (take == null) {
            return false;
        }
        // BOTH stale paths tell the claimant one chat line
        // through the door's seat notice (it never throws and counts its own drops, so its
        // boolean is unused). Sim thread, after takeClaim returned: the arbiter's monitor is
        // never held across the send. A granted mount tells nothing.
        // The line goes to the claimant's seat tenure (the take carries its id): the
        // session that typed the claim, or that player's session after a reconnect, never another
        // occupant of the seat; the statics address it.
        ModuleMountHook.ClaimantNotice notice = door::sendSeatNotice;
        if (ModuleMountHook.tellStaleTake(take, seatId, round, tick, System.out::println,
                notice)) {
            return false;
        }
        MatchDescriptors.ModuleSeat seatRow = censusRowFor(take.token(), stationVariantId);
        long wireId = seatWireIdBySeatId.get(seatId);
        // An engine refusal of a slot whose module is gone
        // returns null (the seam deadened the slot and printed the stale line) BEFORE any re-key;
        // the hull fly-in follows.
        SeatRebind.ModuleMountResult mount = ModuleMountHook.mountOrStale(mountHook, moduleSeats,
                seatId, wireId, take.token(), seatRow.slotId(), seatRow.moduleVariantId(), round,
                tick, System.out::println, take.claimantSessionId(), notice);
        if (mount == null) {
            return false;
        }
        // Re-key: the module's above-band first-seen id retires; the module now IS the
        // seat's fixed wire id. Then the fly-in family's fire resets on that id — the corpse's
        // baselines/mask must never survive onto the module body.
        long moduleOldId = stableIdRegistry.releaseForRebind(mount.stableId());
        stableIdRegistry.internReservedMount(mount.stableId(), wireId);
        int gpeeReset = fireLaneDischargeDetector.resetShipBaselines(wireId);
        int autofireOff = binding.onSeatHullTaken(wireId).autofireOff();
        authority.recordMountEstablished(seatId);
        moduleSeats.noteMounted(seatId, take.token());
        if (waveSchedule != null) {
            waveSchedule.armTimer(tick);
        }
        fanModuleMountHandover(seatId, wireId, moduleOldId, seatRow.slotId(), true);
        System.out.println("npeer-serve module_mount seat=" + seatId
                + " wire_id=" + wireId + " slot=" + seatRow.slotId()
                + " token=" + take.token() + " stable_id=" + mount.stableId()
                + " old_module_id=" + moduleOldId + " gpee_reset=" + gpeeReset
                + " autofire_off=" + autofireOff + " round=" + round + " tick=" + tick);
        // The mount IS a cross-variant refield (hull → module variant): the RAPP re-point fan +
        // the staleness family key off it.
        if (SeatAnnounceTracker.announceSeatVariantIfRepointed(door, seatId,
                new PersistentPilotIntentCombatServer.NPeerHooks.FlyInResult(wireId,
                        mount.stableId(), mount.variantId(), mount.descriptorVariantId(),
                        mount.side(), mount.shipName(), mount.crPerMille()),
                lastAnnouncedVariantBySeat, roundRosterAppendFrames)) {
            pilotStep.fireClassLane().latchMaskStalenessGate(wireId, tick, seatId);
            pilotStep.fireClassLane().rebindFireClassResolverAtRepoint(wireId, tick, seatId);
            afTargetLane.resetShip(wireId);
        }
        return true;
    }

    /**
     * W2b leg 2: the MMNT module-mount handover fan. Call sites honor the decided
     * ordering — MMNT before the RAPP re-point row (single-writer CTRL FIFO, sheet
     * build-verify (d)) — and pass the frame's decided fields: {@code otherWireId} = the
     * module's retiring above-band id at a mount ({@code mount}=true, kind 1), its fresh
     * above-band id at a dismount (kind 2). {@code slotId} is the ENGINE slot id verbatim
     * ({@code "WS 013"}) — the client's cluster census keys slots by engine slot id, so that
     * is the only vocabulary that resolves there; the friendly chat token ({@code citadel})
     * never rides the wire (the first live test failed on exactly that
     * mismatch: friendly tokens fanned, client parked both frames forever). An encode failure
     * is serve-fatal like the mount verbs (server-authored constants only ride this frame —
     * never wire input).
     */
    private void fanModuleMountHandover(int seatId, long seatWireId, long otherWireId,
            String slotId, boolean mount) throws IOException {
        int kind = mount ? ModuleMountFrameCodec.KIND_MOUNT : ModuleMountFrameCodec.KIND_DISMOUNT;
        byte[] frame = ModuleMountFrameCodec.encode(new ModuleMountFrameCodec.MountHandover(
                seatWireId, otherWireId, kind, slotId));
        door.fanModuleMount(frame, kind);
    }

    /** Census row for an arbiter-granted token; a non-census grant broke the census law.
     * Package-private (F-B): the transfer lane's module-SOURCE commit resolves the
     * mounted token's slot id through the same census law. Keyed by the
     * DEPLOYED station variant id (the arbiter's grant vocabulary was minted from the same
     * id, so token→row stays a bijection per serve). */
    static MatchDescriptors.ModuleSeat censusRowFor(String token, String stationVariantId) {
        for (MatchDescriptors.ModuleSeat row : MatchDescriptors.moduleSeatCensus(stationVariantId)) {
            if (row.token().equals(token)) {
                return row;
            }
        }
        throw new IllegalStateException("arbiter granted non-census token " + token
                + " (census law broken)");
    }

    /**
     * W2b leg 2: late-joiner MMNT catch-up — one kind-1 frame per currently MOUNTED
     * seat, sent to the newcomer BEFORE the round's RAPP catch-up replay (the live-fan order
     * law must hold on replay too: the client's mounted-table guard has to be warm when the
     * seat's RAPP row arrives). {@code moduleOldWireId=0} sentinel by design — the module's
     * retiring id was released at mount and is gone; the client resolves the body by ENGINE
     * slot id, old-id is stale-map cleanup only.
     */
    void replayMountsToSession(PilotIntentDatagramServer.PeerSession session) throws IOException {
        int replayed = 0;
        for (Map.Entry<Integer, Long> seat : seatWireIdBySeatId.entrySet()) {
            String token = moduleSeats.mountedTokenOrNull(seat.getKey());
            if (token == null) {
                continue;
            }
            byte[] frame = ModuleMountFrameCodec.encode(new ModuleMountFrameCodec.MountHandover(
                    seat.getValue(), 0L, ModuleMountFrameCodec.KIND_MOUNT,
                    censusRowFor(token, stationVariantId).slotId()));
            door.sendCtrlToSession(session, frame);
            replayed++;
        }
        if (replayed > 0) {
            System.out.println("npeer-serve module_mount_catchup session=" + session.sessionId()
                    + " mounts=" + replayed + " round=" + round);
        }
    }
}
