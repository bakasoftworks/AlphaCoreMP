package cc.starsector.client;

import static cc.starsector.client.PredictReconcileCombatPlugin.MOUNT_REKEY_POSE_HOLD_TICKS;
import static cc.starsector.client.PredictReconcileCombatPlugin.replicaFlyinBurn;

import cc.starsector.client.PredictReconcileCombatPlugin.RemoteEntity;
import cc.starsector.client.net.ServerEntityPose;
import cc.starsector.client.net.ServerSnapshotFrame;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import java.util.Collections;
import java.util.Set;
import org.lwjgl.util.vector.Vector2f;

/**
 * The spawn-on-sight lane: the per-frame walk that gives every wire entity its local body the FIRST
 * frame its pose appears ({@link #spawnRemoteEntities}), the descriptor variant it spawns as, the
 * replica crew law ({@link #replicaCrew}) and the two member-first mints the walk calls, the SHIP mint
 * ({@link #spawnReplicaMemberFirst}) and its FIGHTER_WING sibling for a roster wing row
 * ({@link #spawnRosterWingMemberFirst}), with the pure captain-arm laws both mints call
 * ({@link #appendedCaptainArm}, {@link #appendedPairSeatFlag}); plus the legacy 1v1 bind
 * ({@link #bindShips}), which binds the engine-fielded own ship and the first living ship of the other
 * side when the match is not a registry shape.
 *
 * <p><b>Provenance.</b> Carved VERBATIM out of {@link PredictReconcileCombatPlugin} to free the plugin's
 * whole-class size backstop. Zero policy change: bodies moved byte-for-byte,
 * javadoc included, in source order, with only {@code plugin.} receiver qualifications, {@code private}
 * dropped on {@code spawnRemoteEntities} (the plugin forwards to it) and two javadoc links re-targeted at
 * the plugin's fields. The plugin keeps same-signature forwards: {@code spawnRemoteEntities} (its frame
 * advance calls it, and selftests look it up by name on the plugin class) and the static
 * {@code replicaCrew} (its outside callers name the plugin). Proof = a verbatim-carve check + an ordered diff.
 *
 * {@code bindShips} and the captain-arm laws (with the knob-off announce cap and set) were carved the same
 * way in a second pure move. The only edits are {@code plugin.} receivers, the
 * plugin (not {@code this}) handed to the hold AI that {@code bindShips} installs, and {@code private}
 * dropped on {@code bindShips}. The plugin keeps a private {@code bindShips} forward (its frame advance
 * calls it, and a selftest looks it up by name on the plugin class) and same-signature static forwards
 * for the two laws (a selftest looks them up by name on the plugin class).
 *
 *
 * <p><b>What stays plugin-side (read via {@code plugin.} AT the use site, never copied here; {@code engine}
 * is assigned at {@code init()}, so a ctor copy would capture null):</b> the registry fields
 * ({@code remoteEntities}, {@code variantById}, {@code remoteUnbound}, the bind latches, the despawn maps;
 * other lanes alias them and selftests set them by name on the plugin class), the nested
 * {@link RemoteEntity} type, the match-reset family that clears them, the fly-in burn
 * ({@code replicaFlyinBurn}, statically imported: a selftest reaches it on the plugin class) and the re-key
 * hold bound the depart-hold reuses ({@code MOUNT_REKEY_POSE_HOLD_TICKS}, statically imported), plus the
 * lanes and gates the walk and the bind call.
 *
 * <p><b>Threads / locks.</b> Render (combat) thread only, from the plugin's frame advance (the walk and
 * {@link #bindShips} alike); no {@code volatile}, no thread, no init-order move (the ctor stores
 * {@code plugin} and reads nothing). Its one monitor: the knob-off announce set, a static kit-life
 * {@code Collections.synchronizedSet} (only {@link #appendedCaptainArm} touches it). The one net-thread
 * touch is unchanged: the dismount depart-hold consumes the despawn maps under the plugin map's own
 * monitor (the same final map the net thread locks), never a copy.
 *
 * <p><b>Growth.</b> THE growth home for spawn-on-sight and replica-mint work: it lands HERE, never in the
 * plugin. Fresh-file watch: ONE concern (giving a remote ship its local body at first sight, minted by the
 * registry walk or bound by the legacy 1v1 scan, plus the mints' captain laws); a lock beyond the announce
 * set's monitor, a thread or a second concern here = the tell.
 *
 *
 */
final class RemoteSpawnLane {

    private final PredictReconcileCombatPlugin plugin;

