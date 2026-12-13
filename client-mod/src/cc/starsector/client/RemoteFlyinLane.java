package cc.starsector.client;

import cc.starsector.client.PredictReconcileCombatPlugin.RemoteEntity;
import cc.starsector.client.net.ServerEntityPose;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;

/**
 * The fly-in burn and the remote fly-in respawn: the own-spawn burn knob
 * ({@link #OWN_SPAWN_FLYIN_BURN_SEC}), the replica fly-in parity knob and the replica burn law
 * ({@link #replicaFlyinBurn}, {@link #flyinBurnFor}) a foe-replica mint passes as its burn arg, and the
 * remote fly-in respawn ({@link #respawnRemote}) that resets a killed registry row UNBOUND when its wire id
 * reappears alive, so spawn-on-sight re-fields it the next frame, and the replica falling-edge watch
 * ({@link #replicaDriveEdge}) that ends a copy's local fly-in drive when the server's drive-lock bit falls.
 *
 * <p><b>Provenance.</b> Carved VERBATIM out of {@link PredictReconcileCombatPlugin} to free the plugin's
 * whole-class size backstop. Zero policy change:
 * bodies moved byte-for-byte, javadoc included, in source order, with only {@code plugin.} receiver
 * qualifications in {@code respawnRemote}, that declaration's trailing comment and four javadoc links
 * re-targeted at {@link RemoteSpawnLane} and the plugin. The plugin keeps three same-signature forwards:
 * {@code OWN_SPAWN_FLYIN_BURN_SEC} ({@link OwnSeatLifecycleLane} and the plugin's match-reset mints read it
 * on the plugin, and a selftest reads it by name there), the static {@code replicaFlyinBurn}
 * ({@link RemoteSpawnLane} statically imports it from the plugin, and a selftest looks it up by name there)
 * and {@code respawnRemote} (its outside callers name the plugin). Proof = a verbatim-carve check + ordered
 * diffs.
 *
 * <p><b>What stays plugin-side (read via {@code plugin.} AT the use site, never copied here):</b> the registry
 * fields and counters ({@code foeShip}, {@code remoteUnbound}, {@code remoteBindCompleteLogged},
 * {@code remoteRespawns}; selftests set fields by name on the plugin class), the per-entity state the respawn
 * resets ({@code foeInterp}, {@code foeStep}, {@code foeFacing}, {@code fighterHud}, {@code godMirror}), the
 * nested {@link RemoteEntity} type and the match-reset family. The outgoing-body law stays in
 * {@link RemoteRespawnCorpseLane}, which {@code respawnRemote} calls through {@code plugin.respawnCorpse}.
 *
 * <p><b>Threads / init.</b> {@code respawnRemote} and {@code replicaDriveEdge} run on the render (combat) thread
 * only, from the plugin's frame advance; no lock of its own, no {@code volatile}, no thread; the ctor stores {@code plugin} and reads
 * nothing (init-safe at any field position). The two knob statics read only system properties and resolve at
 * this class's init, which the plugin's forward constant triggers inside the plugin's own class init (at the
 * old constant's position, the two knob reads in the old order), so a bad {@code cc.predict.flyinParity}
 * still fails loud at plugin load. Never make them read a plugin static: a circular init would read the
 * plugin's half-built statics.
 *
 * <p><b>Growth.</b> THE growth home for fly-in burn and remote-respawn work: it lands HERE, never in the
 * plugin. Fresh-file watch: ONE concern (a remote body's fly-in: its burn, its respawn reset, and the end of
 * a replica's burn at the server's falling edge); a lock, a thread or a second concern here = the tell.
 * The falling-edge watch joined the same concern,
 */
final class RemoteFlyinLane {

    private final PredictReconcileCombatPlugin plugin;
    /** Real local turn-offs at a replica's falling edge ({@link #replicaDriveEdge}); never reset, &gt;= 0; the meter token {@code drive_edge_offs}, printed by the foe-system meter flush ONLY: with that meter off the edge still fires and still logs its row, the token is absent. */
    private long driveEdgeOffs;

