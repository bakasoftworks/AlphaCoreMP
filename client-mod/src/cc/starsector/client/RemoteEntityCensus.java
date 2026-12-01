package cc.starsector.client;

import cc.starsector.client.PredictReconcileCombatPlugin.RemoteEntity;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;

/**
 * The PERIODIC remote-entity census, by class.
 *
 * <p>WHY: a recorded match reproduced the D-STUTTERGROW shape
 * (client-render-thread-only per-frame cost growing
 * monotonically, worst frame 142→190 ms across the F9 marks, GC and server exonerated) AFTER the
 * fighter reap-on-kill landed (`reaped=518`, working). The reap is fed ONLY by
 * {@code FoeStateLaneCoordinator#killFighterRemote}; a NON-fighter death ({@code #killRemote})
 * latches {@code killed=true} + {@code engine.removeEntity} but the registry row stays (never
 * {@code remoteEntities.remove} for a BODIED row, {@code re.ship} never nulled; the entity cap's
 * {@code RosterAppendLane.retireDeadBeforeSight} removes only BODILESS
 * dead-before-sight APPENDED rows) — so dead station modules / ship
 * hulks / drone replicas are the prime suspect, and the one-shot stream-end census could not show
 * a TREND. This lane emits ONE line per {@value #PERIOD_NANOS}-ns window (~60 s) from ONE walk of
 * the registry + the engine's ship list (never per frame), so the next flight's sidelog shows
 * whether a killed-unreaped class climbs with frame time. The census itself is diagnostic: its throws are
 * swallowed, and the one plugin state it writes is the backstop's once-only {@code remoteCensusLogged}
 * latch (plus the fps window a render-thread emit drains). Package-private. The periodic tick and the
 * post-feed primary run on the render thread (the maps they read are render-thread owned); the
 * stream-end backstop may run on the net thread, which is why it peeks and never drains the fps
 * window.
 *
 * <p>The one-shot census lives here too: {@link #logRemoteCensus} (the post-feed primary) plus
 * {@link #logRemoteCensusBackstop} (the stream-end / teardown backstop), carved verbatim out of
 * the plugin. NEW-LANE LAW: the host
 * plugin carries only the field, the one periodic call and the two one-shot census forwards.
 *
 *
 * <p>The periodic tick ALSO hosts {@link DepartedBodyReleaseLane}, which is NOT diagnostic: it EDITS
 * engine state. Every frame (before the window test) it ages the non-viewed side's fog tracker, and
 * once a window (before the census line) it removes departed bodies' entries from the engine's
 * fleet-manager lists, drops them from the weapon-list cache and removes their sink key from the
 * engine's custom data, each holder with its own counted catch (never the census line's silent
 * one); its term ends the window's line.
 */
final class RemoteEntityCensus {
    /** Emit cadence (wall clock, render thread). */
    static final long PERIOD_NANOS = 60_000_000_000L;

    private long lastEmitNanos;
    private int window;
    /** The in-round departed-body release this tick hosts (render thread; the frame drain + the window pass). */
    private final DepartedBodyReleaseLane release = new DepartedBodyReleaseLane();

    /** Per render frame: the release's fog drain, then a cheap clock compare; one release pass + one census
     *  line per window. */
    void tick(PredictReconcileCombatPlugin plugin, long nowNanos) {
        release.frame(plugin); // FIRST: every frame, since every frame outside the window returns below
        if (lastEmitNanos == 0L) {
            lastEmitNanos = nowNanos;
            return;
        }
        if (nowNanos - lastEmitNanos < PERIOD_NANOS) {
            return;
        }
        lastEmitNanos = nowNanos;
        window++;
        release.pass(plugin); // its own counted catch inside, never the census line's silent one
        try {
            // render thread (the per-frame tick) ⇒ this line DRAINS the fps window.
            PilotWatchLog.info("predict remote census win=" + window + " " + breakdown(plugin, true)
                    + release.term()); // the term at the END: the line's reader matches its prefix
        } catch (Throwable ignore) {
            // diagnostic only; never touches the frame
        }
    }

