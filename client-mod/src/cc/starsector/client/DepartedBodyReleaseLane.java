package cc.starsector.client;

import cc.starsector.client.PredictReconcileCombatPlugin.RemoteEntity;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.DeployedFleetMemberAPI;
import com.fs.starfarer.api.combat.FighterWingAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.combat.CombatFleetManager;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The kit's IN-ROUND release of departed bodies:
 * a body the engine no longer plays leaves the holders that would otherwise pin it, with its
 * fleet-data link, for the whole session (the kit's engine is never re-minted at a round wrap, and nothing else
 * frees one).
 *
 * <p><b>Departed</b> ({@link #departed}): not in play AND not alive (the AND form: a docked fighter reads alive,
 * a drifting hulk reads in play), never the own ship or the engine's player ship, never a station module, and
 * named by NO registry row (either body field, every row, killed rows included: a re-life may read it, and a
 * release would free nothing). A body is RELEASED when it read departed at two consecutive passes
 * ({@link TwoPassLedger}); one that reads anything else falls out of the ledger. A wing entry rides its own
 * ledger ({@link #wingDeparted}: its source ship is null or departed, and every member is departed).
 *
 * <p><b>The pass</b> ({@link #pass}) runs once per {@link RemoteEntityCensus} window (about 60 s, render
 * thread), so a body is released 60 to 120 s after it departs; a round wrap needs no path of its own (the old
 * round's bodies read departed, and the next two windows release them). Its holders, in order:
 * <ol>
 * <li>the fleet managers' all-ever lists (sides 0 and 1): a released entry's member is stripped FIRST
 *     ({@link OfficerLoadout#stripDepartedMember}; the reclaim census finds a dead member's fab only by walking
 *     that list), and the entry leaves the list only after a strip, an already-null fab or a reserves member;
 *     a declined strip keeps it ({@link #declinedStrips}). A released WING entry also leaves the live deployed
 *     set, by identity. The fleet manager's own removal verbs are never called: a wing record's status save
 *     repairs and rearms LIVE replicas;</li>
 * <li>the plugin's weapon-list cache ({@link WeaponListCache#forget}): each released body and its child
 *     modules;</li>
 * <li>the engine's custom data: the shared flux sink hullmod's per-body key ({@link #SINK_KEY_PREFIX} + the
 *     body id), put once per alive core and never removed or read again for a dead id. The body only.</li>
 * </ol>
 * The released bodies are each released ship entry's body and each released wing's members.
 *
 * <p><b>The fog drain</b> ({@link #frame}) runs EVERY frame, before the census window test (the tick carries no
 * frame amount): each side's fog tracker that is NOT the viewed one is aged by the frame's engine elapsed
 * through a {@code java.lang.invoke} handle, since the war-room widget ages the viewed tracker alone and nothing
 * else drains the other's entry map. Never both sides (a second advance doubles the viewed fade). Sim-neutral:
 * visibility reads the tile grid, and the entry map feeds render and aging only.
 *
 * <p><b>The switch</b> = {@link ClientWireKnobs#departedBodyRelease}: OFF = no drain, no pass, and both ledgers
 * emptied (an OFF window breaks a run of two).
 *
 * <p><b>Fail-soft</b>: each holder has its own counted catch ({@link #faults}) and a dead latch, logged ONCE
 * (holder token + exception SimpleName); a predicate throw latches the whole release. The census term ends each
 * window's census line: {@code released=<ships>/<wings> ledger=<n> latched=<mask>}, the counts cumulative and
 * {@code >= 0}, {@code <n>} = the bodies + wings the two ledgers hold, {@code <mask>} ({@code 0..31}) bits:
 * {@value #LATCH_LANE} = the whole release (a predicate or pass throw), {@value #LATCH_ALL_EVER} = the all-ever
 * lists, {@value #LATCH_WEAPON_LISTS} = the weapon-list cache, {@value #LATCH_SINK_KEY} = the sink key,
 * {@value #LATCH_FOG} = the fog drain.
 *
 * <p>CLASS-LOAD LAW: this class links API types only (the build's smokes construct the plugin, and so this
 * class, in a JVM with no engine jar); the all-ever walk and the list/set removal sit in the nested
 * {@link EngineReach}, loaded lazily at the first pass. The predicate, both ledgers, the wing rule and the
 * strip-then-remove decision are package-private and game-free. Render-thread confined.
 *
 */
final class DepartedBodyReleaseLane {
    static final int LATCH_LANE = 1;
    static final int LATCH_ALL_EVER = 2;
    static final int LATCH_WEAPON_LISTS = 4;
    static final int LATCH_SINK_KEY = 8;
    static final int LATCH_FOG = 16;

    /** The shared flux sink hullmod's per-body custom-data key prefix (its own spelling: SINK_DATA_KEY + "_"). */
    static final String SINK_KEY_PREFIX = "core_sink_data_key_";

    private final TwoPassLedger<ShipAPI> shipLedger = new TwoPassLedger<>();
    private final TwoPassLedger<FighterWingAPI> wingLedger = new TwoPassLedger<>();
    /** The latched holders ({@code LATCH_*} bits, {@code 0..31}). */
    private int latched;
    /** Bodies whose entry left an all-ever list (ship entries + released wings' members), cumulative {@code >= 0}. */
    long releasedShips;
    /** Wing entries that left an all-ever list and the deployed set, cumulative {@code >= 0}. */
    long releasedWings;
    /** Released entries a declined strip kept, cumulative {@code >= 0} (a kept entry is judged again, so each
     *  pass that declines it counts again); not printed. */
    long declinedStrips;
    /** Throws the holders' catches took, cumulative {@code >= 0}. */
    long faults;
    /** {@code (tracker, amount)void} and {@code (engine)tracker}, resolved once on the runtime classes; null = not yet. */
    private MethodHandle fogAdvance;
    private MethodHandle povFog;

    /** Every render frame, before the census window test: the non-viewed side's fog drain. Never throws. */
    void frame(PredictReconcileCombatPlugin plugin) {
        if ((latched & (LATCH_LANE | LATCH_FOG)) != 0 || !ClientWireKnobs.departedBodyRelease()) {
            return;
        }
        CombatEngineAPI engine = plugin.engine;
        if (engine == null) {
            return;
        }
        try {
            drainNonViewedFog(engine);
        } catch (Throwable t) {
            latch(LATCH_FOG, "fog", t); // a failed handle resolve lands here too: the fog drain alone stops
        }
    }

    private void drainNonViewedFog(CombatEngineAPI engine) throws Throwable {
        float amount = engine.getElapsedInLastFrame();
        if (!(amount > 0f)) {
            return; // paused (or no frame yet): nothing ages
        }
        Object fog0 = engine.getFogOfWar(0);
        Object fog1 = engine.getFogOfWar(1);
        if (fog0 == null) {
            return;
        }
        if (fogAdvance == null) {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> tracker = fog0.getClass();
            MethodHandle pov = lookup.findVirtual(engine.getClass(), "getPlayerPOVFog", MethodType.methodType(tracker));
            MethodHandle advance = lookup.findVirtual(tracker, "advance", MethodType.methodType(void.class, float.class));
            povFog = pov.asType(MethodType.methodType(Object.class, Object.class));
            fogAdvance = advance.asType(MethodType.methodType(void.class, Object.class, float.class));
        }
        Object viewed = (Object) povFog.invokeExact((Object) engine);
        if (viewed == fog0) {
            if (fog1 != null) {
                fogAdvance.invokeExact(fog1, amount);
            }
        } else if (viewed == fog1) {
            fogAdvance.invokeExact(fog0, amount);
        } // else the viewed tracker is neither side's: drain nothing rather than risk both
    }

    /** Once per census window (render thread): the release pass, with its own counted catch. Never throws. */
    void pass(PredictReconcileCombatPlugin plugin) {
        try {
            runPass(plugin);
        } catch (Throwable t) {
            shipLedger.clear();
            wingLedger.clear();
            latch(LATCH_LANE, "pass", t);
        }
    }

    private void runPass(PredictReconcileCombatPlugin plugin) {
        CombatEngineAPI engine = plugin.engine;
        if (!ClientWireKnobs.departedBodyRelease() || (latched & LATCH_LANE) != 0 || engine == null) {
            shipLedger.clear();
            wingLedger.clear();
            return;
        }
        List<Entry> entries = new ArrayList<>();
        if ((latched & LATCH_ALL_EVER) == 0) {
            try {
                EngineReach.collect(engine, 0, entries);
                EngineReach.collect(engine, 1, entries);
            } catch (Throwable t) {
                entries.clear();
                latch(LATCH_ALL_EVER, "allEver", t);
            }
        }
        List<Entry> ships = new ArrayList<>();
        List<Entry> wings = new ArrayList<>();
        List<ShipAPI> bodies;
        try {
            bodies = judge(engine, plugin.ownShip, plugin.remoteEntities.values(), entries, ships, wings);
        } catch (Throwable t) {
            shipLedger.clear();
            wingLedger.clear();
            latch(LATCH_LANE, "predicate", t);
            return;
        }
        if (ships.isEmpty() && wings.isEmpty()) {
            return;
        }
        if ((latched & LATCH_ALL_EVER) == 0) {
            try {
                removeEntries(engine, ships, wings);
            } catch (Throwable t) {
                latch(LATCH_ALL_EVER, "allEver", t);
            }
        }
        if ((latched & LATCH_WEAPON_LISTS) == 0) {
            try {
                for (ShipAPI s : bodies) {
                    plugin.weaponLists.forget(s);
                    List<ShipAPI> modules = s.getChildModulesCopy();
                    for (ShipAPI m : modules == null ? Collections.<ShipAPI>emptyList() : modules) {
                        plugin.weaponLists.forget(m);
                    }
                }
            } catch (Throwable t) {
                latch(LATCH_WEAPON_LISTS, "weaponLists", t);
            }
        }
        if ((latched & LATCH_SINK_KEY) == 0) {
            try {
                Map<String, Object> data = engine.getCustomData();
                for (ShipAPI s : data == null ? Collections.<ShipAPI>emptyList() : bodies) {
                    String id = s.getId();
                    if (id != null) {
                        data.remove(SINK_KEY_PREFIX + id);
                    }
                }
            } catch (Throwable t) {
                latch(LATCH_SINK_KEY, "sinkKey", t);
            }
        }
    }

    /**
     * The predicate + both ledgers over one pass's all-ever entries (API types only): fills the released ship
     * entries and the released wing entries (each wing's {@link Entry#members} set), and returns the released
     * bodies (the ship entries' bodies + the wings' members). A throw here latches the whole release.
     */
    List<ShipAPI> judge(CombatEngineAPI engine, ShipAPI own, Collection<RemoteEntity> registry, List<Entry> entries,
            List<Entry> outShips, List<Entry> outWings) {
        ShipAPI player = engine.getPlayerShip();
        Set<ShipAPI> named = namedBodies(registry);
        List<ShipAPI> shipsNow = new ArrayList<>();
        List<FighterWingAPI> wingsNow = new ArrayList<>();
        for (Entry e : entries) {
            if (e.wing != null) {
                if (wingDeparted(engine, own, player, named, e.wing)) {
                    wingsNow.add(e.wing);
                }
            } else if (departed(engine, own, player, named, e.ship)) {
                shipsNow.add(e.ship);
            }
        }
        Set<ShipAPI> relShips = shipLedger.step(shipsNow);
        Set<FighterWingAPI> relWings = wingLedger.step(wingsNow);
        List<ShipAPI> bodies = new ArrayList<>();
        for (Entry e : entries) {
            if (e.wing != null) {
                if (relWings.remove(e.wing)) {
                    e.members = membersOf(e.wing);
                    outWings.add(e);
                    bodies.addAll(e.members);
                }
            } else if (e.ship != null && relShips.remove(e.ship)) {
                outShips.add(e);
                bodies.add(e.ship);
            }
        }
        return bodies;
    }

    /** Every body a registry row names, either field, every row (killed rows included); a null field adds nothing. */
    static Set<ShipAPI> namedBodies(Collection<RemoteEntity> registry) {
        Set<ShipAPI> named = identitySet();
        for (RemoteEntity re : registry) {
            if (re == null) {
                continue;
            }
            if (re.ship != null) {
                named.add(re.ship);
            }
            if (re.prematureKillBody != null) {
                named.add(re.prematureKillBody);
            }
        }
        return named;
    }

    /** Gone = not the own ship, not the player ship, not in play AND not alive (one term of {@link #departed}). */
    static boolean gone(CombatEngineAPI engine, ShipAPI own, ShipAPI player, ShipAPI s) {
        return s != own && s != player && !engine.isEntityInPlay(s) && !s.isAlive();
    }

    /** DEPARTED = gone, not a station module, and named by no registry row ({@code null} = not departed). */
    static boolean departed(CombatEngineAPI engine, ShipAPI own, ShipAPI player, Set<ShipAPI> named, ShipAPI s) {
        return s != null && gone(engine, own, player, s) && !s.isStationModule() && !named.contains(s);
    }

    /**
     * A wing is departed when its source ship is null or DEPARTED by the full predicate ("its source ship is
     * released" in the design, so a dead station module's or a registry-named dead carrier's wing is KEPT) AND
     * every (non-null) member is departed.
     */
    static boolean wingDeparted(CombatEngineAPI engine, ShipAPI own, ShipAPI player, Set<ShipAPI> named,
            FighterWingAPI wing) {
        ShipAPI source = wing.getSourceShip();
        if (source != null && !departed(engine, own, player, named, source)) {
            return false;
        }
        for (ShipAPI m : membersOf(wing)) {
            if (!departed(engine, own, player, named, m)) {
                return false;
            }
        }
        return true;
    }

    /** The wing's members, nulls dropped (a fresh list; empty for a null list). */
    static List<ShipAPI> membersOf(FighterWingAPI wing) {
        List<ShipAPI> raw = wing.getWingMembers();
        List<ShipAPI> out = new ArrayList<>(raw == null ? 0 : raw.size());
        for (ShipAPI m : raw == null ? Collections.<ShipAPI>emptyList() : raw) {
            if (m != null) {
                out.add(m);
            }
        }
        return out;
    }

    /**
     * The strip-then-remove decision for one released entry's member (the order rule): true = the entry may
     * leave (a strip, an already-null fab, or a reserves member); false = the setter declined, the entry stays,
     * and {@link #declinedStrips} counts it.
     */
    boolean stripThenMayRemove(FleetMemberAPI member, Set<FleetMemberAPI> reserves) {
        if (OfficerLoadout.stripDepartedMember(member, reserves)) {
            return true;
        }
        declinedStrips++;
        return false;
    }

    /** The all-ever holder: strip-then-remove for each released entry, the reach's removal, then the counts. */
    private void removeEntries(CombatEngineAPI engine, List<Entry> ships, List<Entry> wings) {
        Set<FleetMemberAPI> reserves = reservesOf(engine);
        Set<Object> doomed = identitySet();
        Set<Object> doomedWings = identitySet();
        long bodies = 0L;
        for (Entry e : ships) {
            if (stripThenMayRemove(e.member, reserves)) {
                doomed.add(e.record);
                bodies++;
            }
        }
        for (Entry e : wings) {
            if (stripThenMayRemove(e.member, reserves)) {
                doomed.add(e.record);
                doomedWings.add(e.record);
                bodies += e.members.size();
            }
        }
        if (doomed.isEmpty()) {
            return;
        }
        EngineReach.remove(engine, 0, doomed, doomedWings);
        EngineReach.remove(engine, 1, doomed, doomedWings);
        releasedShips += bodies;
        releasedWings += doomedWings.size();
    }

    /** Both sides' reserves members, by identity (the reclaim census's own reserves source). */
    static Set<FleetMemberAPI> reservesOf(CombatEngineAPI engine) {
        Set<FleetMemberAPI> out = identitySet();
        for (int side = 0; side <= 1; side++) {
            CombatFleetManagerAPI mgr = engine.getFleetManager(side);
            List<FleetMemberAPI> reserve = mgr == null ? null : mgr.getReservesCopy();
            for (FleetMemberAPI m : reserve == null ? Collections.<FleetMemberAPI>emptyList() : reserve) {
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /** The census term (appended at the END of the window's census line; its reader matches the prefix). */
    String term() {
        return " released=" + releasedShips + "/" + releasedWings + " ledger=" + (shipLedger.size() + wingLedger.size())
                + " latched=" + latched;
    }

    /** The latched holders' bits ({@code 0..31}). */
    int latchedMask() {
        return latched;
    }

    private void latch(int bit, String holder, Throwable t) {
        faults++;
        if ((latched & bit) != 0) {
            return;
        }
        latched |= bit;
        // getName: an anonymous throwable's simple name is the empty string
        PilotWatchLog.warn("predict departed release latched holder=" + holder + " err=" + t.getClass().getName());
    }

    static <T> Set<T> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<T, Boolean>());
    }

    /** One all-ever entry as the API sees it; {@code record} = the engine's deployed record, opaque outside the reach. */
    static final class Entry {
        final Object record;
        /** A ship entry's body (null for a wing entry). */
        final ShipAPI ship;
        /** A wing entry's wing (null for a ship entry). */
        final FighterWingAPI wing;
        final FleetMemberAPI member;
        /** A released wing's members (non-null each), set when its ledger releases it; empty otherwise. */
        List<ShipAPI> members = Collections.emptyList();

        Entry(Object record, ShipAPI ship, FighterWingAPI wing, FleetMemberAPI member) {
            this.record = record;
            this.ship = ship;
            this.wing = wing;
            this.member = member;
        }
    }

    /** Last pass's departed set, by identity, held one window. */
    static final class TwoPassLedger<T> {
        private final Set<T> held = identitySet();

        /** The members of {@code departedNow} the previous pass also held = RELEASED (and no longer held); the rest
         *  are held for the next pass, and anything not departed now falls out. */
        Set<T> step(Collection<T> departedNow) {
            Set<T> released = identitySet();
            Set<T> next = identitySet();
            for (T t : departedNow) {
                if (held.contains(t)) {
                    released.add(t);
                } else {
                    next.add(t);
                }
            }
            held.clear();
            held.addAll(next);
            return released;
        }

        int size() {
            return held.size();
        }

        void clear() {
            held.clear();
        }
    }

    /**
     * The engine-typed reach, loaded lazily (the class-load law above). Compiled engine members:
     * {@code CombatFleetManager.getAllEverDeployed} (the LIVE list, not the copy), {@code .getDeployed},
     * and the deployed record's {@code getShipIfShip} and {@code getWingIfFighter}; every other call goes through an
     * API interface. An entry's {@code getShip()} is never called (on a leaderless wing it allocates a ship).
     */
    static final class EngineReach {
        private EngineReach() {
        }

        /** One side's all-ever walk: a wing entry by its wing, a ship entry by its ship (a shipless one skipped). */
        static void collect(CombatEngineAPI engine, int side, List<Entry> out) {
            CombatFleetManager mgr = (CombatFleetManager) engine.getFleetManager(side);
            List<CombatFleetManager.O0> ever = mgr == null ? null : mgr.getAllEverDeployed();
            if (ever == null) {
                return;
            }
            for (CombatFleetManager.O0 d : ever) {
                if (d == null) {
                    continue;
                }
                DeployedFleetMemberAPI api = d;
                if (api.isFighterWing()) {
                    FighterWingAPI wing = d.getWingIfFighter();
                    if (wing != null) {
                        out.add(new Entry(d, null, wing, api.getMember()));
                    }
                } else {
                    ShipAPI ship = d.getShipIfShip();
                    if (ship != null) {
                        out.add(new Entry(d, ship, null, api.getMember()));
                    }
                }
            }
        }

        /** One side's removal, by identity: the doomed records leave all-ever, the doomed wings the deployed set. */
        static void remove(CombatEngineAPI engine, int side, Set<Object> doomed, Set<Object> doomedWings) {
            CombatFleetManager mgr = (CombatFleetManager) engine.getFleetManager(side);
            if (mgr == null) {
                return;
            }
            Predicate<Object> isDoomed = doomed::contains;
            mgr.getAllEverDeployed().removeIf(isDoomed);
            if (!doomedWings.isEmpty()) {
                Predicate<Object> isDoomedWing = doomedWings::contains;
                mgr.getDeployed().removeIf(isDoomedWing);
            }
        }
    }
}
