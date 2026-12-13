package cc.starsector.server.runtime;

import cc.starsector.server.bridge.AutofireFollowProxy;
import cc.starsector.server.names.EngineSym;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * The server's autofire DECISION witness: a measurement instrument, default off
 * ({@code cc.measure.afDecide}). Per tick, per SEAT ship autofire mount, it prints what the
 * engine's autofire plugin has decided (the target kind and its wire id, plus, for the
 * engine's default plugin, the targeting state and the friendly-fire / ammo-conserve gate
 * bits) whenever that decision CHANGES, and a paired turret-facing sample every
 * {@value #PAIR_EVERY_TICKS} ticks. The client mod prints twin rows for the same mounts, so
 * an offline join of the two sizes how far the client's own autofire decisions drift from
 * the server's before any autofire-sync work is built on top of them.
 *
 * <p>Reads only; nothing is ever written to the engine. Three plugin methods are never
 * called: {@code shouldFire()} draws {@code Math.random()} (a call here would advance the
 * shared random stream and fork the deterministic re-sim), the target-validity check clears
 * a stale target, and the slew check is left out so the witness can never perturb the
 * decision it measures. The decision is
 * read off the PUBLIC API ({@code ShipAPI} / {@code WeaponGroupAPI} / {@code AutofireAIPlugin}
 * / {@code WeaponAPI} / {@code MissileAPI} interface {@link Method}s: the product compile sees
 * no game jars) and, for the default plugin class only, four private fields bound off the
 * engine name table (the {@code FoeAutofireGateSampler} arm idiom). Any other plugin class
 * (a mod's own) prints {@code ?} for those four. A gun wrapped for the follow mode is read
 * through the vanilla plugin it delegates to: the wrapper's own class is a JDK proxy class.
 *
 * <p>Row shapes (an offline joiner parses them; change them only together with it):
 * <pre>
 * npeer-serve af_decide tick=T round=R ship=S mount=M weapon=W kind=off|none|ship|missile id=I
 *     state=NAME|?|- ffl=0|1|?|- ffp=0|1|?|- cons=0|1|?|- turret=D.D[ mspec=SPEC] mode=FOLLOW|FREE
 * npeer-serve af_pair tick=T round=R ship=S mount=M turret=D.D
 * npeer-serve af_decide_witness armed|fail|disarmed|cap ...
 * </pre>
 * (one line each in the log). Value domains: {@code tick} = the sim tick ({@code >= 0});
 * {@code round} = the serve round ({@code >= 0}); {@code ship} = the seat ship's wire id
 * ({@code > 0}); {@code mount} = the ship's {@code getAllWeapons()} index ({@code >= 0}, the
 * per-ship space every wire mount ordinal rides); {@code id} = a ship target's wire id through
 * the position-id map pair (fighters included), or a missile target's stable id from the
 * binding, or {@code -1} when it does not resolve, when there is no target, or when the group
 * is off: an unresolved target is PRINTED as {@code -1}, never skipped, so the rows measure
 * how often the pick names something the wire cannot. {@code state} = the plugin's state enum
 * by ordinal, IDLE / TGT / FIRE (an out-of-range ordinal prints {@code ?<ordinal>}, a null
 * state {@code ?-1}, as the gate sampler prints it). {@code turret} = {@code getCurrAngle()}
 * in degrees, one decimal, unnormalized. {@code mspec} = the targeted missile's projectile
 * spec id, read only on a printed change. {@code mode} = {@code FOLLOW} when that gun's last
 * follow pass applied its row, {@code FREE} otherwise (an unwrapped gun included, and every
 * group that is not autofiring); it is the last field.
 *
 * <p>Print law: {@code af_decide} prints when (kind, id, state, ffl, ffp, cons) differs from
 * that mount's last key (turret and mode are NOT in the key); a group that is not autofiring prints
 * {@code kind=off} with every other decision field at its not-applicable value and its plugin
 * unread. {@code af_pair} prints for every autofiring mount on every tick whose
 * {@code simTick % PAIR_EVERY_TICKS == 0}. Each stream is capped at {@value #ROW_CAP_PER_ROUND}
 * rows a round (one {@code cap} row a round, at the first stream to cap); the counters
 * continue past the cap, and a capped mount's key still advances so a suppressed change is
 * counted once, not every tick. A row's text is built only when it prints.
 *
 * <p>Fail-soft: {@link #observe} never throws; {@value #FAIL_DISARM_AT} consecutive failed
 * ticks disarm the witness for the serve, with its own counter and latch, apart from the
 * autofire-target pick poll it rides beside. A weapon object at a (ship, mount) that differs
 * from the one last seen means the hull was swapped: that ship's keys are dropped and the
 * next poll re-prints from a clean baseline. Sim thread only (the binding's missile-id map is
 * sim-thread owned).
 *
 *
 */
final class SeatAutofireDecisionWitness {

    /** Consecutive failed ticks before the witness disarms for the serve. */
    static final int FAIL_DISARM_AT = 8;

    /** Row cap per stream ({@code af_decide}, {@code af_pair}) per round. */
    static final int ROW_CAP_PER_ROUND = 120_000;

    /** The {@code af_pair} turret-sample cadence, in sim ticks. */
    static final int PAIR_EVERY_TICKS = 10;

    static final byte KIND_OFF = 0;
    static final byte KIND_NONE = 1;
    static final byte KIND_SHIP = 2;
    static final byte KIND_MISSILE = 3;
    private static final String[] KIND_TEXT = {"off", "none", "ship", "missile"};

    static final byte BIT_0 = 0;
    static final byte BIT_1 = 1;
    /** The plugin is not the engine's default class: the gate field is unread. */
    static final byte BIT_UNREAD = 2;
    /** The group is not autofiring: the gate field does not apply. */
    static final byte BIT_NA = 3;
    private static final String[] BIT_TEXT = {"0", "1", "?", "-"};

    static final String STATE_UNREAD = "?";
    static final String STATE_NA = "-";
    private static final String[] STATE_NAMES = {"IDLE", "TGT", "FIRE"};

    private static final String P = "npeer-serve af_decide_witness";

    /** One mount's last decision key; {@code kind == -1} = never seen (the first poll prints). */
    static final class DecisionKey {
        byte kind = -1;
        long id;
        String state;
        byte ffl;
        byte ffp;
        byte cons;

        boolean matches(byte k, long i, String st, byte fl, byte fp, byte cn) {
            return kind == k && id == i && ffl == fl && ffp == fp && cons == cn
                    && (state == null ? st == null : state.equals(st));
        }

        void set(byte k, long i, String st, byte fl, byte fp, byte cn) {
            kind = k;
            id = i;
            state = st;
            ffl = fl;
            ffp = fp;
            cons = cn;
        }
    }

    /** One seat ship's mount table: the weapon objects seen at arm (identity) and their keys. */
    private static final class ShipState {
        final Object[] weapons;
        final DecisionKey[] keys;
        final IdentityHashMap<Object, Integer> mountByWeapon;

        ShipState(List<?> allWeapons) {
            int n = allWeapons.size();
            weapons = allWeapons.toArray();
            keys = new DecisionKey[n];
            mountByWeapon = new IdentityHashMap<>(n * 2);
            for (int i = 0; i < n; i++) {
                keys[i] = new DecisionKey();
                mountByWeapon.put(weapons[i], i);
            }
        }

        boolean sameWeapons(List<?> allWeapons) {
            if (allWeapons.size() != weapons.length) {
                return false;
            }
            for (int i = 0; i < weapons.length; i++) {
                if (allWeapons.get(i) != weapons[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    private final Map<Long, ShipState> shipByWireId = new HashMap<>();
    private final IdentityHashMap<Class<?>, Boolean> defaultPluginByClass = new IdentityHashMap<>();

    private Method getAllWeapons;
    private Method getWeaponGroupsCopy;
    private Method getWeaponsCopy;
    private Method getAIPlugins;
    private Method groupIsAutofiring;
    private Method getTargetShip;
    private Method getTargetMissile;
    private Method weaponGetId;
    private Method weaponGetCurrAngle;
    private Method missileGetProjectileSpecId;

    private Class<?> fieldsClass;
    private Field stateField;
    private Field ffLineField;
    private Field ffPathField;
    private Field conserveField;

    private boolean dead;
    private int failuresInARow;
    private long failures;
    private int round = Integer.MIN_VALUE;
    private boolean capPrinted;
    // per-round counters (reset at the round roll); every one keeps counting past the cap
    private long decideChanges;
    private long decideRows;
    private long pairDue;
    private long pairRows;
    // serve-lifetime counters
    private long unresolvedShipTargets;
    private long unresolvedMissileTargets;
    private long hullSwaps;

    /**
     * Per-tick poll; never throws. Ships enumerate from {@code positionShipIdByEngineShip}
     * filtered to {@code seatIdByWireId} keys (the map pair the autofire-target pick poll
     * takes); {@code missileStableId} maps a live missile to its stable id or {@code -1} and
     * never mints.
     */
    void observe(
            long simTick,
            int roundNow,
            Map<Long, Integer> seatIdByWireId,
            Map<Object, Long> positionShipIdByEngineShip,
            Map<Long, Long> entityIdByPositionShipId,
            ToLongFunction<Object> missileStableId) {
        if (dead) {
            return;
        }
        try {
            if (roundNow != round) {
                startRound(roundNow);
            }
            if (seatIdByWireId == null || seatIdByWireId.isEmpty()
                    || positionShipIdByEngineShip == null || positionShipIdByEngineShip.isEmpty()
                    || entityIdByPositionShipId == null) {
                return;
            }
            if (getTargetMissile == null) {
                armReflection();
                System.out.println(P + " armed tick=" + simTick + " round=" + roundNow
                        + " pair_every=" + PAIR_EVERY_TICKS + " cap=" + ROW_CAP_PER_ROUND);
            }
            boolean pairTick = simTick % PAIR_EVERY_TICKS == 0L;
            for (Map.Entry<Object, Long> byShip : positionShipIdByEngineShip.entrySet()) {
                Long wireId = entityIdByPositionShipId.get(byShip.getValue());
                if (wireId == null || !seatIdByWireId.containsKey(wireId)) {
                    continue;
                }
                pollShip(simTick, roundNow, wireId, byShip.getKey(), positionShipIdByEngineShip,
                        entityIdByPositionShipId, missileStableId, pairTick);
            }
            failuresInARow = 0;
        } catch (Throwable t) {
            noteFailure(simTick, roundNow, t);
        }
    }

    /**
     * Count one failed tick (also the caller's own catch around {@link #observe}); never
     * throws. The first failure of the serve prints once; {@link #FAIL_DISARM_AT} in a row
     * disarm the witness for the serve.
     */
    void noteFailure(long simTick, int roundNow, Throwable t) {
        failures++;
        failuresInARow++;
        String err = t == null ? "null" : t.getClass().getSimpleName();
        if (failures == 1L) {
            System.out.println(P + " fail tick=" + simTick + " round=" + roundNow + " err=" + err);
        }
        if (failuresInARow >= FAIL_DISARM_AT && !dead) {
            dead = true;
            System.out.println(P + " disarmed reason=failures tick=" + simTick
                    + " round=" + roundNow + " failures=" + failures + " err=" + err
                    + " decide_changes=" + decideChanges + " decide_rows=" + decideRows
                    + " pair_due=" + pairDue + " pair_rows=" + pairRows
                    + " unresolved_ship=" + unresolvedShipTargets
                    + " unresolved_missile=" + unresolvedMissileTargets
                    + " hull_swaps=" + hullSwaps);
        }
    }

    /** True once the witness has disarmed for the serve. */
    boolean disarmed() {
        return dead;
    }

    /** Decision changes this round, printed or past the cap ({@code >= 0}). */
    long decideChanges() {
        return decideChanges;
    }

    /** {@code af_decide} rows printed this round ({@code 0..ROW_CAP_PER_ROUND}). */
    long decideRows() {
        return decideRows;
    }

    /** {@code af_pair} samples due this round, printed or past the cap ({@code >= 0}). */
    long pairDue() {
        return pairDue;
    }

    /** {@code af_pair} rows printed this round ({@code 0..ROW_CAP_PER_ROUND}). */
    long pairRows() {
        return pairRows;
    }

    /** Ship targets read this serve that did not resolve to a wire id ({@code >= 0}). */
    long unresolvedShipTargets() {
        return unresolvedShipTargets;
    }

    /** Missile targets read this serve with no stable id in the binding ({@code >= 0}). */
    long unresolvedMissileTargets() {
        return unresolvedMissileTargets;
    }

    /** Seat-ship mount tables dropped because a mount's weapon object changed ({@code >= 0}). */
    long hullSwaps() {
        return hullSwaps;
    }

    private void startRound(int roundNow) {
        round = roundNow;
        shipByWireId.clear();
        capPrinted = false;
        decideChanges = 0L;
        decideRows = 0L;
        pairDue = 0L;
        pairRows = 0L;
    }

    private void pollShip(
            long simTick,
            int roundNow,
            long shipWireId,
            Object engineShip,
            Map<Object, Long> positionShipIdByEngineShip,
            Map<Long, Long> entityIdByPositionShipId,
            ToLongFunction<Object> missileStableId,
            boolean pairTick) throws Exception {
        List<?> allWeapons = (List<?>) getAllWeapons.invoke(engineShip);
        if (allWeapons == null || allWeapons.isEmpty()) {
            return;
        }
        ShipState ship = shipByWireId.get(shipWireId);
        if (ship == null || !ship.sameWeapons(allWeapons)) {
            if (ship != null) {
                hullSwaps++;
            }
            ship = new ShipState(allWeapons);
            shipByWireId.put(shipWireId, ship);
        }
        for (Object group : (List<?>) getWeaponGroupsCopy.invoke(engineShip)) {
            List<?> weapons = (List<?>) getWeaponsCopy.invoke(group);
            List<?> plugins = (List<?>) getAIPlugins.invoke(group);
            boolean autofiring = (Boolean) groupIsAutofiring.invoke(group);
            for (int i = 0; i < weapons.size() && i < plugins.size(); i++) {
                Object listed = plugins.get(i);
                if (listed == null) {
                    continue;
                }
                // Every decision is read off the vanilla
                // delegate of a gun wrapped for the follow mode: the wrapper's class is a JDK proxy
                // class, so without the unwrap the class check answers false and the four fields
                // print ? on every followed gun.
                Object plugin = AutofireFollowProxy.delegateOf(listed);
                Object weapon = weapons.get(i);
                Integer mountIndex = ship.mountByWeapon.get(weapon);
                if (mountIndex == null) {
                    continue;
                }
                int mount = mountIndex;
                DecisionKey key = ship.keys[mount];
                if (!autofiring) {
                    if (!key.matches(KIND_OFF, -1L, STATE_NA, BIT_NA, BIT_NA, BIT_NA)) {
                        key.set(KIND_OFF, -1L, STATE_NA, BIT_NA, BIT_NA, BIT_NA);
                        decideChange(simTick, roundNow, shipWireId, mount, weapon, key, null, false);
                    }
                    continue;
                }
                byte kind;
                long id;
                Object missile = getTargetMissile.invoke(plugin);
                if (missile != null) {
                    kind = KIND_MISSILE;
                    id = missileStableId == null ? -1L : missileStableId.applyAsLong(missile);
                    if (id == -1L) {
                        unresolvedMissileTargets++;
                    }
                } else {
                    Object targetShip = getTargetShip.invoke(plugin);
                    if (targetShip != null) {
                        kind = KIND_SHIP;
                        Long positionId = positionShipIdByEngineShip.get(targetShip);
                        Long wireId = positionId == null
                                ? null : entityIdByPositionShipId.get(positionId);
                        if (wireId == null) {
                            id = -1L;
                            unresolvedShipTargets++;
                        } else {
                            id = wireId;
                        }
                    } else {
                        kind = KIND_NONE;
                        id = -1L;
                    }
                }
                String state;
                byte ffl;
                byte ffp;
                byte cons;
                Class<?> pluginClass = plugin.getClass();
                if (isDefaultPlugin(pluginClass)) {
                    if (fieldsClass != pluginClass) {
                        bindFields(pluginClass);
                    }
                    Enum<?> stateValue = (Enum<?>) stateField.get(plugin);
                    state = stateName(stateValue == null ? -1 : stateValue.ordinal());
                    ffl = bit(ffLineField.getBoolean(plugin));
                    ffp = bit(ffPathField.getBoolean(plugin));
                    cons = bit(conserveField.getBoolean(plugin));
                } else {
                    state = STATE_UNREAD;
                    ffl = BIT_UNREAD;
                    ffp = BIT_UNREAD;
                    cons = BIT_UNREAD;
                }
                if (!key.matches(kind, id, state, ffl, ffp, cons)) {
                    key.set(kind, id, state, ffl, ffp, cons);
                    decideChange(simTick, roundNow, shipWireId, mount, weapon, key, missile,
                            AutofireFollowProxy.lastPassFollowed(listed));
                }
                if (pairTick) {
                    pairDue++;
                    if (pairRows < ROW_CAP_PER_ROUND) {
                        pairRows++;
                        float turret = ((Number) weaponGetCurrAngle.invoke(weapon)).floatValue();
                        System.out.println(pairRow(simTick, roundNow, shipWireId, mount, turret));
                    } else {
                        capOnce(simTick, roundNow, "pair");
                    }
                }
            }
        }
    }

    private void decideChange(long simTick, int roundNow, long shipWireId, int mount,
            Object weapon, DecisionKey key, Object missile, boolean followed) throws Exception {
        decideChanges++;
        if (decideRows >= ROW_CAP_PER_ROUND) {
            capOnce(simTick, roundNow, "decide");
            return;
        }
        decideRows++;
        Object weaponId = weaponGetId.invoke(weapon);
        float turret = ((Number) weaponGetCurrAngle.invoke(weapon)).floatValue();
        String mspec = null;
        if (missile != null) {
            Object spec = missileGetProjectileSpecId.invoke(missile);
            mspec = spec == null || spec.toString().isEmpty() ? "?" : spec.toString();
        }
        System.out.println(decideRow(simTick, roundNow, shipWireId, mount,
                weaponId == null ? "?" : weaponId.toString(), key.kind, key.id, key.state,
                key.ffl, key.ffp, key.cons, turret, mspec, followed));
    }

    private void capOnce(long simTick, int roundNow, String stream) {
        if (capPrinted) {
            return;
        }
        capPrinted = true;
        System.out.println(P + " cap tick=" + simTick + " round=" + roundNow + " stream=" + stream
                + " cap=" + ROW_CAP_PER_ROUND);
    }

    private boolean isDefaultPlugin(Class<?> pluginClass) {
        Boolean verdict = defaultPluginByClass.get(pluginClass);
        if (verdict == null) {
            verdict = EngineSym.AF_PLUGIN_CLASS.names(pluginClass);
            defaultPluginByClass.put(pluginClass, verdict);
        }
        return verdict;
    }

    /** The four gate fields, each bound by name, descriptor and static bit off the name table. */
    private void bindFields(Class<?> pluginClass) throws Exception {
        Field st = EngineSym.AF_STATE_FIELD.field(pluginClass);
        Field fl = EngineSym.AF_FF_LINE_FIELD.field(pluginClass);
        Field fp = EngineSym.AF_FF_PATH_FIELD.field(pluginClass);
        Field cn = EngineSym.AF_CONSERVE_FIELD.field(pluginClass);
        st.setAccessible(true);
        fl.setAccessible(true);
        fp.setAccessible(true);
        cn.setAccessible(true);
        stateField = st;
        ffLineField = fl;
        ffPathField = fp;
        conserveField = cn;
        fieldsClass = pluginClass;
    }

    /** Resolve the poll {@link Method}s off the PUBLIC API interfaces once. */
    private void armReflection() throws Exception {
        Class<?> shipApi = Class.forName("com.fs.starfarer.api.combat.ShipAPI");
        Class<?> groupApi = Class.forName("com.fs.starfarer.api.combat.WeaponGroupAPI");
        Class<?> autofireApi = Class.forName("com.fs.starfarer.api.combat.AutofireAIPlugin");
        Class<?> weaponApi = Class.forName("com.fs.starfarer.api.combat.WeaponAPI");
        Class<?> missileApi = Class.forName("com.fs.starfarer.api.combat.MissileAPI");
        getAllWeapons = shipApi.getMethod("getAllWeapons");
        getWeaponGroupsCopy = shipApi.getMethod("getWeaponGroupsCopy");
        getWeaponsCopy = groupApi.getMethod("getWeaponsCopy");
        getAIPlugins = groupApi.getMethod("getAIPlugins");
        groupIsAutofiring = groupApi.getMethod("isAutofiring");
        getTargetShip = autofireApi.getMethod("getTargetShip");
        weaponGetId = weaponApi.getMethod("getId");
        weaponGetCurrAngle = weaponApi.getMethod("getCurrAngle");
        missileGetProjectileSpecId = missileApi.getMethod("getProjectileSpecId");
        // last: a non-null handle here is the armed flag
        getTargetMissile = autofireApi.getMethod("getTargetMissile");
    }

    static byte bit(boolean b) {
        return b ? BIT_1 : BIT_0;
    }

    /** The state enum by ordinal, printed exactly as the gate sampler's {@code st=} prints it. */
    static String stateName(int ordinal) {
        return ordinal >= 0 && ordinal < STATE_NAMES.length ? STATE_NAMES[ordinal] : "?" + ordinal;
    }

    /** Degrees to one decimal, half away from zero, without a formatter ({@code -0.0} prints {@code 0.0}). */
    static String turretText(float degrees) {
        if (Float.isNaN(degrees) || Float.isInfinite(degrees)) {
            return "?";
        }
        long tenths = Math.round(Math.abs((double) degrees) * 10.0);
        StringBuilder sb = new StringBuilder(10);
        if (degrees < 0f && tenths != 0L) {
            sb.append('-');
        }
        return sb.append(tenths / 10L).append('.').append(tenths % 10L).toString();
    }

    static String decideRow(long simTick, int roundNow, long shipWireId, int mount,
            String weaponId, byte kind, long id, String state, byte ffl, byte ffp, byte cons,
            float turret, String mspec, boolean followed) {
        StringBuilder sb = new StringBuilder(176)
                .append("npeer-serve af_decide tick=").append(simTick)
                .append(" round=").append(roundNow)
                .append(" ship=").append(shipWireId)
                .append(" mount=").append(mount)
                .append(" weapon=").append(weaponId)
                .append(" kind=").append(KIND_TEXT[kind])
                .append(" id=").append(id)
                .append(" state=").append(state)
                .append(" ffl=").append(BIT_TEXT[ffl])
                .append(" ffp=").append(BIT_TEXT[ffp])
                .append(" cons=").append(BIT_TEXT[cons])
                .append(" turret=").append(turretText(turret));
        if (mspec != null) {
            sb.append(" mspec=").append(mspec);
        }
        sb.append(followed ? " mode=FOLLOW" : " mode=FREE");
        return sb.toString();
    }

    static String pairRow(long simTick, int roundNow, long shipWireId, int mount, float turret) {
        return "npeer-serve af_pair tick=" + simTick + " round=" + roundNow
                + " ship=" + shipWireId + " mount=" + mount + " turret=" + turretText(turret);
    }
}