    RemoteFlyinLane(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * own-spawn fly-in burn (seconds), the 4-arg {@code spawnShipOrWing}
     * overload's 4th arg: {@code deploy()}'s travel-drive branch fires only at burn ≥ 1 and the
     * 3-arg overload passes 0.0F, so own spawns had no plume/sound. An explicit burn ZEROES the
     * engine's {@code Math.random()} jitter term (deterministic, parity-safe);
     * {@code traveldrive.system} is ENGINE_MOD {@code engineGlow*} + the
     * {@code system_travel_drive_loop} sound with NO flux cost — the engine's OWN fly-in FX,
     * presentation only (the server's spawn kinematics stay the authoritative pose stream the
     * client mirrors). FOE replica spawns deliberately stay 3-arg (working posture).
     *
     * <p>The burn length: the value is
     * a tunable FEEL dial — knob {@code cc.match.flyinBurnSec} (the same name the server's
     * {@code FLY_IN_BURN_DUR} resolves, ferried like {@code cc.match.seatNName}), FAIL-SOFT: unset
     * or unparsable = 4.0 (byte-identical to the prior constant; 1.5 s played as too little,
     * so 4 s was tried), clamped ≥ 1 (the engine {@code deploy()} travel-drive branch only fires at
     * burn ≥ 1). Tune at watch via {@code -D}, no jar roll.
     */
    static final float OWN_SPAWN_FLYIN_BURN_SEC = Math.max(1.0f,
            KnobParse.floatOr("cc.match.flyinBurnSec", 4.0f, "cfg.match.flyinBurnSec.unparseable"));

    /**
     * The fly-in speed parity row — knob {@code cc.predict.flyinParity}
     * {@code apply} (default) | {@code off}, STRICT (the pairClass idiom: a typo fails loud).
     * APPLY arms the engine's OWN travel drive on mid-match foe-replica mints via
     * {@link #replicaFlyinBurn}; OFF = the legacy B2(d) burn-0 posture, whole-family reversible.
     * The "re-arm instead of kill at adopt" design was REJECTED at build on measured
     * grounds: {@code turnOnTravelDrive} no-ops while the drive system still reads ON,
     * and the round-open deployAll burn is CONTEXT-lane (initial 1+1 s with
     * ~1.8 s eaten by the deploy pre-roll) — a knob-length
     * adopt re-arm would MINT ~2 s of anti-parity. The adopt kill therefore STAYS:
     * it matches the server's ~spent round-open drive.
     */
    private static final boolean FLYIN_PARITY = resolveFlyinParity();

    private static boolean resolveFlyinParity() {
        String raw = System.getProperty("cc.predict.flyinParity", "apply").trim();
        if (raw.equalsIgnoreCase("apply")) {
            return true;
        }
        if (raw.equalsIgnoreCase("off")) {
            return false;
        }
        throw new IllegalArgumentException("cc.predict.flyinParity: apply|off, got " + raw);
    }

    /**
     * The burn arg for a foe-replica mint. The server passes
     * {@code FLY_IN_BURN_DUR} on BOTH mid-match spawn lanes (remount + wave append),
     * so mid-match replicas (appended wave hulls + remounted
     * remotes) arm the same shared {@code cc.match.flyinBurnSec} burn: drive ON ⇒ raised
     * max-speed clamp + latched-at-spawn auto-steer, so the replica INTEGRATES the fly-in at
     * 600+ instead of braking to cruise between snapshots (the cruise-lock —
     * over-max velocity with no movement commands draws a per-frame decelerate).
     * Round-open first-sight mints stay burn-0: the server's battle-start
     * deployAll rides the CONTEXT burn, spent by sight time (measured). The mint's own
     * ~1.8 s pre-roll displacement past the wire pose is absorbed the SAME frame —
     * {@link RemoteSpawnLane#spawnRemoteEntities} runs before {@link FoeStateLaneCoordinator#maintainRemoteEntities}, whose
     * &gt;SNAP_DISTANCE reconcile hard-snaps the body back before render.
     *
     * <p>The gated match RESET is a third burn lane — the server
     * re-deploys the roster with every seat excluded, then flies each DEPLOYABLE seat in through
     * {@code midDeploySeat} ({@code FLY_IN_BURN_DUR}; an occupied-but-not-yet-
     * deployable seat flies in later through the T1 lane, burn-armed too), so a SEAT row's reset
     * re-bind is {@link RemoteEntity#remounted} (armed in {@link PredictReconcileCombatPlugin#applyMatchReset}, which DISARMS
     * every non-seat row); non-seat roster rows ride the reset's deployAll context burn, spent by
     * sight like round-open, and stay burn-0. The flag is consumed at the mint (per-mint event):
     * a remounted bot no longer burns at every later round-open re-bind. A real run graded the
     * burn-0 seat re-bind as the "shorter fly-in after /wrap". Known residue:
     * non-mint binds (transfer COMMIT, module mount, station adopt) leave the flag for the
     * row's next mint, and a round-1 mid-round JOIN of a remote seat still mints burn-0 (pre-seed
     * rows are un-armed) — pool row.
     *
     * <p>(77) FIGHTER exclusion, a vanilla-like fix:
     * hangar-born fighters are ENGINE-born on the server (native bay launch — the growth seam
     * only ANNOUNCES them, no mod spawn, no {@code FLY_IN_BURN_DUR}), yet they arrive as RAPP
     * per-fighter rows ⇒ {@code appended} — so the parity argument runs
     * in REVERSE for them: the burn itself is the anti-parity (server twin never burns), felt
     * as a player's "engines flare super hard" at every bay birth (one recorded run had
     * 284 fighter mints ride the burn). FIGHTER hull-size variants therefore mint
     * burn-0. Cruise-lock safe: an unburned server fighter never exceeds the shared hull max,
     * so the replica integrates its poses without the raised clamp. Measured residue [I]:
     * {@code drone_terminator} rows (10 that run) still burn — designation "Drone", not
     * FIGHTER hull size; unreported by the owner, same class if it ever presents.
     */
    static float replicaFlyinBurn(RemoteEntity re, String variantId) {
        if (!FLYIN_PARITY || flyinBurnFor(re.appended, re.remounted, re.appendAtRest, false) == 0f) {
            return 0f; // no mid-match fly-in on the server (or a posed at-rest append): no variant read
        }
        boolean fighter = false;
        try {
            ShipVariantAPI variant = Global.getSettings().getVariant(variantId);
            fighter = variant != null && variant.getHullSpec() != null
                    && variant.getHullSpec().getHullSize() == ShipAPI.HullSize.FIGHTER; // (77)
        } catch (Throwable ignore) {
            // fail-soft: an unresolvable variant keeps the pre-(77) parity burn; the mint
            // itself will surface the real problem loudly at spawn
        }
        return flyinBurnFor(re.appended, re.remounted, re.appendAtRest, fighter);
    }

    /**
     * The pure replica burn law. No mid-match lane ⇒ 0;
     * an APPENDED row the server placed AT REST (RAPP v5 bit0: {@code burnDur 0}, no travel drive)
     * ⇒ 0 — its parity burn would be a client-only drive (the jets-refused class,
     * the engine refuses USE_SYSTEM under it); a REMOUNT keeps the burn even on
     * an at-rest-appended row (a remount is a server fly-in, {@link RemoteEntity#remounted}); an
     * engine-born bay FIGHTER ⇒ 0 ((77)); else the shared {@link #OWN_SPAWN_FLYIN_BURN_SEC}.
     * {@code FLYIN_PARITY} stays in the caller. The body lives in {@link FlyinBurnLaw} (API-free).
     */
    static float flyinBurnFor(boolean appended, boolean remounted, boolean atRest, boolean fighter) {
        return FlyinBurnLaw.burnFor(appended, remounted, atRest, fighter, OWN_SPAWN_FLYIN_BURN_SEC);
    }

    /**
     * The REMOTE fly-in respawn: a killed registry entry's wire id reappeared
     * ALIVE (the server remounted that seat's fresh hull at the SAME id). Reset the entry UNBOUND —
     * the {@link PredictReconcileCombatPlugin#applyMatchReset} registry idiom, verbatim — so the proven spawn-on-sight adopt
     * ({@link RemoteSpawnLane#spawnRemoteEntities}) re-fields it from the wire next frame; the outgoing body goes
     * through {@link RemoteRespawnCorpseLane}: a server-mirrored corpse (family latched to the
     * wire) is KEPT as wreckage (the old blanket disposal
     * deleted it on the other client at every respawn); anything else is disposed as client-only
     * residue. If the corpse anchored the HUD/witness/parity foe, the anchor
     * clears and re-points at the next side-1 spawn (the foeShip==null rule in
     * spawnRemoteEntities).
     */
    void respawnRemote(RemoteEntity re) { // package: the plugin's same-signature forward calls it
        if (re.ship == plugin.foeShip) {
            plugin.foeShip = null; // re-anchored by the next side-1 spawn
        }
        // A mid-match reappearance = the server REMOUNT lane (burnDur =
        // FLY_IN_BURN_DUR) — mark it so the re-mint arms the parity burn. Drones/fighters
        // relaunch from their carrier (no server fly-in): never marked.
        if (re.ship == null
                || (!re.ship.isFighter() && !DroneGateLane.isDroneReplica(re.ship))) {
            re.remounted = true;
        }
        // Outgoing body: keep a server-mirrored corpse, dispose residue (the old blanket disposal
        // WAS the deletion seen in play). Guarded inside: never throws.
        // The fighter-fx / HUD reap relay runs here too — this exit nulls re.ship
        // OUTSIDE the reap sweep (FoeStateLaneCoordinator.reapFlaggedRemotes), so a respawned fighter/drone body
        // would stay a member (and maybe the leader) of its replica wing. Idempotent on a reaped body.
        plugin.fighterHud.onRemoteReaped(re);
        // Release the god mirror FIRST, unconditionally — the corpse lane keeps
        // live station modules alive, and nothing maintains an unbound body again.
        plugin.godMirror.releaseIfCarrying(re.ship);
        plugin.respawnCorpse.releaseOutgoingBody(re);
        re.ship = null;
        re.killed = false;
        re.deathTick = Long.MIN_VALUE; // r1 — a re-life is alive
        re.reapTick = Long.MIN_VALUE; // A same-id re-life un-flags a pending reap
        re.capActive = true;
        re.sysServerOpen = null;
        re.sysOpenTick = FoeSystemWindowLaw.NO_WINDOW;
        re.sysSeeded = false;
        re.jump.reset(); // Fresh hull, fresh class read + fresh fences
        re.ledger = null; // Fresh hull ⇒ fresh ledger, reseeded from WIRE at first maintain
        re.reasonHoldSinceTick = Long.MIN_VALUE; // A fresh life starts unheld
        re.rekeyPoseHold = false; // The re-key gap ended with this life
        re.rekeyHoldSinceTick = Long.MIN_VALUE;
        re.dismountDepartHold = false; // Ends with the life (repoint/real respawn)
        re.dismountDepartHoldSinceTick = Long.MIN_VALUE;
        re.driveEdge = FlyinBurnLaw.ReplicaDriveEdge.UNWATCHED; // the falling-edge watch ends with the life
        re.driveEdgeBody = null;
        plugin.foeInterp.resetRoundLocal(); // Never lerp across a respawn re-adopt
        plugin.foeStep.resetRoundLocal(); // A fresh hull mints no step
        plugin.foeFacing.resetRoundLocal(); // A fresh hull mints no facing step
        plugin.remoteUnbound++;
        plugin.remoteBindCompleteLogged = false;
        plugin.remoteRespawns++;
        PilotWatchLog.info("predict respawn: REMOTE entity " + re.entityId + " (side " + re.side
                + ") wire id reappeared ALIVE after kill -> reset UNBOUND; spawn-on-sight re-adopts"
                + " (respawns=" + plugin.remoteRespawns + ")");
    }

    /**
     * The replica falling-edge handler; the law and its WHY + residuals = {@link FlyinBurnLaw.ReplicaDriveEdge}.
     * Called once a frame for a bound row with an alive pose whose watch is live (armed at the mint,
     * {@link RemoteSpawnLane#spawnRemoteEntities}). A body that is no longer the minted one (a transfer, module
     * mount or station adopt re-point) ends the watch untouched. Otherwise the pose advances the law; on the
     * falling edge the watch ends and, if the copy's local travel drive is still on, the engine's own
     * {@code turnOffTravelDrive} ends it once (the {@link DriveLockLane} own-ship idiom), counted in
     * {@link #driveEdgeOffs}; an edge meeting an already-off drive logs its row and counts nothing. A stale or
     * flags-unknown pose holds. {@code simTick} = the snapshot's sim tick (&gt;= 0), log only. Render (combat)
     * thread only.
     * <p>Cost, said out loud: an ARMED watch has NO bound. A burned copy the server never
     * stamps (a wave hull under an older server, a {@code drone_terminator}, a hull past the server's 64 or
     * expired PENDING there) runs this handler every frame for its life: two pose reads and two pure law
     * calls, no allocation. A bound on ARMED is a number: a design lens first, never a quiet edit.
     *
     */
    void replicaDriveEdge(RemoteEntity re, ServerEntityPose pose, boolean freshSnapshot, long simTick) {
        if (re.ship == null || re.ship != re.driveEdgeBody) {
            re.driveEdge = FlyinBurnLaw.ReplicaDriveEdge.UNWATCHED; // a non-mint re-point ends the watch untouched
            re.driveEdgeBody = null;
            return;
        }
        boolean flagsKnown = pose.hasFluxFlags();
        boolean bit = pose.isDriveLockBit();
        boolean falls = FlyinBurnLaw.ReplicaDriveEdge.falls(re.driveEdge, freshSnapshot, flagsKnown, bit);
        re.driveEdge = FlyinBurnLaw.ReplicaDriveEdge.next(re.driveEdge, freshSnapshot, flagsKnown, bit);
        if (!falls) {
            return;
        }
        re.driveEdgeBody = null;
        ShipSystemAPI drive = re.ship.getTravelDrive();
        boolean localOn = drive != null && drive.isOn();
        if (localOn) {
            re.ship.turnOffTravelDrive();
            driveEdgeOffs++;
        }
        PilotWatchLog.info("predict replica drive edge: entity " + re.entityId + " the server's drive ended,"
                + (localOn ? " local travel drive OFF" : " local travel drive already off") + " tick=" + simTick
                // The copy's own clock at the edge (engine seconds since this body deployed): beside the mint row
                // it sizes how long the copy's drive ran against the server's.
                + " ftd=" + re.ship.getFullTimeDeployed());
    }

    long driveEdgeOffs() {
        return driveEdgeOffs;
    }
}
