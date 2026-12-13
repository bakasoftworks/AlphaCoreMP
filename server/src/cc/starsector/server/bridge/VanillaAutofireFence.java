package cc.starsector.server.bridge;

import cc.starsector.server.names.EngineSym;
import cc.starsector.server.runtime.AutofireFollowBlock;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Vanilla's per-candidate autofire clauses, transcribed one for one: the rule set behind the autofire follow's
 * {@link AutofireFollowFence}.
 *
 * <p>
 *
 * <p>WHY: a follow row is client input, so a modified client may name any body for any gun. This class is the
 * follow's security bound: the server re-points a gun only at a body that vanilla's autofire plugin could itself have
 * picked for that gun at that moment. For one gun and one candidate it answers {@link #PASS} or the code of the FIRST
 * clause that refuses, in vanilla's line order; a refusal leaves the gun free (vanilla's own pick, exactly the
 * behaviour without the follow) and the caller counts it by clause. NO SLACK: no clause is widened, padded or given a
 * tolerance; the two arc pads below are vanilla's own. NO STATE: the answer is a function of the live bodies and the
 * plugin's firing time; the instance holds only the two engine handles and the firing-time reader, and the static
 * per-class member lookups never change an answer.
 *
 * <p>The clauses, in the order they run (a code is vanilla's clause number; the constants say what each tests):
 * <ul>
 * <li>Missile row: {@link #CLAUSE_NOT_A_MISSILE_SCAN_GUN} first, then 19, 20, 21, 22, 24. Clause 5 adds no test of
 *     its own on a missile row: whether a ships-barred gun reaches a missile scan is the first clause's question.</li>
 * <li>Ship or fighter row: 5, 7, 9, 10, 11, 12, 13, 14, 15, 24.</li>
 * </ul>
 * {@code ownShip} stands where vanilla reads the gun's own ship (the plugin's ship, which is the weapon's ship);
 * clause 24's owner test reads {@code weapon.getShip()} itself, as vanilla's does.
 *
 * <p>NOT transcribed, on purpose:
 * <ul>
 * <li>the two scan boxes (clauses 8 and 18: vanilla's grid queries around the origin that gather the bodies a scan
 *     looks at) and the two choice rules (clause 16: the ship's selected target, else the least turret turn; clause
 *     23: a uniform pick among the surviving missiles). They gather and choose among eligible bodies; here the row
 *     names the body, so the choice is the row's.</li>
 * <li>vanilla's selected-target switch. It tests only range and arc (the arc measured from
 *     the ship centre), so a gun on its ship's selected target can pass there and still be refused here (a STRIKE
 *     gun on a frigate or a fighter by clause 10 or 12, an arc edge by clause 15): the gun stays free, counted. A
 *     known gap, kept.</li>
 * </ul>
 * Clause 0 (the gun is usable) and clause 6 (missiles first) are the follow's own checks before it asks; clause 25
 * (on target) and vanilla's own validity test (clause 24 again) still run at vanilla's promote after the re-point.
 * Vanilla's validity test also clears its own target when the target expired; this class writes nothing.
 *
 * <p>THE LEAD (clauses 15, 21 and 22 test the body's lead point, not its centre) is vanilla's own public lead route
 * ({@code CombatEngineAPI.getAimPointWithLeadForAutofire}) fed the accuracy vanilla's private lead call derives: the
 * ship's aim accuracy, reduced by the plugin's lead input over 15 and floored at 1, then the weapon's autofire
 * accuracy bonus subtracted and floored at 1. The public route then reduces nothing more: vanilla's two lead inputs
 * rest at zero between its own calls.
 *
 * The lead input is 10000 for a point-defense gun whose ship has the
 * {@code pd_best_target_leading} stat, else the plugin's own firing time on its current target, read through
 * {@link FiringTimeReader} (live: {@link #liveFiringTime()}); like vanilla, it is read
 * only when a clause needs the lead.
 *
 * <p>REACH: server sources compile without the game jar, so every engine member is a public API member called by
 * reflection. A method is looked up by name and arity on the PUBLIC INTERFACES the receiver's class implements
 * (transitively), never on the receiver's own class, which can be non-public (the live settings object is an
 * anonymous class). Overloads of one arity are told apart by the arguments' runtime types, the most specific
 * applicable one winning, as the compiler picks. A vector is read through the public float fields {@code x} and
 * {@code y} of its public class. An enum result compares by {@code name()}; a hint argument is the constant of that
 * name in {@code hasAIHint}'s own parameter enum (the hints are pure reads, all ten read once per call). The same
 * path serves the live engine and game-free stand-ins: public interfaces declaring the same names and a public
 * vector class. A reflective failure is rethrown unchecked with its cause; nothing is caught and kept (the follow's
 * own guard counts a throw and leaves the gun free).
 *
 * <p>COST AND DETERMINISM: the follow asks only at a re-assert, never every tick. One
 * call makes at most about 65 reflective invokes (ten of them the hint reads) and 8 vector field reads, boxes about
 * fifteen floats and allocates about a dozen small argument arrays; the slot position and the lead each return a new
 * vector. It draws no random number: the lead solve, the targeting radius and the fast angle draw none.
 *
 */
public final class VanillaAutofireFence implements AutofireFollowFence {

    /**
     * A ships-barred point-defense gun ({@code PD_ONLY} without {@code ANTI_FTR}) scans no ships.
     *
     */
    public static final int CLAUSE_5_POINT_DEFENSE_ONLY = 5;

    /**
     * The point-defense low-ammo rule: a regenerating PD gun low on ammo scans no ships (fighters only with {@code
     * ANTI_FTR}).
     */
    public static final int CLAUSE_7_POINT_DEFENSE_LOW_AMMO = 7;

    /**
     * Not a ship candidate: a friend, untargetable, hidden by fog (a drone sees through it), a shuttle pod, or neither
     * fighter nor drone for a fighters-only gun.
     */
    public static final int CLAUSE_9_SHIP_NOT_A_CANDIDATE = 9;

    /**
     * A fighter (fighter collision class) refused by a STRIKE gun without PD, PD_ONLY or ANTI_FTR.
     *
     */
    public static final int CLAUSE_10_STRIKE_VS_FIGHTER = 10;

    /**
     * A fighter refused by an ammo-using missile weapon without DO_NOT_AIM, PD, PD_ONLY or ANTI_FTR.
     *
     */
    public static final int CLAUSE_11_MISSILE_WEAPON_VS_FIGHTER = 11;

    /**
     * A frigate that is not a station module refused by a STRIKE gun without USE_VS_FRIGATES.
     */
    public static final int CLAUSE_12_STRIKE_VS_FRIGATE = 12;

    /** A friend, a hulk, or the neutral owner (tested again by vanilla). */
    public static final int CLAUSE_13_SHIP_FRIEND_HULK_OR_NEUTRAL = 13;

    /** Range to the ship's current location, no pad. */
    public static final int CLAUSE_14_SHIP_OUT_OF_RANGE = 14;

    /**
     * The ship's lead point outside the slot arc plus vanilla's own size pad (DO_NOT_AIM passes).
     *
     */
    public static final int CLAUSE_15_SHIP_OUT_OF_ARC = 15;

    /** A missile with no collision class, or a friendly one. */
    public static final int CLAUSE_19_MISSILE_UNHITTABLE_OR_FRIENDLY = 19;

    /** A flare, on a gun or ship that ignores flares. */
    public static final int CLAUSE_20_FLARE_IGNORED = 20;

    /** Range to the missile's lead point, no pad. */
    public static final int CLAUSE_21_MISSILE_OUT_OF_RANGE = 21;

    /**
     * The missile's lead point outside the slot arc plus vanilla's own 15 degrees, from the ship centre (DO_NOT_AIM
     * passes).
     */
    public static final int CLAUSE_22_MISSILE_OUT_OF_ARC = 22;

    /**
     * Vanilla's validity test: a hulk (ships), removed, neutral or friendly owner, hidden by fog, or expired.
     *
     */
    public static final int CLAUSE_24_NOT_VALID = 24;

    /** Vanilla's owner id for a body of no side. */
    private static final int NEUTRAL_OWNER = 100;

    /**
     * The divisor of the lead input in vanilla's accuracy reduction (a constant vanilla never writes).
     *
     */
    private static final float ACCURACY_DIVISOR = 15.0f;

    /** The lead input for a point-defense gun whose ship has the best-target-leading stat. */
    private static final float PD_BEST_LEADING_INPUT = 10000.0f;

    /**
     * Reads one gun's lead input off its own vanilla autofire plugin: the plugin's firing-time value on its current
     * target (vanilla resets it at every target change). An unreadable value THROWS, never a silent 0.
     */
    @FunctionalInterface
    public interface FiringTimeReader {
        /** @param plugin the gun's own vanilla autofire plugin, never null */
        float firingTime(Object plugin);
    }

    /** The live reader: the plugin's private firing-time field, named by {@link EngineSym#AF_FIRING_TIME_FIELD}. */
    public static FiringTimeReader liveFiringTime() {
        return LiveFiringTime.INSTANCE;
    }

    private final Object engine;
    private final Object settings;
    private final FiringTimeReader firingTime;

    /**
     * @param combatEngine the round's {@code CombatEngineAPI} (fog of war, the lead route)
     * @param settings     the game's {@code SettingsAPI} (the targeting radius, the fast angle)
     * @param firingTime   the plugin firing-time reader ({@link #liveFiringTime()} on the live engine)
     */
    public VanillaAutofireFence(Object combatEngine, Object settings, FiringTimeReader firingTime) {
        this.engine = Objects.requireNonNull(combatEngine, "combatEngine");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.firingTime = Objects.requireNonNull(firingTime, "firingTime");
    }

    /**
     * @throws IllegalArgumentException a row kind other than ship or missile (a caller bug: the unknown-missile kind
     *                                  never reaches the fence)
     */
    @Override
    public int refusingClause(Object weapon, Object ownShip, Object candidate, int rowKind, Object plugin) {
        if (rowKind != AutofireFollowBlock.KIND_SHIP && rowKind != AutofireFollowBlock.KIND_MISSILE) {
            throw new IllegalArgumentException("fence row kind " + rowKind + " is neither ship nor missile");
        }
        Objects.requireNonNull(weapon, "weapon");
        Objects.requireNonNull(ownShip, "ownShip");
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(plugin, "plugin");
        int hints = hints(weapon);
        return rowKind == AutofireFollowBlock.KIND_MISSILE
                ? missileRow(weapon, ownShip, candidate, plugin, hints)
                : shipRow(weapon, ownShip, candidate, plugin, hints);
    }

    /** The ship scan's clauses, then validity. */
    private int shipRow(Object w, Object s, Object t, Object plugin, int hints) {
        // Clause 5
        boolean shipsBarred = has(hints, H_PD_ONLY) && !has(hints, H_ANTI_FTR);
        boolean fightersOnly = has(hints, H_PD_ONLY) && has(hints, H_ANTI_FTR);
        if (shipsBarred) {
            return CLAUSE_5_POINT_DEFENSE_ONLY;
        }
        // Clause 7
        if (lowAmmo(w, hints)) {
            if (!has(hints, H_ANTI_FTR)) {
                return CLAUSE_7_POINT_DEFENSE_LOW_AMMO;
            }
            fightersOnly = true;
        }
        // The origin: the slot, or the ship centre under either range hint
        Object slot = GET_SLOT.call(w);
        boolean oval = has(hints, H_RANGE_FROM_TARGETING_OVAL);
        boolean shipRadius = has(hints, H_RANGE_FROM_SHIP_RADIUS);
        Object origin = oval || shipRadius ? GET_LOCATION.call(s) : COMPUTE_POSITION.call(slot, s);
        // Clause 9
        if (!(owner(s) != owner(t)
                && bool(IS_TARGETABLE.call(t))
                && !hidden(s, t)
                && !bool(IS_SHUTTLE_POD.call(t))
                && (!fightersOnly || bool(IS_FIGHTER.call(t)) || bool(IS_DRONE.call(t))))) {
            return CLAUSE_9_SHIP_NOT_A_CANDIDATE;
        }
        //
        boolean fighter = bool(IS_FIGHTER.call(t)) && "FIGHTER".equals(enumName(GET_COLLISION_CLASS.call(t)));
        // Clause 10
        if (!(!fighter
                || !has(hints, H_STRIKE)
                || has(hints, H_PD)
                || has(hints, H_PD_ONLY)
                || has(hints, H_ANTI_FTR))) {
            return CLAUSE_10_STRIKE_VS_FIGHTER;
        }
        // Clause 11
        if (!(!fighter
                || !"MISSILE".equals(enumName(GET_TYPE.call(w)))
                || !bool(USES_AMMO.call(w))
                || has(hints, H_DO_NOT_AIM)
                || has(hints, H_PD)
                || has(hints, H_PD_ONLY)
                || has(hints, H_ANTI_FTR))) {
            return CLAUSE_11_MISSILE_WEAPON_VS_FIGHTER;
        }
        // Clause 12
        if (!(!bool(IS_FRIGATE.call(t))
                || GET_STATION_SLOT.call(t) != null
                || !has(hints, H_STRIKE)
                || has(hints, H_USE_VS_FRIGATES))) {
            return CLAUSE_12_STRIKE_VS_FRIGATE;
        }
        // Clause 13
        if (!(owner(s) != owner(t) && !bool(IS_HULK.call(t)) && owner(t) != NEUTRAL_OWNER)) {
            return CLAUSE_13_SHIP_FRIEND_HULK_OR_NEUTRAL;
        }
        // Clause 14: no pad of any kind
        float radius = flt(GET_TARGETING_RADIUS.call(settings, origin, t, Boolean.TRUE));
        Object location = GET_LOCATION.call(t);
        float distance = dist(origin, location);
        if (oval) {
            distance -= flt(GET_TARGETING_RADIUS.call(settings, location, s, Boolean.FALSE));
        } else if (shipRadius) {
            distance -= flt(GET_COLLISION_RADIUS.call(s));
        }
        float range = flt(GET_RANGE.call(w));
        boolean inRange = distance <= range + radius;
        if (!inRange) {
            return CLAUSE_14_SHIP_OUT_OF_RANGE;
        }
        // Clause 15: vanilla's own size pad, float arithmetic as vanilla writes it
        Object lead = lead(w, s, t, plugin, hints);
        float pad = 1.75f * radius / ((float) (Math.PI * 2) * distance) * 360.0f;
        boolean doNotAim = has(hints, H_DO_NOT_AIM);
        boolean inArc = arc(flt(COMPUTE_MID_ARC_ANGLE.call(slot, s)), flt(GET_ARC.call(slot)) + pad, origin, lead);
        if (doNotAim && !inArc) {
            inArc = true;
        }
        if (!inArc) {
            return CLAUSE_15_SHIP_OUT_OF_ARC;
        }
        return validity(w, s, t, true);
    }

    /** The missile-scan-gun clause, the missile scan's clauses, then validity. */
    private int missileRow(Object w, Object s, Object t, Object plugin, int hints) {
        // Clause 101: the missiles-first scan, or the after-ships scan of a PD + PD_ALSO
        // gun, reached only past the ships-barred test and the low-ammo stop
        boolean scansFirst = !has(hints, H_PD_ALSO)
                && (has(hints, H_PD) || has(hints, H_PD_ONLY))
                && !has(hints, H_STRIKE);
        boolean scansAfter = has(hints, H_PD)
                && has(hints, H_PD_ALSO)
                && !(has(hints, H_PD_ONLY) && !has(hints, H_ANTI_FTR))
                && !(lowAmmo(w, hints) && !has(hints, H_ANTI_FTR));
        if (!scansFirst && !scansAfter) {
            return CLAUSE_NOT_A_MISSILE_SCAN_GUN;
        }
        // Clause 19
        if (!(!"NONE".equals(enumName(GET_COLLISION_CLASS.call(t))) && owner(t) != owner(s))) {
            return CLAUSE_19_MISSILE_UNHITTABLE_OR_FRIENDLY;
        }
        // Clause 20
        if (bool(IS_FLARE.call(t))) {
            boolean ignores = dynamicStat(s, "pd_ignores_flares") >= 1.0f;
            ignores |= has(hints, H_IGNORES_FLARES);
            if (ignores) {
                return CLAUSE_20_FLARE_IGNORED;
            }
        }
        // Clause 21: the origin as the ship scan's, the distance to the lead point, no pad
        //
        Object slot = GET_SLOT.call(w);
        boolean oval = has(hints, H_RANGE_FROM_TARGETING_OVAL);
        boolean shipRadius = has(hints, H_RANGE_FROM_SHIP_RADIUS);
        Object origin = oval || shipRadius ? GET_LOCATION.call(s) : COMPUTE_POSITION.call(slot, s);
        float radius = flt(GET_COLLISION_RADIUS.call(t));
        Object lead = lead(w, s, t, plugin, hints);
        float distance = dist(origin, lead);
        if (oval) {
            distance -= flt(GET_TARGETING_RADIUS.call(settings, lead, s, Boolean.FALSE));
        } else if (shipRadius) {
            distance -= flt(GET_COLLISION_RADIUS.call(s));
        }
        float range = flt(GET_RANGE.call(w));
        boolean inRange = distance <= range + radius;
        if (!inRange) {
            return CLAUSE_21_MISSILE_OUT_OF_RANGE;
        }
        // Clause 22: vanilla's own 15 degrees, measured from the ship centre
        boolean inArc = arc(flt(COMPUTE_MID_ARC_ANGLE.call(slot, s)), flt(GET_ARC.call(slot)) + 15.0f,
                GET_LOCATION.call(s), lead);
        if (has(hints, H_DO_NOT_AIM) && !inArc) {
            inArc = true;
        }
        if (!inArc) {
            return CLAUSE_22_MISSILE_OUT_OF_ARC;
        }
        return validity(w, s, t, false);
    }

    /**
     * Clause 24, vanilla's validity test, in its order; its hulk test applies to ships only. Vanilla also clears its
     * own target when the target expired; this writes nothing.
     */
    private int validity(Object w, Object s, Object t, boolean shipRow) {
        if (shipRow && bool(IS_HULK.call(t))) {
            return CLAUSE_24_NOT_VALID;
        }
        if (bool(WAS_REMOVED.call(t))) {
            return CLAUSE_24_NOT_VALID;
        }
        if (!(owner(t) != NEUTRAL_OWNER && owner(t) != owner(GET_SHIP.call(w)))) {
            return CLAUSE_24_NOT_VALID;
        }
        if (hidden(s, t)) {
            return CLAUSE_24_NOT_VALID;
        }
        if (bool(IS_EXPIRED.call(t))) {
            return CLAUSE_24_NOT_VALID;
        }
        return PASS;
    }

    /** The point-defense low-ammo predicate, in vanilla's order. */
    private static boolean lowAmmo(Object w, int hints) {
        if (!has(hints, H_PD)) {
            return false;
        }
        Object tracker = GET_AMMO_TRACKER.call(w);
        return tracker != null
                && flt(GET_AMMO_PER_SECOND.call(tracker)) > 0.0f
                && integer(GET_AMMO.call(w)) <= 10
                && flt(GET_RELOAD_SIZE.call(GET_SPEC.call(w))) <= 1.0f
                && integer(GET_AMMO.call(w)) < integer(GET_MAX_AMMO.call(w));
    }

    /**
     * True iff the ship's side cannot see {@code t}: fog present, {@code t} not visible, the ship not a drone.
     *
     */
    private boolean hidden(Object ship, Object t) {
        Object fog = GET_FOG_OF_WAR.call(engine, owner(ship));
        return fog != null && !bool(IS_VISIBLE.call(fog, t)) && !bool(IS_DRONE.call(ship));
    }

    /**
     * The lead point vanilla's scan tests: the lead input (10000 or the plugin's firing time), the accuracy vanilla's
     * private lead call derives from it, then the public lead route.
     *
     */
    private Object lead(Object w, Object s, Object t, Object plugin, int hints) {
        float speed = flt(GET_PROJECTILE_SPEED.call(w));
        float input = (has(hints, H_PD) || has(hints, H_PD_ONLY))
                && !has(hints, H_STRIKE)
                && dynamicStat(s, "pd_best_target_leading") >= 1.0f
                ? PD_BEST_LEADING_INPUT
                : firingTime.firingTime(plugin);
        float bonus = flt(GET_AUTOFIRE_ACC_BONUS.call(GET_SPEC.call(w)));
        float accuracy = flt(GET_AIM_ACCURACY.call(s));
        if (input > 0.0f) {
            float reduced = accuracy - input / ACCURACY_DIVISOR;
            if (reduced < 1.0f) {
                reduced = 1.0f;
            }
            accuracy = reduced;
        }
        accuracy -= bonus;
        if (accuracy < 1.0f) {
            accuracy = 1.0f;
        }
        return GET_AIM_POINT_WITH_LEAD_FOR_AUTOFIRE.call(engine, s, accuracy, t, speed);
    }

    /**
     * Vanilla's arc test, transcribed (never {@code Misc.isInArc}, which normalises the direction first): the
     * direction is lifted once if negative, each bound wrapped once, and the angle is the settings' fast angle (the
     * same float vanilla's test computes over the difference vector).
     *
     */
    private boolean arc(float direction, float width, Object from, Object to) {
        if (width >= 360.0f) {
            return true;
        }
        if (direction < 0.0f) {
            direction += 360.0f;
        }
        float dx = x(to) - x(from);
        float dy = y(to) - y(from);
        if (dx * dx + dy * dy == 0.0f) {
            return false;
        }
        float angle = flt(GET_ANGLE_IN_DEGREES_FAST.call(settings, from, to));
        if (angle < 0.0f) {
            angle += 360.0f;
        }
        float low = direction - width / 2.0f;
        if (low < 0.0f) {
            low += 360.0f;
        }
        if (low > 360.0f) {
            low -= 360.0f;
        }
        float high = direction + width / 2.0f;
        if (high < 0.0f) {
            high += 360.0f;
        }
        if (high > 360.0f) {
            high -= 360.0f;
        }
        if (angle >= low && angle <= high) {
            return true;
        }
        return angle >= low && low > high ? true : angle <= high && low > high;
    }

    /**
     * Vanilla's distance: float differences squared and summed in float, the root in double.
     */
    private static float dist(Object a, Object b) {
        float ax = x(a);
        float ay = y(a);
        float bx = x(b);
        float by = y(b);
        return (float) Math.sqrt((ax - bx) * (ax - bx) + (ay - by) * (ay - by));
    }

    private static float dynamicStat(Object ship, String key) {
        return flt(GET_VALUE.call(GET_DYNAMIC.call(GET_MUTABLE_STATS.call(ship)), key, 0.0f));
    }

    private static int owner(Object entity) {
        return integer(GET_OWNER.call(entity));
    }

    private static boolean has(int hints, int bit) {
        return (hints & bit) != 0;
    }

    private static boolean bool(Object boxed) {
        return ((Boolean) boxed).booleanValue();
    }

    private static float flt(Object boxed) {
        return ((Float) boxed).floatValue();
    }

    private static int integer(Object boxed) {
        return ((Integer) boxed).intValue();
    }

    private static String enumName(Object value) {
        return value == null ? null : ((Enum<?>) value).name();
    }

    // ---- the hints: read once per call through one per-class binding ----

    /** The AI hints the clauses read, by their public enum names; bit i of a hint mask = HINT_NAMES[i]. */
    private static final String[] HINT_NAMES = {
            "PD", "PD_ONLY", "PD_ALSO", "STRIKE", "ANTI_FTR", "DO_NOT_AIM", "USE_VS_FRIGATES",
            "RANGE_FROM_TARGETING_OVAL", "RANGE_FROM_SHIP_RADIUS", "IGNORES_FLARES"};
    private static final int H_PD = 1;
    private static final int H_PD_ONLY = 1 << 1;
    private static final int H_PD_ALSO = 1 << 2;
    private static final int H_STRIKE = 1 << 3;
    private static final int H_ANTI_FTR = 1 << 4;
    private static final int H_DO_NOT_AIM = 1 << 5;
    private static final int H_USE_VS_FRIGATES = 1 << 6;
    private static final int H_RANGE_FROM_TARGETING_OVAL = 1 << 7;
    private static final int H_RANGE_FROM_SHIP_RADIUS = 1 << 8;
    private static final int H_IGNORES_FLARES = 1 << 9;

    private static int hints(Object weapon) {
        HintBinding binding = HINTS.get(weapon.getClass());
        int mask = 0;
        for (int i = 0; i < binding.arguments.length; i++) {
            if (bool(invoke(binding.method, weapon, binding.arguments[i]))) {
                mask |= 1 << i;
            }
        }
        return mask;
    }

    /** {@code hasAIHint} and one prebuilt argument array per hint (read-only, so shared). */
    private static final class HintBinding {
        final Method method;
        final Object[][] arguments;

        HintBinding(Method method, Object[][] arguments) {
            this.method = method;
            this.arguments = arguments;
        }
    }

    private static final ClassValue<HintBinding> HINTS = new ClassValue<HintBinding>() {
        @Override
        protected HintBinding computeValue(Class<?> type) {
            Bound bound = HAS_AI_HINT.bound(type);
            if (bound.methods.length != 1 || !bound.parameters[0][0].isEnum()) {
                throw new IllegalStateException("hasAIHint is not one enum-typed public member on "
                        + type.getSimpleName());
            }
            Class<?> hintType = bound.parameters[0][0];
            Object[][] arguments = new Object[HINT_NAMES.length][];
            for (int i = 0; i < HINT_NAMES.length; i++) {
                arguments[i] = new Object[] {enumConstant(hintType, HINT_NAMES[i])};
            }
            return new HintBinding(bound.methods[0], arguments);
        }
    };

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumConstant(Class<?> enumType, String name) {
        return Enum.valueOf((Class) enumType, name);
    }

    // ---- vectors: public float fields x and y ----

    private static final ClassValue<Field[]> VECTOR_FIELDS = new ClassValue<Field[]>() {
        @Override
        protected Field[] computeValue(Class<?> type) {
            return new Field[] {publicFloatField(type, "x"), publicFloatField(type, "y")};
        }
    };

    private static Field publicFloatField(Class<?> type, String name) {
        Field field;
        try {
            field = type.getField(name);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException("no public field " + name + " on " + type.getSimpleName(), e);
        }
        if (field.getType() != float.class || Modifier.isStatic(field.getModifiers())
                || !Modifier.isPublic(field.getDeclaringClass().getModifiers())) {
            throw new IllegalStateException("field " + name + " on " + type.getSimpleName()
                    + " is not a public instance float of a public class");
        }
        return field;
    }

    private static float x(Object vector) {
        return readFloat(VECTOR_FIELDS.get(vector.getClass())[0], vector);
    }

    private static float y(Object vector) {
        return readFloat(VECTOR_FIELDS.get(vector.getClass())[1], vector);
    }

    private static float readFloat(Field field, Object owner) {
        try {
            return field.getFloat(owner);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("field " + field.getName() + " not readable", e);
        }
    }

    // ---- the public API members the clauses call ----

    private static final ApiMethod HAS_AI_HINT = new ApiMethod("hasAIHint", 1);
    private static final ApiMethod GET_AMMO_TRACKER = new ApiMethod("getAmmoTracker", 0);
    private static final ApiMethod GET_AMMO_PER_SECOND = new ApiMethod("getAmmoPerSecond", 0);
    private static final ApiMethod GET_AMMO = new ApiMethod("getAmmo", 0);
    private static final ApiMethod GET_MAX_AMMO = new ApiMethod("getMaxAmmo", 0);
    private static final ApiMethod GET_SPEC = new ApiMethod("getSpec", 0);
    private static final ApiMethod GET_RELOAD_SIZE = new ApiMethod("getReloadSize", 0);
    private static final ApiMethod GET_AUTOFIRE_ACC_BONUS = new ApiMethod("getAutofireAccBonus", 0);
    private static final ApiMethod GET_SLOT = new ApiMethod("getSlot", 0);
    private static final ApiMethod COMPUTE_POSITION = new ApiMethod("computePosition", 1);
    private static final ApiMethod COMPUTE_MID_ARC_ANGLE = new ApiMethod("computeMidArcAngle", 1);
    private static final ApiMethod GET_ARC = new ApiMethod("getArc", 0);
    private static final ApiMethod GET_RANGE = new ApiMethod("getRange", 0);
    private static final ApiMethod GET_PROJECTILE_SPEED = new ApiMethod("getProjectileSpeed", 0);
    private static final ApiMethod GET_TYPE = new ApiMethod("getType", 0);
    private static final ApiMethod USES_AMMO = new ApiMethod("usesAmmo", 0);
    private static final ApiMethod GET_SHIP = new ApiMethod("getShip", 0);
    private static final ApiMethod GET_OWNER = new ApiMethod("getOwner", 0);
    private static final ApiMethod GET_LOCATION = new ApiMethod("getLocation", 0);
    private static final ApiMethod GET_COLLISION_RADIUS = new ApiMethod("getCollisionRadius", 0);
    private static final ApiMethod GET_COLLISION_CLASS = new ApiMethod("getCollisionClass", 0);
    private static final ApiMethod WAS_REMOVED = new ApiMethod("wasRemoved", 0);
    private static final ApiMethod IS_EXPIRED = new ApiMethod("isExpired", 0);
    private static final ApiMethod IS_DRONE = new ApiMethod("isDrone", 0);
    private static final ApiMethod IS_TARGETABLE = new ApiMethod("isTargetable", 0);
    private static final ApiMethod IS_SHUTTLE_POD = new ApiMethod("isShuttlePod", 0);
    private static final ApiMethod IS_FIGHTER = new ApiMethod("isFighter", 0);
    private static final ApiMethod IS_FRIGATE = new ApiMethod("isFrigate", 0);
    private static final ApiMethod GET_STATION_SLOT = new ApiMethod("getStationSlot", 0);
    private static final ApiMethod IS_HULK = new ApiMethod("isHulk", 0);
    private static final ApiMethod GET_MUTABLE_STATS = new ApiMethod("getMutableStats", 0);
    private static final ApiMethod GET_DYNAMIC = new ApiMethod("getDynamic", 0);
    private static final ApiMethod GET_VALUE = new ApiMethod("getValue", 2);
    private static final ApiMethod GET_AIM_ACCURACY = new ApiMethod("getAimAccuracy", 0);
    private static final ApiMethod IS_FLARE = new ApiMethod("isFlare", 0);
    private static final ApiMethod GET_FOG_OF_WAR = new ApiMethod("getFogOfWar", 1);
    private static final ApiMethod IS_VISIBLE = new ApiMethod("isVisible", 1);
    private static final ApiMethod GET_AIM_POINT_WITH_LEAD_FOR_AUTOFIRE =
            new ApiMethod("getAimPointWithLeadForAutofire", 4);
    private static final ApiMethod GET_TARGETING_RADIUS = new ApiMethod("getTargetingRadius", 3);
    private static final ApiMethod GET_ANGLE_IN_DEGREES_FAST = new ApiMethod("getAngleInDegreesFast", 2);

    private static final Object[] NO_ARGUMENTS = new Object[0];

    /** The public-interface methods of one receiver class for one name and arity, with their parameter types. */
    private static final class Bound {
        final Method[] methods;
        final Class<?>[][] parameters;

        Bound(Method[] methods) {
            this.methods = methods;
            this.parameters = new Class<?>[methods.length][];
            for (int i = 0; i < methods.length; i++) {
                parameters[i] = methods[i].getParameterTypes();
            }
        }
    }

    /**
     * One public API method by name and arity, bound once per receiver class to the methods the public interfaces
     * of that class declare (one per parameter list; a same-signature declaration in two interfaces dispatches to
     * the same implementation). The binding is a lookup cache: it never changes which method a call runs.
     */
    private static final class ApiMethod {
        private final String name;
        private final int arity;
        private final ClassValue<Bound> byClass = new ClassValue<Bound>() {
            @Override
            protected Bound computeValue(Class<?> type) {
                return new Bound(interfaceMethods(type, name, arity));
            }
        };

        ApiMethod(String name, int arity) {
            this.name = name;
            this.arity = arity;
        }

        Bound bound(Class<?> type) {
            return byClass.get(type);
        }

        Object call(Object target) {
            return invoke(pick(target, NO_ARGUMENTS), target, NO_ARGUMENTS);
        }

        Object call(Object target, Object... arguments) {
            return invoke(pick(target, arguments), target, arguments);
        }

        /** The one method a compiler would pick for these arguments' runtime types among the bound overloads. */
        private Method pick(Object target, Object[] arguments) {
            Bound bound = byClass.get(target.getClass());
            if (bound.methods.length == 1) {
                return bound.methods[0];
            }
            Method chosen = null;
            int mostSpecific = 0;
            for (int i = 0; i < bound.methods.length; i++) {
                if (!applicable(bound.parameters[i], arguments)) {
                    continue;
                }
                boolean beatsAll = true;
                for (int j = 0; j < bound.methods.length && beatsAll; j++) {
                    if (j != i && applicable(bound.parameters[j], arguments)
                            && !atLeastAsSpecific(bound.parameters[i], bound.parameters[j])) {
                        beatsAll = false;
                    }
                }
                if (beatsAll) {
                    chosen = bound.methods[i];
                    mostSpecific++;
                }
            }
            if (mostSpecific != 1) {
                throw new IllegalStateException("no single public " + name + "/" + arity + " on "
                        + target.getClass().getSimpleName() + " for these arguments (" + bound.methods.length
                        + " declared)");
            }
            return chosen;
        }
    }

    /**
     * Every public, non-static method of {@code name} and {@code arity} declared by a public interface of {@code type}.
     */
    private static Method[] interfaceMethods(Class<?> type, String name, int arity) {
        List<Method> found = new ArrayList<>();
        ArrayDeque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> seen = new HashSet<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            Collections.addAll(queue, c.getInterfaces());
        }
        while (!queue.isEmpty()) {
            Class<?> face = queue.poll();
            if (!seen.add(face)) {
                continue;
            }
            Collections.addAll(queue, face.getInterfaces());
            if (!Modifier.isPublic(face.getModifiers())) {
                continue;
            }
            for (Method m : face.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (m.getName().equals(name) && m.getParameterCount() == arity && Modifier.isPublic(mod)
                        && !Modifier.isStatic(mod) && !m.isSynthetic() && !sameParameters(found, m)) {
                    found.add(m);
                }
            }
        }
        if (found.isEmpty()) {
            throw new IllegalStateException("no public interface of " + type.getSimpleName() + " declares " + name
                    + "/" + arity);
        }
        return found.toArray(new Method[0]);
    }

    private static boolean sameParameters(List<Method> found, Method m) {
        for (Method f : found) {
            if (Arrays.equals(f.getParameterTypes(), m.getParameterTypes())) {
                return true;
            }
        }
        return false;
    }

    private static boolean applicable(Class<?>[] parameters, Object[] arguments) {
        for (int i = 0; i < parameters.length; i++) {
            Object argument = arguments[i];
            if (argument == null ? parameters[i].isPrimitive() : !boxed(parameters[i]).isInstance(argument)) {
                return false;
            }
        }
        return true;
    }

    private static boolean atLeastAsSpecific(Class<?>[] these, Class<?>[] those) {
        for (int i = 0; i < these.length; i++) {
            if (!boxed(those[i]).isAssignableFrom(boxed(these[i]))) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> boxed(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == float.class) {
            return Float.class;
        }
        if (type == int.class) {
            return Integer.class;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        if (type == double.class) {
            return Double.class;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == short.class) {
            return Short.class;
        }
        if (type == byte.class) {
            return Byte.class;
        }
        return Character.class;
    }

    /**
     * Invokes; an engine throw passes through as itself, a reflective checked exception rethrown unchecked with its
     * cause.
     */
    private static Object invoke(Method method, Object target, Object[] arguments) {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(method.getName() + " threw", cause);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(method.getName() + " not accessible", e);
        }
    }

    /** The live firing-time reader: the engine name table's field row, bound once per plugin class, made accessible. */
    private static final class LiveFiringTime implements FiringTimeReader {
        static final LiveFiringTime INSTANCE = new LiveFiringTime();

        private final ClassValue<Field> fields = new ClassValue<Field>() {
            @Override
            protected Field computeValue(Class<?> type) {
                Field field;
                try {
                    field = EngineSym.AF_FIRING_TIME_FIELD.field(type);
                } catch (NoSuchFieldException e) {
                    throw new IllegalStateException("no firing-time field on " + type.getSimpleName(), e);
                }
                field.setAccessible(true);
                return field;
            }
        };

        @Override
        public float firingTime(Object plugin) {
            return readFloat(fields.get(plugin.getClass()), plugin);
        }
    }
}
