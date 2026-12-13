package cc.starsector.server.bridge;

import cc.starsector.server.runtime.AutofireFollowBlock;
import cc.starsector.server.runtime.ShipNetworkIdRegistry;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * The autofire follow's production {@link AutofireFollowProxy.BodyResolve}: a row's target wire id answered BY KIND
 * with the engine body the kit named. A ship row ({@code KIND_SHIP}) resolves only to a ship or fighter on the
 * engine's roster list, a missile row ({@code KIND_MISSILE}) only to a missile on the engine's live missile list. Any
 * other kind, an id no listed body holds, a body that left its list and a missile with no wire id yet answer null,
 * which the follow step counts as unresolved and leaves the gun free.
 *
 * <p>WHY an index: the step asks once per followed gun per pass (a seat re-asserts at most its cap of guns a tick),
 * and no existing read answers a wire id with a body for every ship: the binding's seat map holds seat hulls only and
 * its fallback is a list-position read, another id space. So each tier (ships and fighters; missiles) is one
 * open-addressing table from wire id to body, rebuilt AT MOST once a sim tick, on the first lookup of ITS kind in that
 * tick: a tick with no lookup walks nothing, a tick with only ship rows never walks the missile list, and every
 * fast-time pass of one tick reuses that tick's tables. A tick that differs from a tier's stamp (the next tick, or a
 * re-simulated earlier one) rebuilds it, and the walk order and content depend only on the engine's lists, so a
 * re-sim rebuilds the same index. A body that leaves its list after this tick's build still answers until the next
 * tick; the follow's fence and vanilla's own validity test run on it before any use.
 *
 * <p>THE ID SPACE, both ends (the same id). Ships and fighters: the server's wire id is the round's ship registry id
 * of the ship's TRIMMED engine id, the key and call the snapshot and the engine-born growth rows publish (seat hulls
 * hold the reserved band, and a seat's id re-points onto each fresh hull); the kit sends back the id it read for that
 * ship off the snapshot. The index only READS the registry: a listed ship it never interned is skipped, never minted,
 * so no id the wire never carried can answer. Missiles: the binding's server-lifetime missile id, minted once by the
 * missile read that publishes the snapshot record, read here through its non-minting peek; an unminted missile is
 * skipped. An id past a positive i32 is skipped on both tiers (the kit never sends one as a row id).
 *
 *
 * <p>Judges id, kind and list membership ONLY: hulk, side, phase, range and validity are the fence's, so no
 * liveness read is made here.
 *
 * <p>COST (sim thread only; nothing here allocates in steady state). A lookup = one clock read, a hash and a short
 * linear probe over int keys. A ship-tier rebuild = one registry read and one list read, then per listed body one
 * engine-id read (a reflective call on the live engine), a trim and a hash-map get; a missile-tier rebuild = one
 * reflective list read, then per listed missile one identity-map peek. A rebuild clears only the slots the last
 * build filled; the arrays grow only when a list outgrows them. {@link #rebuilds()} and {@link #bodiesWalked()} let
 * a round line read that cost.
 *
 * <p>FAILURE: a seam that throws during a rebuild leaves that tier empty for the rest of the tick (every lookup of
 * that kind null), counts {@link #failedRebuilds()}, prints ONE line the first time for this resolver (the
 * exception's class name, never its message) and the next tick retries; a {@link VirtualMachineError} is rethrown.
 *
 *
 */
public final class AutofireFollowBodyResolve implements AutofireFollowProxy.BodyResolve {

    /** Bodies a tier holds before its first growth; its table holds twice as many slots (load at most one half). */
    public static final int FIRST_TIER_BODIES = 32;

    /** A list longer than this is refused (a failed rebuild), so the table size never overflows an int. */
    private static final int MAX_TIER_BODIES = 1 << 28;
    private static final long NEVER = Long.MIN_VALUE;
    private static final Object[] NO_ARGS = new Object[0];

    /** The engine list a tier walks: read once per rebuild, walked by index, never mutated or kept past the walk. */
    public interface ListRead {
        List<?> read() throws Throwable;
    }

    /** A listed ship's engine id as the engine answers it, untrimmed; null (not a string) = the ship is skipped. */
    public interface KeyRead {
        String keyOf(Object ship) throws Throwable;
    }

    /** A listed missile's server wire id, never minting one; {@code -1} = none yet, the missile is skipped. */
    public interface IdPeek {
        long idOf(Object missile) throws Throwable;
    }

    private final ListRead ships;
    private final KeyRead shipKey;
    private final Supplier<ShipNetworkIdRegistry> registry;
    private final ListRead missiles;
    private final IdPeek missileId;
    private final AutofireFollowProxy.SimClock clock;
    private final Tier shipTier = new Tier();
    private final Tier missileTier = new Tier();
    private long rebuilds;
    private long bodiesWalked;
    private long failedRebuilds;
    private boolean failurePrinted;

    /**
     * The game-free constructor over narrow read seams; touches none of them.
     *
     * @param ships     the roster list of ships and fighters (the snapshot's own ship list)
     * @param shipKey   a listed ship's engine id
     * @param registry  the round's ship registry, asked at EVERY ship-tier rebuild (a round's registry may be minted
     *                  after its resolver); null at a rebuild = a failed rebuild
     * @param missiles  the engine's live missile list
     * @param missileId a listed missile's wire id peek
     * @param clock     the sim tick a lookup runs in
     */
    public AutofireFollowBodyResolve(ListRead ships, KeyRead shipKey, Supplier<ShipNetworkIdRegistry> registry,
            ListRead missiles, IdPeek missileId, AutofireFollowProxy.SimClock clock) {
        this.ships = Objects.requireNonNull(ships, "af_resolve_ships");
        this.shipKey = Objects.requireNonNull(shipKey, "af_resolve_ship_key");
        this.registry = Objects.requireNonNull(registry, "af_resolve_registry");
        this.missiles = Objects.requireNonNull(missiles, "af_resolve_missiles");
        this.missileId = Objects.requireNonNull(missileId, "af_resolve_missile_id");
        this.clock = Objects.requireNonNull(clock, "af_resolve_clock");
    }

    /**
     * The live resolver over the engine binding: ONE a round, shared by every seat of the round. Ships = the
     * binding's roster list (the list the snapshot keys), each ship's engine id through a {@code getId} handle bound
     * lazily on the first listed ship's class; missiles = the engine's own live missile list through a
     * {@code getMissiles} handle bound lazily on the engine's class, each through the binding's non-minting id peek
     * (never the binding's minting missile reads, which would hand out and prune ids off the wire's cadence). Running
     * this touches no engine state: a binding whose seams are unbound only fails a rebuild, and no rebuild runs while
     * no row asks.
     *
     * @param registry the round's ship registry, read at each ship-tier rebuild (never captured here)
     */
    public static AutofireFollowBodyResolve live(EngineCombatBinding binding,
            Supplier<ShipNetworkIdRegistry> registry, AutofireFollowProxy.SimClock clock) {
        LiveSeams seams = new LiveSeams(Objects.requireNonNull(binding, "af_resolve_binding"));
        return new AutofireFollowBodyResolve(binding::rosterShipList, seams::shipKey, registry, seams::missiles,
                binding::missileStableIdOrMinus1, clock);
    }

    @Override
    public Object bodyFor(int wireId, int rowKind) {
        Tier tier;
        if (rowKind == AutofireFollowBlock.KIND_SHIP) {
            tier = shipTier;
        } else if (rowKind == AutofireFollowBlock.KIND_MISSILE) {
            tier = missileTier;
        } else {
            return null;
        }
        if (wireId <= 0) {
            return null;
        }
        long tick = clock.simTick();
        if (tick != tier.builtTick) {
            rebuild(tier, tick);
        }
        return tier.get(wireId);
    }

    /** Tier builds attempted (each walks its list once; failed ones included). */
    public long rebuilds() {
        return rebuilds;
    }

    /** List entries visited by every rebuild (skipped entries included). */
    public long bodiesWalked() {
        return bodiesWalked;
    }

    /** Rebuilds that threw: that tier answered null for the rest of its tick. */
    public long failedRebuilds() {
        return failedRebuilds;
    }

    private void rebuild(Tier tier, long tick) {
        tier.clear();
        tier.builtTick = tick;
        rebuilds++;
        boolean shipSide = tier == shipTier;
        try {
            if (shipSide) {
                fillShips(tier);
            } else {
                fillMissiles(tier);
            }
        } catch (VirtualMachineError fatal) {
            tier.clear();
            throw fatal;
        } catch (Throwable failure) {
            tier.clear();
            failedRebuilds++;
            if (!failurePrinted) {
                failurePrinted = true;
                System.out.println("autofire-follow resolve rebuild FAILED (that kind unresolved this tick; later"
                        + " failures counted, not printed) tier=" + (shipSide ? "ship" : "missile")
                        + " first=" + failure.getClass().getName());
            }
        }
    }

    private void fillShips(Tier tier) throws Throwable {
        ShipNetworkIdRegistry ids = registry.get();
        if (ids == null) {
            throw new IllegalStateException("af_resolve_no_registry");
        }
        List<?> list = ships.read();
        int n = list.size();
        tier.ensure(n);
        for (int i = 0; i < n; i++) {
            bodiesWalked++;
            Object ship = list.get(i);
            if (ship == null) {
                continue;
            }
            String key = shipKey.keyOf(ship);
            if (key == null) {
                continue;
            }
            key = key.trim();
            if (key.isEmpty()) {
                continue;
            }
            Long id = ids.networkIdForOrNull(key);
            if (id != null) {
                tier.put(id.longValue(), ship);
            }
        }
    }

    private void fillMissiles(Tier tier) throws Throwable {
        List<?> list = missiles.read();
        int n = list.size();
        tier.ensure(n);
        for (int i = 0; i < n; i++) {
            bodiesWalked++;
            Object missile = list.get(i);
            if (missile != null) {
                tier.put(missileId.idOf(missile), missile);
            }
        }
    }

    /**
     * One kind's table: open addressing with linear probing over int wire ids (0 = an empty slot; a wire id is
     * {@code > 0}), a power-of-two size at least twice the bodies it holds, and the list of slots the last build
     * filled so a clear costs that build's size. The first body listed under an id keeps it (an id is unique per
     * body in both id spaces).
     */
    private static final class Tier {
        private int[] keys = new int[2 * FIRST_TIER_BODIES];
        private Object[] bodies = new Object[2 * FIRST_TIER_BODIES];
        private int[] filled = new int[FIRST_TIER_BODIES];
        private int count;
        private long builtTick = NEVER;

        void clear() {
            for (int i = 0; i < count; i++) {
                int slot = filled[i];
                keys[slot] = 0;
                bodies[slot] = null;
            }
            count = 0;
        }

        /** Called on a cleared tier: grows (allocates) only when {@code n} bodies outgrow the table. */
        void ensure(int n) {
            if (n <= filled.length) {
                return;
            }
            if (n > MAX_TIER_BODIES) {
                throw new IllegalStateException("af_resolve_list_too_long");
            }
            int half = Integer.highestOneBit(n - 1) << 1;
            keys = new int[2 * half];
            bodies = new Object[2 * half];
            filled = new int[half];
        }

        void put(long wireId, Object body) {
            if (wireId < 1L || wireId > Integer.MAX_VALUE) {
                return;
            }
            int id = (int) wireId;
            int mask = keys.length - 1;
            int slot = slotOf(id, mask);
            while (keys[slot] != 0) {
                if (keys[slot] == id) {
                    return;
                }
                slot = (slot + 1) & mask;
            }
            keys[slot] = id;
            bodies[slot] = body;
            filled[count++] = slot;
        }

        Object get(int id) {
            int mask = keys.length - 1;
            int slot = slotOf(id, mask);
            while (true) {
                int k = keys[slot];
                if (k == id) {
                    return bodies[slot];
                }
                if (k == 0) {
                    return null;
                }
                slot = (slot + 1) & mask;
            }
        }

        private static int slotOf(int id, int mask) {
            int h = id * 0x9E3779B9;
            return (h ^ (h >>> 16)) & mask;
        }
    }

    /**
     * The live engine reads behind {@link #live}: handles bound on first use from the live object's own class and
     * re-bound only for an object outside the bound handle's class; every engine throw is unwrapped to its own cause
     * (so a {@link VirtualMachineError} inside the engine still escapes the rebuild).
     */
    private static final class LiveSeams {
        private final EngineCombatBinding binding;
        private Method getId;
        private Method getMissiles;

        LiveSeams(EngineCombatBinding binding) {
            this.binding = binding;
        }

        String shipKey(Object ship) throws Throwable {
            Method m = getId;
            if (m == null || !m.getDeclaringClass().isInstance(ship)) {
                m = OpenHandles.open(ship.getClass().getMethod("getId"));
                getId = m;
            }
            Object value = call(m, ship);
            return value instanceof String ? (String) value : null;
        }

        List<?> missiles() throws Throwable {
            Object engine = binding.engine;
            if (engine == null) {
                throw new IllegalStateException("af_resolve_no_engine");
            }
            Method m = getMissiles;
            if (m == null || !m.getDeclaringClass().isInstance(engine)) {
                m = OpenHandles.open(engine.getClass().getMethod("getMissiles"));
                getMissiles = m;
            }
            Object value = call(m, engine);
            if (!(value instanceof List)) {
                throw new IllegalStateException("af_resolve_missiles_not_a_list");
            }
            return (List<?>) value;
        }

        private static Object call(Method m, Object receiver) throws Throwable {
            try {
                return m.invoke(receiver, NO_ARGS);
            } catch (InvocationTargetException thrown) {
                Throwable cause = thrown.getCause();
                throw cause != null ? cause : thrown;
            }
        }
    }
}