    /**
     * The by-class breakdown (one registry walk + one engine ship walk). Fields:
     * {@code total} registry rows; {@code unbound} rows without a local ship; {@code live}
     * bound + alive ({@code liveModule} of them station modules); {@code killedUnreaped} rows
     * with {@code killed=true} still in the map, split {@code kf} fighter (a reap is pending or
     * lost) / {@code km} station module / {@code kd} drone-gate replica / {@code ko} other hull;
     * {@code deadNotKilled} engine-dead bodies the registry never killed; {@code reaped} the
     * cumulative reap count + {@code reapQueue} pending; then every other per-frame-walked or
     * id-keyed client collection that could grow ({@code shieldFacing} =
     * {@code lastShieldFacingU8}, {@code variantById}, {@code foeProj} = presentedFoeProj,
     * {@code seatLabels} = the seat-tag label cache) and the ENGINE's own lists
     * ({@code engineShips}/{@code engineHulks}/{@code engineFighters}/{@code engineProj}) — the
     * engine keeps non-fighter hulks on the field, and a growing hulk pile is render + collision
     * cost the registry never sees.
     */
    static String breakdown(PredictReconcileCombatPlugin plugin, boolean renderThread) {
        int total = plugin.remoteEntities.size();
        int unbound = 0;
        int live = 0;
        int liveModule = 0;
        int killed = 0;
        int killedFighter = 0;
        int killedModule = 0;
        int killedDrone = 0;
        int killedOther = 0;
        int deadNotKilled = 0;
        for (PredictReconcileCombatPlugin.RemoteEntity re : plugin.remoteEntities.values()) {
            ShipAPI ship = re.ship;
            if (ship == null) {
                unbound++;
                continue;
            }
            if (re.killed) {
                killed++;
                if (ship.isFighter()) {
                    killedFighter++;
                } else if (re.stationModule) {
                    killedModule++;
                } else if (re.droneGate) {
                    killedDrone++;
                } else {
                    killedOther++;
                }
            } else if (ship.isAlive()) {
                live++;
                if (re.stationModule) {
                    liveModule++;
                }
            } else {
                deadNotKilled++;
            }
        }
        int engineShips = -1;
        int engineHulks = 0;
        int engineFighters = 0;
        int engineProj = -1;
        CombatEngineAPI engine = plugin.engine;
        if (engine != null) {
            java.util.List<ShipAPI> ships = engine.getShips();
            if (ships != null) {
                engineShips = ships.size();
                for (int i = 0; i < ships.size(); i++) {
                    ShipAPI s = ships.get(i);
                    if (s == null) {
                        continue;
                    }
                    if (!s.isAlive()) {
                        engineHulks++;
                    }
                    if (s.isFighter()) {
                        engineFighters++;
                    }
                }
            }
            java.util.List<?> proj = engine.getProjectiles();
            engineProj = proj == null ? -1 : proj.size();
        }
        // The fleet-manager deployed sets — THE set checkCornerCheese scans.
        String deployed = engine == null ? "" : DeployedSetEvictLane.census(engine)
                + " evicted=" + plugin.foeState.deployedEvict.evicted
                + " gone=" + plugin.foeState.deployedEvict.alreadyGone
                + BodyCensusRows.residualSummary(engine); // Name the residuals
        // The per-frame hold walk's set + its self-prune count, and
        // the window's fps mean/min — the FPS-vs-population read on ONE line.
        // Only the render-thread emit DRAINS the window; backstops peek.
        String walk = " replayDriven=" + plugin.replayDrivenSize()
                + " pruned=" + plugin.replicaBody.replayDrivenPruned
                + " fpsWin=" + (renderThread ? plugin.fpsWindowTake() : plugin.fpsWindowPeek())
                + " weaponLists=" + plugin.weaponLists.census();
        return "total=" + total + " unbound=" + unbound + " live=" + live + deployed + walk
                + " liveModule=" + liveModule + " killedUnreaped=" + killed
                + " kf=" + killedFighter + " km=" + killedModule + " kd=" + killedDrone
                + " ko=" + killedOther + " deadNotKilled=" + deadNotKilled
                + " reaped=" + plugin.remoteReaped + " reapQueue=" + plugin.remoteReapQueue.size()
                + " shieldFacing=" + plugin.lastShieldFacingU8.size()
                + " variantById=" + plugin.variantById.size()
                + " foeProj=" + plugin.presentedFoeProj.size()
                + " seatLabels=" + plugin.seatHud.labelCacheSize()
                + " engineShips=" + engineShips + " engineHulks=" + engineHulks
                + " engineFighters=" + engineFighters + " engineProj=" + engineProj;
    }

    /**
     * The census line (smoke row source): bound/unbound counts, kills, per-side local
     * liveness ({@code isAlive}, the engine's own verdict). Bots shapes only. The PRIMARY emit is the
     * render-side post-feed one in {@code advance()} (the stream closes long before the render
     * thread consumes the tail, so a stream-end census reads stale kill/liveness numbers); the
     * stream-end + teardown calls go through {@link #logRemoteCensusBackstop} and fire at most once.
     * {@code remoteAiClass} is a diagnostic, not a pass key — {@code getShipAI()} returns an engine
     * wrapper, so an {@code instanceof InertShipAI} probe is structurally false.
     */
    static void logRemoteCensus(PredictReconcileCombatPlugin plugin, String where, boolean renderThread) {
        if (!plugin.registryShape) {
            return;
        }
        try {
            int boundCount = 0;
            int kills = 0;
            int live0 = 0;
            int live1 = 0;
            String aiClass = "none";
            for (RemoteEntity re : plugin.remoteEntities.values()) {
                if (re.ship == null) {
                    continue;
                }
                boundCount++;
                if (re.killed) {
                    kills++;
                }
                if (re.ship.isAlive()) {
                    if (re.side == 0) { live0++; } else { live1++; }
                    if ("none".equals(aiClass)) {
                        aiClass = re.ship.getShipAI() == null ? "null"
                                : re.ship.getShipAI().getClass().getSimpleName();
                    }
                }
            }
            PilotWatchLog.info("predict bots census: bound=" + boundCount + "/" + plugin.remoteEntities.size()
                    + " unbound=" + plugin.remoteUnbound + " kills=" + kills + " reaped=" + plugin.remoteReaped
                    + " respawns_own=" + plugin.ownRespawns + " refields_own=" + plugin.ownRefields
                    + " respawns_remote=" + plugin.remoteRespawns
                    + " liveRemote side0=" + live0 + " side1=" + live1
                    + " remoteAiClass=" + aiClass
                    + " ownAlive=" + (plugin.ownShip != null && plugin.ownShip.isAlive())
                    + " where=" + where + " " + RemoteEntityCensus.breakdown(plugin, renderThread));
        } catch (Throwable ignore) {
            // census is diagnostic only; never break teardown
        }
    }

    /** Stream-end / teardown census backstop: emits only if no census fired yet (the post-feed
     *  render-side emit is the primary and fires regardless of this flag). */
    static void logRemoteCensusBackstop(PredictReconcileCombatPlugin plugin, String where) {
        if (plugin.remoteCensusLogged || plugin.postFeedCensusLogged) {
            return;
        }
        plugin.remoteCensusLogged = true;
        logRemoteCensus(plugin, where, false); // may run on the net thread (streamEnd) — peek, never drain
    }
}