    RemoteSpawnLane(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Spawn-on-sight (bots shapes only; replaces the earlier
     * local-pool bind): the 2v2 real-window run MEASURED the server battle resolving in 164 paced frames
     * (~2.7 s) while the local mission's enemy fleet was still on its deploy ramp ({@code localPools
     * side1=0}), so wire entities died before any local body existed. Now the client mission fields
     * ONLY the seat ship and every remote entity gets its local body the FIRST frame its pose appears
     * on the wire — spawned at the authoritative pose via the engine's own
     * {@link com.fs.starfarer.api.combat.CombatFleetManagerAPI#spawnShipOrWing}, with the descriptor
     * row's variant GUARANTEED by the id contract (no local-pool bijection to race). Each spawned
     * ship gets the proven treatment: collision {@code SHIP}, {@code InertShipAI} (now {@link SubstepHoldAI}), a per-entity
     * {@link RemoteDamageCap}; the first side-1 spawn becomes {@link PredictReconcileCombatPlugin#foeShip} for the HUD/witness/
     * parity lanes. Log lines keep the {@code predict bots bind:} prefix so the smoke/window debrief
     * rows (C1/X3) parse unchanged. {@code freshSnapshot} (the caller's own stale-snapshot guard) gates
     * the dead-before-sight clock (a pass against a stale snapshot never ages an unposed entry)
     * and the mint's start of the replica falling-edge watch: only a FRESH,
     * flags-known, drive-lock-SET mint pose starts it at SEEN_SET.
     */
    void spawnRemoteEntities(ServerSnapshotFrame snapshot, boolean freshSnapshot) {
        plugin.bindAttempts++;
        if (plugin.ownShip == null) {
            plugin.ownShip = plugin.engine.getPlayerShip();
            if (plugin.ownShip == null) {
                // this was the ONE silent path — it also skips the PARTIAL log below,
                // so a run stuck here showed zero registry activity. One-shot, plus an ACQUIRED line
                // when the anchor finally resolves, so the two suspected causes separate in the log.
                if (!plugin.remoteNoAnchorLogged) {
                    plugin.remoteNoAnchorLogged = true;
                    PilotWatchLog.info("predict bots bind: NO SIDE ANCHOR (engine.getPlayerShip()==null)"
                            + " at attempt=" + plugin.bindAttempts + " -> retrying every frame (one-shot log)");
                }
                return; // no side anchor yet; retry next frame
            }
            if (plugin.remoteNoAnchorLogged) {
                PilotWatchLog.info("predict bots bind: side anchor ACQUIRED at attempt=" + plugin.bindAttempts);
            }
            if (plugin.claimPending) {
                // W13 leg 2c: under a zero-hull build this anchor IS the engine's placeholder pod
                // (owner 0 — the side authority reads right); the seat hull replaces it at the claim.
                PilotWatchLog.info("predict bots bind: side anchor = t=0 placeholder (claim-at-play:"
                        + " the build's ONE placeholder flagship, else the engine pod) variant="
                        + (plugin.ownShip.getVariant() != null ? plugin.ownShip.getVariant().getHullVariantId() : "?")
                        + " owner=" + plugin.ownShip.getOwner()); // LINT-ALLOW corpse-side: the placeholder is never a corpse
            }
            // The own seat names from config/wire at anchor time; a later change made the
            // lane N-aware — spawned remotes now ALSO name at bind + via the dirty re-apply sweep
            // (SNMR records key any wire id), so gauntlet players see each other's picks.
            plugin.seatHud.applySeatName(plugin.ownShip, plugin.session.shipId());
            plugin.fractures.suppressLocalBreakProb(plugin.ownShip); // The at-death fracture roll is server-owned
            // Registry shapes never enter bindShips (the relay's only prior
            // home), so the re-join deploy-burn kill was structurally unreachable on the product
            // shape — this anchor bind IS the registry path's first own-hull sight (the
            // vanilla-fielded seat flagship). Bind rules themselves untouched.
            plugin.rejoin.onFirstOwnSight(plugin.ownShip);
            // The mission-fielded own hull rides
            // no spawn lane — start it at descriptor CR through the engine seam (kills the
            // 30% own-cr bind gap; the own-cr pin lane then no-ops at equal value).
            CrDeploySeam.applyDeployCr(plugin.ownShip, plugin.descriptorDeployCr);
        }
        // this lane never entered bindShips, so the anchor below was
        // never captured here — the exact mid-round-own-death poisoning the next comment warns
        // about happened live (fresh own hull minted owner-100, foe respawn at -99).
        plugin.captureOwnSide("spawnRemoteEntities");
        plugin.installOwnCap();
        // bind-side authority, never the live owner — a mid-round own-death here would
        // read 100 and send getFleetManager(100)/getFleetManager(-99) spawning into a wrong fleet.
        int ownerSide = plugin.sideAuthority();
        int awaiting = 0;
        for (RemoteEntity re : plugin.remoteEntities.values()) {
            if (re.ship != null || re.killed) {
                continue;
            }
            if (re.stationModule) {
                // A module row is ADOPTED onto an engine-minted child, never
                // spawned — a standalone spawnShipOrWing of a module variant would field a second,
                // parentless hull. An unbound module row is the station lane's repair case (4).
                continue;
            }
            if (plugin.mmnt.mountedOrPending(re.entityId)) {
                // A mounted (or mount-pending) seat's pose drives an
                // adopted module body — minting a free-floating hull at it is the
                // late-joiner hazard (MMNT replay lands before the RAPP catch-up; the pending
                // window must suppress too or the race re-opens).
                continue;
            }
            if (plugin.xfer.suppressMintFor(re.entityId)) {
                // A RETIRED id (post-COMMIT toWireId, the own
                // transfer pod) must never re-mint — a stale pre-COMMIT snapshot still carries
                // it alive (SNAP vs CTRL unordered); the mountedOrPending shape verbatim.
                continue;
            }
            ServerEntityPose pose = snapshot.entityById(re.entityId);
            if (re.dismountDepartHold) {
                // The seat's RETIRING module life can still show alive rows
                // this tick (the dismount CTRL drained ahead of the snapshot) — adopting one
                // re-fields the ride (module variant, slot pose) and its trailing DEPARTED
                // despawn hulks the mint. Hold until the vacate is reflected (row absent once),
                // then re-arm; bounded + loud like the re-key hold.
                long holdTick = snapshot.simTick();
                if (pose == null) {
                    re.dismountDepartHold = false;
                    re.dismountDepartHoldSinceTick = Long.MIN_VALUE;
                    // Consume the retiring life's queued end-of-life reason NOW: left queued, a
                    // FUTURE real death of this id could read a stale DEPARTED and present
                    // corpse-free — a masked desync (never-conceal).
                    cc.starsector.client.net.ClientDespawnReason retiring;
                    synchronized (plugin.despawnReasonByEntity) {
                        retiring = plugin.despawnReasonByEntity.remove(Long.valueOf(re.entityId));
                        plugin.despawnCorpselessByEntity.remove(Long.valueOf(re.entityId));
                    }
                    PilotWatchLog.info("predict dismount depart-hold: entity " + re.entityId
                            + " vacate reflected (row absent) -> spawn-on-sight re-armed"
                            + (retiring != null ? "; retiring-life reason consumed: " + retiring : "")
                            + " tick=" + holdTick);
                    awaiting++;
                    continue;
                }
                if (re.dismountDepartHoldSinceTick == Long.MIN_VALUE) {
                    re.dismountDepartHoldSinceTick = holdTick;
                    PilotWatchLog.info("predict dismount depart-hold: entity " + re.entityId
                            + " retiring-life row still on the wire — holding spawn-on-sight"
                            + " for the vacate gap (max " + MOUNT_REKEY_POSE_HOLD_TICKS
                            + " ticks) tick=" + holdTick);
                }
                if (holdTick - re.dismountDepartHoldSinceTick <= MOUNT_REKEY_POSE_HOLD_TICKS) {
                    awaiting++;
                    continue;
                }
                long heldFor = holdTick - re.dismountDepartHoldSinceTick;
                re.dismountDepartHold = false;
                re.dismountDepartHoldSinceTick = Long.MIN_VALUE;
                PilotWatchLog.info("predict dismount depart-hold: entity " + re.entityId
                        + " TIMED OUT after " + heldFor + " ticks — no absence gap (INSTANT"
                        + " respawn shape?) -> adopting the live row LOUD tick=" + holdTick);
            }
            if (pose == null) {
                awaiting++; // not on the wire yet; retry next frame
                if (freshSnapshot) {
                    re.awaitFrames++; // the entity cap's dead-before-sight clock (RosterAppendLane): fresh frames only
                }
                continue;
            }
            if (pose.hitpoints() <= 0f) {
                // Died before first sight (frame-0 anchoring makes this a paused-start residual —
                // the wire roster drops dead ships, so no later frame can carry it): no body to
                // present. Record loudly, stop retrying; the census keeps it visibly unbound.
                re.killed = true;
                re.deathTick = snapshot.simTick(); // r1 kill tick
                PilotWatchLog.info("predict bots bind: entity " + re.entityId + " (side " + re.side
                        + ") DEAD AT FIRST SIGHT -> no local body spawned (stays unbound in the census until the entity cap retires it)");
                continue;
            }
            String variantId = expectedVariantFor(re);
            if (variantId == null) {
                re.killed = true; // id-contract violation — fail loud once, never spawn a guessed variant
                re.deathTick = snapshot.simTick(); // r1 kill tick
                PilotWatchLog.info("predict bots bind: ERROR entity " + re.entityId + " (side " + re.side
                        + ") has NO descriptor variant row -> not spawned (stays unbound in the census until the entity cap retires it)");
                continue;
            }
            try {
                float facing = Float.isFinite(pose.facing()) ? pose.facing() : (re.side == 0 ? 90f : 270f);
                int spawnOwner = re.side == 0 ? ownerSide : 1 - ownerSide;
                CombatFleetManagerAPI spawnMgr = plugin.engine.getFleetManager(spawnOwner);
                // The parity burn, fighter-excluded; logged on the SPAWNED line so any
                // watch grades the exclusion for free (fighter mints must read burn=0.0)
                float flyinBurn = replicaFlyinBurn(re, variantId);
                ShipAPI ship;
                // The damage-divergence root fix: EVERY replica hull — roster AND
                // appended — mints through a member-first helper below, so the member's
                // captain + fleetCommanderForStats + fleet context exist BEFORE the engine bakes
                // the combat stats at instantiate (the server's AllSkillsAttach/OfficerAttach
                // deploy shape). The former bare spawnShipOrWing lane minted its member INSIDE the
                // engine and installed the commander post-spawn ⇒ Cybernetic Augmentation + the
                // threshold-scaled fleetwide damage-taken writers ELIDED on the first instantiate
                // of every seat replica (measured 1.21× client over-damage, bare-hull regime).
                // A roster WING id mints as a FIGHTER_WING member through the wing sibling of the
                // SHIP helper (spawnFleetMember takes either member type); roster rows are never
                // wings on the standing shape, so that lane logs loud when one is.
                RosterAppendLane.WingIdKind wingKind = RosterAppendLane.wingIdKind(variantId);
                boolean wingVariant = wingKind != RosterAppendLane.WingIdKind.SHIP;
                if (!re.appended && wingKind == RosterAppendLane.WingIdKind.UNKNOWN_WING) {
                    // A ROSTER id that only LOOKS like a wing is
                    // never minted (the engine throws for it): its budget is spent at once, one row.
                    plugin.rapp.onSpawnRefused(re, variantId, "UNKNOWN_WING_ID", snapshot.simTick());
                    continue;
                }
                if (re.appended && wingVariant && plugin.rapp.admitWingNote(re)) {
                    // The growth lane announces PER-FIGHTER variant ids; a
                    // _wing SPEC id SHIP-minted here silently substitutes errorShipVariant
                    // (FleetMember.updateVariantIfNeeded SHIP branch) — noted (row-capped, the id
                    // quoted), minted anyway so the substitute stays visible in the census.
                    // Fighter VARIANT ids never trip this (wingIdKind reads ships first).
                    PilotWatchLog.info("predict bots bind: WARNING entity " + re.entityId + " appended variant "
                            + FallbackAnnounce.quote(variantId, 64) + " is a WING SPEC id -- the growth lane"
                            + " announces per-fighter ids; errorShipVariant expected");
                }
                if (re.appended || !wingVariant) {
                    ship = spawnReplicaMemberFirst(spawnMgr, spawnOwner, re, variantId,
                            new Vector2f(pose.locX(), pose.locY()), facing, flyinBurn,
                            re.appended ? re.appendShipName : null,
                            re.appended ? re.appendCrPerMille / 1000f : plugin.descriptorDeployCr);
                } else {
                    // A roster WING row (never seen on the standing shape)
                    // mints member-first like every other roster row, so its captain and its side's fleet-context
                    // pair exist before the engine first builds the hull's stats.
                    if (plugin.rapp.admitWingNote(re)) {
                        PilotWatchLog.info("predict bots bind: entity " + re.entityId
                                + " roster variant " + FallbackAnnounce.quote(variantId, 64)
                                + " is a WING id -> member-first FIGHTER_WING lane (spawnFleetMember)");
                    }
                    ship = spawnRosterWingMemberFirst(spawnMgr, spawnOwner, re, variantId,
                            new Vector2f(pose.locX(), pose.locY()), facing, flyinBurn, plugin.descriptorDeployCr);
                }
                if (ship == null) {
                    // A NULL mint spends the entry's spawn
                    // budget (the lane logs the first and the spent budget, never every frame).
                    // Every lane here mints through spawnFleetMember, wings included.
                    awaiting++;
                    plugin.rapp.onSpawnFailed(re, variantId, "spawnFleetMember", null, snapshot.simTick());
                    continue;
                }
                re.ship = ship;
                plugin.rapp.onSpawned(re);
                plugin.replicaLoadout.onBound(re, ship, pose, variantId); // the per-tenure loadout compare (ReplicaLoadoutCheck)
                re.remounted = false; // The parity burn is per-MINT — spent here, re-armed by the next remount / reset seat re-bind
                // Every mint starts the replica falling-edge watch afresh (a re-mint overwrites = ends
                // the old one), armed iff this mint burns locally (FlyinBurnLaw.ReplicaDriveEdge); a later body change ends it.
                re.driveEdge = FlyinBurnLaw.ReplicaDriveEdge.atMint(flyinBurn, freshSnapshot, pose.hasFluxFlags(), pose.isDriveLockBit());
                re.driveEdgeBody = re.driveEdge != FlyinBurnLaw.ReplicaDriveEdge.UNWATCHED ? ship : null;
                // Probe row 0 BEFORE the first-sight snap below — its drift = the
                // engine's ten vanilla-AI pre-advances at deploy.
                plugin.swarmCloudProbe.onMinted(ship, re.entityId, pose.locX(), pose.locY());
                plugin.fighterHud.onRemoteBound(re, snapshot.simTick()); // A bay-born fighter joins the piloted carrier's replica wing
                plugin.remoteUnbound--;
                // Recut: EVERY seat hull on EVERY window shows the short list — the ASK-3
                // display twin runs at the replica lanes too (the codex targets the RETICLE
                // ship, and rival-seat replica members kept the real 19-skill person).
                // Seat-walk gated; no-op inside unless the all-skills knob is ON.
                if (MatchMissionBuilder.isSeatShipId(re.entityId)) {
                    // CA visibility BEFORE the twin: the twin swaps the member's captain,
                    // and the commander field must be on the member the engine will reuse.
                    OfficerLoadout.installSeatCommanderVisibility(ship);
                    OfficerLoadout.applySeatDisplayTwin(ship);
                }
                // Grunt coverage: a non-seat row took its side's fleet-context pair on the
                // MEMBER before the spawn (both lanes above mint member-first), so nothing pairs the hull
                // here: a pair set once the hull exists reaches none of the stats its creation derived.
                if (cc.starsector.client.net.ClientCommandTransfer.POD_WIRE_VARIANT_ID
                        .equals(variantId)) {
                    // The pod collision-class fix: match the SERVER's body,
                    // not vanilla's transfer shuttle (vanilla's NONE is for that shuttle ONLY).
                    // Seat row re-pointed to the pod variant = the FIELDED respawn pod, a normal
                    // collidable 1000-hp ship server-side -> SHIP (shots land + damage applies
                    // locally; hull/armor reconcile hold it at wire truth). Appended podWireId
                    // row = the /transfer flight replica -> NONE BOTH sides by law.
                    // Both keep the native 1s launch pop-in; no per-frame gate owed (the server
                    // deploys the respawn pod at the map edge, never at the wreck). Pod branch
                    // stays FIRST — the else-chain would force SHIP on any non-fighter.
                    // The ONE-ENTITY pod: a seat row whose pod is FLYING is NONE
                    // server-side (xfer spec) — mint NONE too; the lane flips SHIP at the STRANDED abort.
                    ship.setCollisionClass(MatchMissionBuilder.isSeatShipId(re.entityId)
                            && !plugin.xfer.isFlyingPodSeat(re.entityId)
                            ? CollisionClass.SHIP : CollisionClass.NONE);
                    ship.setAnimatedLaunch();
                } else if (DroneGateLane.isDroneReplica(ship)) {
                    // The drone-collision fix: the engine's drone<->mothership
                    // narrowphase exemption rides getAI() instanceof DroneAI (an engine-internal check,
                    // no setter; NOT isDrone(), which is plain mutable state the drone launcher
                    // sets — FALSE on replicas), so a collidable drone replica is born colliding
                    // INSIDE its station (560.00006 KINETIC ×10/10 both seats) while
                    // armor has no reconcile lane — the chew is permanent. Mint intangible +
                    // the engine's own launch pop-in (setAnimatedLaunch = its native 1 s NONE
                    // window), then the per-frame gate (applyDroneCollisionGate) flips to SHIP
                    // once clear of every station complex — steady orbit is 650 su + radius out
                    // (drone_station_lt), so foe fire hits the drone locally exactly as vanilla.
                    ship.setCollisionClass(CollisionClass.NONE);
                    ship.setAnimatedLaunch();
                    re.droneGate = true;
                    re.droneIntangible = true;
                } else if (!ship.isFighter()) {
                    // Fighters keep the hull-spec-derived FIGHTER collision class
                    // (ShipHullSpecLoader derives it from hullSize; the engine's own
                    // getCollisionClass() override then handles the disabled/landing edges natively)
                    ship.setCollisionClass(CollisionClass.SHIP);
                }
                // The four proven treatments (InertShipAI + replay-driven
                // hold-fire + per-entity RemoteDamageCap + break-prob suppression) moved VERBATIM
                // behind the ledgered helper, so no body can ever take a SECOND cap — the station
                // lane treats the same bodies from its own adopt path.
                plugin.neutralizeRemoteBody(ship, re);
                // A growth-born omega child's bind IS the split frame
                if (re.appended) plugin.fractures.noteAppendedBirth(ship);
                // A growth-born construction-swarm CARRIER takes vanilla's
                // own shape (bounds / collision radius / cloud radius × the class the keyframe's max
                // hull names) — BEFORE the hull lane's first maintain mirrors that max onto the body.
                if (re.appended) plugin.constructionFx.onCarrierBound(ship, pose);
                // A growth-born Threat constructable beside its carrier replica
                // starts the LOCAL reveal (AFTER neutralizeRemoteBody: the treated ledger is set).
                if (re.appended) plugin.constructionFx.onReplicaBound(ship, plugin.engine);
                // A growth-born reclamation swarm beside a Threat hulk IS the
                // server's reclamation script frame — start the LOCAL dissolve on that family.
                if (re.appended) plugin.reclamationFx.onReplicaBound(ship, plugin.engine, plugin.fractures);
                boolean treatmentFailed = plugin.replicaBody.lastTreatmentFailed; // read on the spot (same thread)
                if (ship.isStation()) {
                    // Review fix: the engine deploy minted the whole module cluster
                    // inside this same spawn call — treat the children NOW (no cap: their wire
                    // rows are SABL's, minted at bind) so no engine tick ever advances a
                    // vanilla-AI module. The next frame's sweepInert stays the fail-closed net.
                    for (ShipAPI child : ship.getChildModulesCopy()) {
                        if (child != null) {
                            plugin.neutralizeRemoteBody(child, null);
                        }
                    }
                }
                // FIRST-SIGHT hard-snap — adopt the full kinematic state (velocity +
                // angular velocity on top of the spawn args' loc/facing), so a mid-stream appearance
                // (SEAT claim⇒fly-in, late join) starts moving exactly as the authority has it. This IS
                // the per-entity late-join adopt AND the mid-stream entity-appear — one mechanism.
                plugin.rejoin.hardSnapToPose(ship, pose);
                // A Hive-launched swarm fighter is born INSIDE its Hive's cloud — vanilla
                // SwarmLauncherEffect.onFire transfers 50 bright members to 0.5 s ahead; the
                // replica lane minted a fresh dim cloud AT the body (probe). AFTER the snap: the
                // lead rides the adopted wire velocity. No donor in reach = vanilla's fresh law stands.
                if (re.appended) SwarmLaunchSeed.seed(ship, re.entityId, plugin.engine);
                // wire-first name at replica bind (no-op when no SNMR record names this
                // id); a record landing later re-applies via the dirty sweep.
                plugin.seatHud.applySeatName(ship, re.entityId);
                if (re.side == 1 && plugin.foeShip == null && !ship.isFighter()) {
                    // the primary foe for the HUD/witness/parity lanes — never a fighter
                    // (respawnRemote clears the anchor and the NEXT side-1 spawn re-captures
                    // it, which growth can make a fighter)
                    plugin.foeShip = ship;
                }
                if (treatmentFailed) {
                    // The body IS bound, but its replica treatment threw: it may still fly a local
                    // AI and take uncapped damage. Never report that as a clean SPAWNED — count it
                    // awaiting so the census shows this bind is not complete.
                    awaiting++;
                    PilotWatchLog.error("predict bots bind: entity " + re.entityId + " (side "
                            + re.side + ") <- TREATMENT FAILED on ship "
                            + Integer.toHexString(System.identityHashCode(ship)) + " variant="
                            + variantId + " (see the neutralize error above) — the body is bound"
                            + " but may act locally and takes uncapped damage", null);
                } else {
                    PilotWatchLog.info("predict bots bind: entity " + re.entityId + " (side "
                            + re.side + ") <- SPAWNED ship "
                            + Integer.toHexString(System.identityHashCode(ship))
                            + " owner=" + ship.getOwner() + " variant=" + variantId
                            + " at (" + pose.locX() + "," + pose.locY() + ") cr="
                            + ship.getCurrentCR() + " burn=" + flyinBurn
                            // The instantiate-time stat signature (the server twin
                            // prints the same getters at its deploy) — fc=1 + cmdElite>0 at
                            // SPAWN proves the member-first mint; a missing cybernetic_augmentation key on
                            // hdmMods names the elision directly.
                            + " tstat{" + TargetStatSig.verbose(ship) + "}");
                }
            } catch (Throwable t) {
                // fail-soft per entity: a spawn failure stays visible as unbound in the census.
                // The throw spends the entry's spawn budget
                // (its first throw logs with the stack trace, later ones only count).
                awaiting++;
                plugin.rapp.onSpawnFailed(re, variantId, "SPAWN", t, snapshot.simTick());
            }
        }
        if (plugin.remoteUnbound == 0 && !plugin.remoteBindCompleteLogged) {
            plugin.remoteBindCompleteLogged = true;
            PilotWatchLog.info("predict bots bind: COMPLETE bound=" + plugin.remoteEntities.size()
                    + "/" + plugin.remoteEntities.size() + " attempts=" + plugin.bindAttempts + " " + plugin.replicaLoadout.meters());
        } else if (plugin.remoteUnbound > 0 && (plugin.bindAttempts == 1 || plugin.bindAttempts % 300 == 0)) {
            PilotWatchLog.info("predict bots bind: PARTIAL unbound=" + plugin.remoteUnbound
                    + "/" + plugin.remoteEntities.size() + " attempt=" + plugin.bindAttempts
                    + " awaitingFirstSight=" + awaiting);
        }
    }

    /** The descriptor variant a wire entity must spawn as — the dense id-contract walk read
     *  DIRECTLY off the descriptor rows at engage ({@link PredictReconcileCombatPlugin#variantById}; kills the
     *  old side-offset arithmetic and its SEAT-exclusion asymmetry) — spawn-on-sight GUARANTEES the
     *  variant instead of log-asserting a local-pool pairing. {@code null} = no row (contract violation). */
    private String expectedVariantFor(RemoteEntity re) {
        return plugin.variantById.get(Long.valueOf(re.entityId));
    }

    /**
     * The join-pipeline selftest seam: the replica crew law of the mint
     * below, pure — {@code max(maxCrew, minCrew, 1)}. A factory member ships with ZERO crew and
     * {@code canBeDeployedForCombat} locks any hull under {@code noDeployCrewPercent} (5 %), so
     * the floor is never below 1 and never below the combat-time min (0.8 × max reads UNDER
     * the CR plugin's understrength line). {@code JoinPipelineLawSmoke} pins the table.
     */
    static float replicaCrew(float maxCrew, float minCrew) {
        return Math.max(Math.max(maxCrew, minCrew), 1f);
    }

    /**
     * The ONE replica mint lane (the damage-divergence root fix): the server
     * {@code midDeployWaveShip} / seat-deploy recipe's public-API twin, formerly the
     * appended-wave-only shape, now EVERY replica hull. Order is the law:
     * {@code createFleetMember} → {@code setOwner} (the factory member's owner is hardcoded
     * to 0) → name/CR → {@link OfficerLoadout#attach} (captain AND, for a seat
     * under the all-skills knob, {@code setFleetCommanderForStats} + fleet context — the
     * server's AllSkillsAttach ordering) → {@link OfficerLoadout#attachFleetContext} (the
     * grunt pair, descriptor-side-0 rows only; both skipped for a seat's flying transfer pod, which
     * the server builds bare) → {@link OfficerLoadout#attachAppendedCommander}
     * (a non-seat row's pair — waves, pods (a seat's flying transfer pod too), stations, side-1 descriptor rows — keyed on its absolute side) → {@code spawnFleetMember} (explicit loc + facing
     * + burn) → the CR seam. Because the member exists BEFORE the engine
     * instantiates it for combat, every captain/commander-derived stat (Cybernetic Augmentation,
     * threshold-scaled fleetwide damage-taken writers) derives at create — no post-spawn
     * residual ({@code installSeatCommanderVisibility} stays as the idempotent post-spawn
     * twin and now no-ops). Seat-ness + transfer key come from the dense id walk (W7 B1b: seat
     * repoints fan through here, wave ids walk false/null). The feed gate mutes the
     * "Incoming vessels" line like every replica lane. Returns null when the
     * engine declines the spawn (caller retries next frame — unchanged census contract).
     */
    private ShipAPI spawnReplicaMemberFirst(CombatFleetManagerAPI spawnMgr, int spawnOwner,
            RemoteEntity re, String variantId, Vector2f loc, float facing, float flyinBurn,
            String shipNameOrNull, float deployCr) {
        FleetMemberAPI member = Global.getFactory()
                .createFleetMember(FleetMemberType.SHIP, variantId);
        member.setOwner(spawnOwner);
        if (shipNameOrNull != null) {
            member.setShipName(shipNameOrNull);
        }
        member.getRepairTracker().setCR(deployCr);
        // A root-cause fix: the server twin's crew
        // step this lane skipped. spawnFleetMember → instantiateForCombat reads
        // canBeDeployedForCombat() BEFORE the engine's own crew seed
        // runs, and a factory member has ZERO crew (< noDeployCrewPercent
        // 5 %) ⇒ setControlsLocked(true) on EVERY replica minted here ⇒ the engine's task manager
        // hands the hull a RETREAT assignment ⇒ the yellow tactical-map band on every side-0
        // replica (remote seat bodies, their pods, their vacated hulls; t=0 mission hulls are
        // mission-crewed, hence unbanded). Server idiom (RealEngineDemoRoster crew fix):
        // max(maxCrew, minCrew, 1) — bare minCrew reads 0.8 under the combat-time minCrew and
        // the CR plugin's understrength malus drags maxCR.
        member.getCrewComposition().setCrew(replicaCrew(member.getMaxCrew(), member.getMinCrew()));
        // A RAPP v3 row carries the captain the SERVER attached — attach exactly
        // that (the wire is the authority on what the hull carries); a bare row keeps the
        // variant-keyed table lookup byte-identical (t=0 rows, seat repoints, pods, fighters), save
        // the seat's flying transfer pod below.
        boolean seatRow = MatchMissionBuilder.isSeatShipId(re.entityId);
        boolean podVariant = cc.starsector.client.net.ClientCommandTransfer.POD_WIRE_VARIANT_ID.equals(variantId);
        boolean podFlying = plugin.xfer.isFlyingPodSeat(re.entityId);
        // A seat row on the pod variant while its transfer flies is that transfer's pod riding the
        // seat's own wire id. The server builds it bare on the seat's side, so the replica takes no
        // captain and neither the seat pair nor the fleet-context pair; its pair comes from the side
        // law below alone (OfficerLoadout.isSeatTransferPod). Every other seat row is unchanged.
        boolean transferPod = OfficerLoadout.isSeatTransferPod(seatRow, podVariant, podFlying);
        // The captain arm: the wire officer line, else none for the transfer pod, else the all-skills
        // bit's seat-shaped mint, else the bare variant-keyed lookup (appendedCaptainArm).
        // The officer tables key boot variant ids, so a
        // server-realized loadout id looks its captain up by its goal id; the member builds the minted one.
        appendedCaptainArm(member, re.appendOfficer, re.appendAllSkillsCaptain, RealizedVariantId.goalOf(variantId),
                MatchMissionBuilder.descriptorVariantForShipIdOrNull(re.entityId), seatRow, transferPod,
                re.entityId);
        if (!transferPod) {
            OfficerLoadout.attachFleetContext(member, MatchMissionBuilder.gruntContextSideOrMinusOne(seatRow,
                    re.appendAllSkillsCaptain, re.entityId), re.entityId); // a seat keeps its own stamp's context
        }
        // A non-seat row takes the commander pair
        // the server resolves for it, keyed on its ABSOLUTE side (re.side is relative to the own team)
        // and never on the local manager it spawns into: under the all-skills knob side 1 = a plain
        // commander, side 0 = the union with no fleet data for a wave, a pod or a station. A seat's
        // flying transfer pod takes it as a pod. A seat keeps the pair attach() gave it, and so does an
        // all-skills-bit hull, read as a seat (appendedPairSeatFlag; with the flag OFF no pair installs
        // on either); a descriptor side-0 grunt keeps the fleet-context pair.
        OfficerLoadout.attachAppendedCommander(member, re.appended,
                appendedPairSeatFlag(seatRow, re.appendAllSkillsCaptain), podVariant, podFlying,
                re.side, plugin.ownDescSide);
        Boolean feedTok = plugin.feedGate.mute(spawnMgr); //
        ShipAPI ship;
        try {
            ship = spawnMgr.spawnFleetMember(member, loc, facing,
                    flyinBurn); // fly-in parity (server twin: FLY_IN_BURN_DUR); fighters 0
        } finally {
            plugin.feedGate.unmute(spawnMgr, feedTok);
        }
        if (ship != null) {
            // The per-ship fleet-context row, read off the hull right after
            // it exists (before the CR seam), keyed on the FIELDED absolute side.
            FleetCtxShipEcho.echo(ship, Long.toString(re.entityId),
                    OfficerLoadout.absoluteSideOrMinusOne(re.side, plugin.ownDescSide));
            // the server twin's post-spawn CR set: through the engine seam, so
            // cr_effect applies (a bare field stamp never crossed it).
            CrDeploySeam.applyDeployCr(ship, deployCr);
        }
        return ship;
    }

    /**
     * The member-first mint of a document roster row whose variant is a fighter
     * WING id, the sibling of {@link #spawnReplicaMemberFirst} (which builds SHIP members only). The member is the
     * engine's own wing member type ({@code FleetMemberType.FIGHTER_WING}, the type the engine's wing mint builds),
     * owned by the spawning side, at the deploy CR with a full crew, and it takes the SHIP helper's roster-row steps
     * unchanged: the captain arm (the seat pair for a seat row), a non-seat row's fleet-context pair, the appended-commander
     * law. All of it lands BEFORE {@code spawnFleetMember}, which takes a wing member as it takes a ship, so the
     * fleet-size throttle reads the side's fleet data when the hull's stats are first built; the engine's wing mint
     * this replaces paired its member only after the hull existed. Unlike that mint, and like the SHIP helper, the
     * member takes no name from the engine's name store and joins neither the side's mission list nor its reserves.
     * A wing is never the transfer pod's variant and a roster row is never appended. Returns the hull, or null when
     * the engine declines the spawn.
     */
    private ShipAPI spawnRosterWingMemberFirst(CombatFleetManagerAPI spawnMgr, int spawnOwner, RemoteEntity re,
            String variantId, Vector2f loc, float facing, float flyinBurn, float deployCr) {
        FleetMemberAPI member = Global.getFactory().createFleetMember(FleetMemberType.FIGHTER_WING, variantId);
        member.setOwner(spawnOwner);
        member.getRepairTracker().setCR(deployCr);
        member.getCrewComposition().setCrew(replicaCrew(member.getMaxCrew(), member.getMinCrew()));
        boolean seatRow = MatchMissionBuilder.isSeatShipId(re.entityId);
        appendedCaptainArm(member, re.appendOfficer, re.appendAllSkillsCaptain, RealizedVariantId.goalOf(variantId),
                MatchMissionBuilder.descriptorVariantForShipIdOrNull(re.entityId), seatRow, false, re.entityId);
        OfficerLoadout.attachFleetContext(member, MatchMissionBuilder.gruntContextSideOrMinusOne(seatRow,
                re.appendAllSkillsCaptain, re.entityId), re.entityId); // a seat keeps its own stamp's context
        OfficerLoadout.attachAppendedCommander(member, false,
                appendedPairSeatFlag(seatRow, re.appendAllSkillsCaptain), false, false, re.side, plugin.ownDescSide);
        Boolean feedTok = plugin.feedGate.mute(spawnMgr);
        ShipAPI ship;
        try {
            ship = spawnMgr.spawnFleetMember(member, loc, facing, flyinBurn);
        } finally {
            plugin.feedGate.unmute(spawnMgr, feedTok);
        }
        if (ship != null) {
            // the per-ship fleet-context row, read off the hull before the CR seam, on the FIELDED absolute side
            FleetCtxShipEcho.echo(ship, Long.toString(re.entityId),
                    OfficerLoadout.absoluteSideOrMinusOne(re.side, plugin.ownDescSide));
            CrDeploySeam.applyDeployCr(ship, deployCr);
        }
        return ship;
    }

    void bindShips() {
        plugin.bindAttempts++;
        if (plugin.ownShip == null) {
            // Bind-once like the original gate: a transient null from getPlayerShip() on a later retry
            // must not unbind an own ship the meters/reconcile already hold.
            plugin.ownShip = plugin.engine.getPlayerShip();
            plugin.seatHud.applySeatName(plugin.ownShip, plugin.session.shipId()); // Name on the bind frame (no-op unbound/knob-off)
            plugin.fractures.suppressLocalBreakProb(plugin.ownShip); // The at-death fracture roll is server-owned
            plugin.rejoin.onFirstOwnSight(plugin.ownShip); // re-join deploy-burn kill (no-op unarmed/null)
            if (plugin.ownShip != null) {
                // The mission-fielded own hull rides
                // no spawn lane — start it at descriptor CR through the engine seam (kills the
                // 30% own-cr bind gap; the own-cr pin lane then no-ops at equal value).
                CrDeploySeam.applyDeployCr(plugin.ownShip, plugin.descriptorDeployCr);
            }
        }
        plugin.captureOwnSide("bindShips"); // Shared capture — see captureOwnSide
        plugin.installOwnCap();
        // Own ship: otherwise untouched — native player flight is the faithful local prediction.
        // Why sideAuthority(): the live read here mis-bound the own side's fresh ship as the
        // foe on a corpse-anchored rebind (owner 100) and on an anchorless seat-2 frame (null -> 0).
        int ownerSide = plugin.sideAuthority();
        for (ShipAPI ship : plugin.engine.getShips()) {
            if (ship == plugin.ownShip || !ship.isAlive() || ship.getOwner() == ownerSide) {
                continue; // first living ship on the OTHER side is the foe
            }
            plugin.foeShip = ship;
            plugin.foeShip.setCollisionClass(CollisionClass.SHIP);
            plugin.foeShip.setShipAI(new SubstepHoldAI(plugin, plugin.foeShip, plugin.engine)); // per-sub-step hold seam
            plugin.replicaBody.registerReplayDriven(plugin.foeShip); // Source fix: hold local autofire from the bind frame on
            // A re-bind of the SAME body (a rebuild that threw before it removed the old foe)
            // must not add a second cap: any FoeDamageCap serves the current foe, two book every hit twice
            if (!plugin.foeShip.hasListenerOfClass(HullCapLane.FoeDamageCap.class)) {
                plugin.foeShip.addListener(plugin.hullCap.new FoeDamageCap()); // axis A+B: local hits drop the bar but can't kill
            }
            plugin.fractures.suppressLocalBreakProb(plugin.foeShip); // The at-death fracture roll is server-owned
            plugin.spawnModGate.suppress(plugin.foeShip); // The legacy 1v1 foe took its treatments inline, pre-gate -- a minefield/shard foe here would mint locally exactly like the replicas
            HullCapBound.offerReplicaFallback(plugin.foeShip); // the inline-treated 1v1 foe joins the cap's replica class slot too
            // The 1v1 foe IS the other seat's ship (deploy-order id contract, 1 <-> 2).
            plugin.seatHud.applySeatName(plugin.foeShip, plugin.session.shipId() == 1L ? 2L : plugin.session.shipId() == 2L ? 1L : -1L);
            break;
        }
        // Bind diagnostic: F1′ (carried=0 headless) localized to THIS scan — record which
        // gate filtered each candidate on the first attempt, on the attempt that binds, and sparsely
        // while the foe stays unbound (the advance() retry re-enters until both ships are bound).
        if (plugin.bindAttempts == 1 || plugin.foeShip != null || plugin.bindAttempts % 300 == 0) {
            try {
                StringBuilder scan = new StringBuilder();
                for (ShipAPI ship : plugin.engine.getShips()) {
                    scan.append(" [").append(Integer.toHexString(System.identityHashCode(ship)))
                            .append(" owner=").append(ship.getOwner())
                            .append(" alive=").append(ship.isAlive())
                            .append(" hp=").append(Math.round(ship.getHitpoints()))
                            .append(" hulk=").append(ship.isHulk())
                            .append(ship == plugin.ownShip ? " =own" : "")
                            .append(ship == plugin.foeShip ? " =foe" : "")
                            .append(']');
                }
                PilotWatchLog.info("predict bind diag: attempt=" + plugin.bindAttempts
                        + " player=" + (plugin.ownShip == null ? "null"
                                : Integer.toHexString(System.identityHashCode(plugin.ownShip)) + "/owner=" + ownerSide)
                        + " foeBound=" + (plugin.foeShip != null) + " ships=" + scan);
            } catch (Throwable ignore) {
                // diagnostic only; never break the watch
            }
        }
    }

    /** Cap on {@link #ALLSKILLS_KNOB_OFF_ANNOUNCED}: past it the knob-OFF line stays silent (the
     *  disagreement is a whole-kit fact, already named this many times). */
    private static final int ALLSKILLS_KNOB_OFF_ANNOUNCE_CAP = 64;

    /** The entity ids whose all-skills-bit-with-the-flag-OFF line already fired: a spawn the engine
     *  declines re-enters {@link #appendedCaptainArm} every frame until its failure budget spends, so
     *  the line fires once per entity id for the kit's life, never once per retry. */
    private static final Set<Long> ALLSKILLS_KNOB_OFF_ANNOUNCED =
            Collections.synchronizedSet(new java.util.HashSet<Long>());

    /**
     * The captain arm of {@link RemoteSpawnLane#spawnReplicaMemberFirst},
     * pure of the plugin's state so a game-free row drives every branch. In order: the WIRE officer
     * line wins (the server attached exactly that spec); a seat's flying transfer pod takes no
     * captain (the server builds it bare); the all-skills bit (the FACT that the server's restored
     * captain on this hull IS its all-skills seat mint) mints the SEAT-shaped captain when this kit's
     * all-skills match flag is ON — {@link OfficerLoadout#attach(FleetMemberAPI, String, String, boolean)}
     * with seat = true installs the union commander and the side-0 fleet context, then the all-skills
     * captain; the bit with the flag OFF is a pair disagreement (the server mints all-skills seats,
     * this kit does not), so the hull takes the bare path and ONE loud line per entity names it —
     * never a mint from a lone bit; otherwise the bare path, the variant-keyed curated lookup with
     * the seat's descriptor fallback, unchanged from the pre-bit arm. {@code descriptorVariantOrNull}
     * is the caller's descriptor lookup for {@code entityId} (u32 wire id, &gt; 0) and reaches only
     * the bare path. Returns the arm taken: {@code officer} | {@code pod} | {@code all-skills} |
     * {@code all-skills-knob-off} | {@code bare}.
     */
    static String appendedCaptainArm(FleetMemberAPI member,
            cc.starsector.server.match.OfficerRosterCodec.OfficerSpec appendOfficer,
            boolean appendAllSkillsCaptain, String variantId, String descriptorVariantOrNull,
            boolean seatRow, boolean transferPod, long entityId) {
        if (appendOfficer != null) {
            OfficerLoadout.attach(member, appendOfficer, entityId);
            return "officer";
        }
        if (transferPod) {
            return "pod";
        }
        if (appendAllSkillsCaptain && OfficerLoadout.allSkillsEnabled()) {
            OfficerLoadout.attach(member, variantId, null, true, entityId);
            return "all-skills";
        }
        String arm = "bare";
        if (appendAllSkillsCaptain) {
            arm = "all-skills-knob-off";
            if (ALLSKILLS_KNOB_OFF_ANNOUNCED.size() < ALLSKILLS_KNOB_OFF_ANNOUNCE_CAP
                    && ALLSKILLS_KNOB_OFF_ANNOUNCED.add(Long.valueOf(entityId))) {
                PilotWatchLog.error("predict roster-append: entity " + entityId
                        + " carries the all-skills bit but this kit's match flag is OFF (pair"
                        + " disagreement: the server mints all-skills seats, this kit does not)"
                        + " - bare captain", null);
            }
        }
        OfficerLoadout.attach(member, variantId, descriptorVariantOrNull, seatRow, entityId);
        return arm;
    }

    /** The seat flag {@link OfficerLoadout#attachAppendedCommander}
     *  reads for a member-first replica — a seat row, or a hull whose server-restored captain IS the
     *  all-skills seat mint: that hull keeps the SEAT-shaped commander pair its captain arm installed,
     *  as the server's vacated hull keeps its own (a non-seat pair there would split the stats). */
    static boolean appendedPairSeatFlag(boolean seatRow, boolean appendAllSkillsCaptain) {
        return seatRow || appendAllSkillsCaptain;
    }
}
