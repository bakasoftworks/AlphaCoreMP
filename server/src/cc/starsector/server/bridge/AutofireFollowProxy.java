package cc.starsector.server.bridge;

import cc.starsector.server.names.EngineSym;
import cc.starsector.server.runtime.AutofireFollowBlock;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * The autofire FOLLOW: a {@link Proxy} around the engine's own per-gun autofire plugin on a seat's hull. The seat's
 * kit runs the same vanilla autofire on the player's screen and sends, a gun a frame, WHICH body the gun holds and
 * WHETHER it fires; this wrapper makes the server's gun hold that body and fire in that window, while every rule
 * vanilla applies to a held target stays vanilla's own, in the server's present: the hulk and friendly-fire lines,
 * flux, phase, the shield-ammo hold, the lead, the turret, the conserve hysteresis and the accuracy ramp.
 *
 * <p>WHY a wrapper over the plugin's private state rather than a re-implementation through the public API: the
 * public surface cannot restate the on-target test, the line flags or the conserve rule without re-writing half of
 * the class (and one of its random draws would become the server's own, a determinism breach). Wrapping keeps the
 * delegate's own {@code advance} whole and adds ONE follow step after it.
 *
 * <p>THE WRAPPER. Every interface call goes to the delegate unchanged, with {@link InvocationTargetException}
 * unwrapped, so the engine's casts see the engine's own objects and its callers see the delegate's own throws.
 * {@code equals} / {@code hashCode} / {@code toString} are answered here (identity; a fixed marker). The handler
 * never calls {@code shouldFire} itself. Only a delegate of vanilla's own class is wrapped: a mod weapon's own
 * autofire AI stays as it is, counted at install.
 *
 * <p>THE FOLLOW STEP, after the forwarded {@code advance}, inside its own try (a throw there leaves that gun FREE
 * this pass, counted, and {@code advance} returns normally: a throw out of the plugin's {@code advance} would end
 * the serve step):
 * <ol>
 * <li>nothing when the seat has no live block, the block has no row for this gun's mount, the weapon is disabled or
 *     out of ammo (vanilla's own idle test, copied), the row is a missile the sender could not name, or its id does
 *     not resolve by kind to a body in play;</li>
 * <li>when the delegate holds another body than the row's: a point-defense gun keeps a held missile against a ship
 *     row (point defense is never held off an incoming missile); a burst is waited out; otherwise, past the two
 *     budgets and the fence, RE-ASSERT = vanilla's own setter with the row's body, then state := HAS-TARGET (what
 *     vanilla's own re-pick does; it also demotes a FIRE latched on the old body). Vanilla's timers are never
 *     written, so a re-assert from IDLE keeps the short re-pick interval (counted);</li>
 * <li>fire bit set: vanilla's promote (HAS-TARGET, valid, on target: the conserve updater, then FIRE only while the
 *     conserve flag holds) with the row's bit in place of the timer instant; fire bit clear: FIRE := HAS-TARGET, so
 *     the delegate's own promote of this pass is undone before the engine asks {@code shouldFire}.</li>
 * </ol>
 * Every other case leaves the gun FREE = vanilla untouched, exactly the pre-follow behaviour, one counter a reason
 * ({@link Seat#count}).
 *
 * <p>BUDGETS, keyed to the SIM tick (the step runs once per fast-time pass, so a hull in fast time steps more than once
 * a tick): a row-driven target change at most once per {@link #GUN_CHANGE_TICKS} ticks a gun, a put-back of the
 * same row body after the delegate's own re-pick exempt; all re-asserts capped at {@link #SEAT_REASSERT_CAP} a seat a
 * tick. The fence runs only when the target is about to change, and a refusal spends no budget.
 *
 * <p>MOD COMPATIBILITY: {@code WeaponGroupAPI.isUsingDefaultAI} is an {@code instanceof} test on vanilla's class,
 * so it answers false on a wrapped seat gun while the wrapper is installed.
 *
 * <p>Sim thread only. The FREE path with no live block costs two interface calls and no reflection; the per-pass
 * cost of the proxy itself is the JDK's: the boxed {@code advance} argument and its one-slot argument array, plus
 * one reflective forward per call.
 *
 *
 *
 *
 */
public final class AutofireFollowProxy implements InvocationHandler {

    /** A row-driven target change is accepted at most once per this many sim ticks a gun: vanilla's shortest
     *  re-pick interval, 0.05 s, at 60 Hz. */
    public static final int GUN_CHANGE_TICKS = 3;
    /** Re-asserts a seat may make in one sim tick (one costs up to two line scans and two lead solves inside
     *  vanilla's setter); past it the remaining guns are FREE that tick. */
    public static final int SEAT_REASSERT_CAP = 8;

    /** The delegate's state, read: neither HAS-TARGET nor FIRE (vanilla's IDLE, which the follow never writes). */
    public static final int STATE_OTHER = 0;
    /** The delegate's state: a target is held, the gun does not fire. */
    public static final int STATE_HAS_TARGET = 1;
    /** The delegate's state: the one state in which vanilla's {@code shouldFire} answers true. */
    public static final int STATE_FIRE = 2;

    /** Weapon AI hints the missile-first keep reads through {@link EngineReach#hasHint}. */
    public static final int HINT_PD = 0;
    public static final int HINT_PD_ONLY = 1;
    public static final int HINT_PD_ALSO = 2;
    public static final int HINT_STRIKE = 3;

    /** FREE: the live-rows seam answered null (the mode is off, no block arrived, or it is stale). */
    public static final int FREE_NO_BLOCK = 0;
    /** FREE: the live block has no row for this gun's mount. */
    public static final int FREE_NO_ROW = 1;
    /** FREE: the weapon is disabled. */
    public static final int FREE_DISABLED = 2;
    /** FREE: the weapon uses ammo and has none. */
    public static final int FREE_NO_AMMO = 3;
    /** FREE: the row is a missile whose wire id the sender does not know (no hold is put on the gun). */
    public static final int FREE_MISSILE_UNKNOWN = 4;
    /** FREE: the row's id does not resolve by kind to a body in play. */
    public static final int FREE_UNRESOLVED = 5;
    /** FREE: a point-defense gun keeps its held missile against a ship row; the fire bit is not applied. */
    public static final int FREE_MISSILE_KEEP = 6;
    /** FREE: the weapon is mid-burst, the re-assert waits for the burst's end. */
    public static final int FREE_MID_BURST = 7;
    /** FREE: this gun's row-driven change budget is spent for this sim tick. */
    public static final int FREE_GUN_BUDGET = 8;
    /** FREE: the seat's re-assert cap is spent for this sim tick. */
    public static final int FREE_SEAT_CAP = 9;
    /** FREE: the fence refused the row's body (by clause: {@link Seat#fenceRefusals}). */
    public static final int FREE_FENCE = 10;
    /** FREE: a throw inside the follow step. */
    public static final int FREE_THROW = 11;
    /** A pass that applied the row (the target matched or was re-asserted, then the fire bit). */
    public static final int FOLLOW = 12;
    /** Re-asserts (setter with the row's body + HAS-TARGET). */
    public static final int REASSERT = 13;
    /** Re-asserts made while the delegate was IDLE (vanilla's short re-pick interval stays). */
    public static final int REASSERT_FROM_IDLE = 14;
    /** Re-asserts that put the same row body back after the delegate's own re-pick (no change budget spent). */
    public static final int PUT_BACK = 15;
    /** HAS-TARGET promoted to FIRE under a set fire bit. */
    public static final int PROMOTE = 16;
    /** FIRE demoted to HAS-TARGET under a clear fire bit. */
    public static final int DEMOTE = 17;
    /** Step passes after the first in one sim tick (fast-time passes): divides the pass counts back to gun-ticks. */
    public static final int REPEAT_PASS = 18;
    /** Install: a plugin that is not vanilla's class, left unwrapped (each plugin counted once a seat). */
    public static final int NOT_VANILLA = 19;
    /** Install: a vanilla plugin left unwrapped because its binding, weapon or mount could not be read. */
    public static final int INSTALL_FAILED = 20;
    /** The meter count. */
    public static final int METERS = 21;

    private static final String[] METER_NAMES = {"free_no_block", "free_no_row", "free_disabled", "free_no_ammo",
            "free_missile_unknown", "free_unresolved", "free_missile_keep", "free_mid_burst", "free_gun_budget",
            "free_seat_cap", "free_fence", "free_throw", "follow", "reassert", "reassert_from_idle", "put_back",
            "promote", "demote", "repeat_pass", "not_vanilla", "install_failed"};

    private static final String MARKER = "AutofireFollowProxy";
    private static final String ADVANCE = "advance";
    private static final long NEVER = Long.MIN_VALUE;

    private final Object delegate;
    private final Object weapon;
    /** The weapon's identity index in its ship's {@code getAllWeapons()}, taken at install. A later change to that
     *  list (a bay appended mid-fight) is not seen: the gun then answers rows for its install-time index. */
    private final int mount;
    private Seat seat;
    private long lastStepTick = NEVER;
    private long lastChangeTick = NEVER;
    /** The last ACCEPTED row change's kind (0 = none yet) and id: the same pair again is a put-back. */
    private int lastRowKind;
    private int lastRowId;
    /** The missile-first predicate, read once a gun (a weapon's AI hints are fixed): 0 unread, 1 yes, 2 no. */
    private byte missileFirst;
    /** True when this gun's last step pass ended {@link #FOLLOW}; written only around the step in {@link #invoke}. */
    private boolean followedLastPass;

    private AutofireFollowProxy(Object delegate, Object weapon, int mount, Seat seat) {
        this.delegate = delegate;
        this.weapon = weapon;
        this.mount = mount;
        this.seat = seat;
    }

    /** The bounded token naming {@code meter} (for a round line); {@code meter} in {@code 0..METERS-1}. */
    public static String meterName(int meter) {
        return METER_NAMES[meter];
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        int n = args == null ? 0 : args.length;
        String name = method.getName();
        if (method.getDeclaringClass() == Object.class) {
            if ("hashCode".equals(name) && n == 0) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name) && n == 1) {
                return proxy == args[0];
            }
            if ("toString".equals(name) && n == 0) {
                return MARKER;
            }
        }
        Object result;
        try {
            result = method.invoke(delegate, args);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            throw cause != null ? cause : wrapped;
        }
        if (n == 1 && ADVANCE.equals(name)) {
            Seat s = seat;
            // The pass outcome lastPassFollowed reads; a throw leaves it false.
            followedLastPass = false;
            try {
                long followsBefore = s.counts[FOLLOW];
                step(s);
                followedLastPass = s.counts[FOLLOW] != followsBefore;
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable stepFailure) {
                s.counts[FREE_THROW]++;
            }
        }
        return result;
    }

    /** The follow step for one pass of this gun (see the class note); every early return is one FREE meter. */
    private void step(Seat s) throws Throwable {
        long[] c = s.counts;
        long tick = s.clock.simTick();
        if (tick == lastStepTick) {
            c[REPEAT_PASS]++;
        }
        lastStepTick = tick;
        AutofireFollowBlock block = s.rows.liveBlockFor(s.seatWireId, tick);
        if (block == null) {
            c[FREE_NO_BLOCK]++;
            return;
        }
        int row = block.rowIndexOfMount(mount);
        if (row < 0) {
            c[FREE_NO_ROW]++;
            return;
        }
        EngineReach r = s.reach;
        if (r.isDisabled(weapon)) {
            c[FREE_DISABLED]++;
            return;
        }
        if (r.usesAmmo(weapon) && r.ammo(weapon) == 0) {
            c[FREE_NO_AMMO]++;
            return;
        }
        int kind = block.kind(row);
        if (kind != AutofireFollowBlock.KIND_SHIP && kind != AutofireFollowBlock.KIND_MISSILE) {
            c[FREE_MISSILE_UNKNOWN]++;
            return;
        }
        int id = block.id(row);
        Object body = s.resolve.bodyFor(id, kind);
        if (body == null) {
            c[FREE_UNRESOLVED]++;
            return;
        }
        Object held = r.targetShip(delegate);
        boolean holdsMissile = false;
        if (held == null) {
            held = r.targetMissile(delegate);
            holdsMissile = held != null;
        }
        int state;
        if (held != body) {
            if (kind == AutofireFollowBlock.KIND_SHIP && holdsMissile && missileFirstGun(r)) {
                c[FREE_MISSILE_KEEP]++;
                return;
            }
            if (r.isInBurst(weapon)) {
                c[FREE_MID_BURST]++;
                return;
            }
            boolean putBack = kind == lastRowKind && id == lastRowId;
            if (!putBack && lastChangeTick != NEVER && tick >= lastChangeTick
                    && tick - lastChangeTick < GUN_CHANGE_TICKS) {
                c[FREE_GUN_BUDGET]++;
                return;
            }
            if (s.capTick != tick) {
                s.capTick = tick;
                s.capUsed = 0;
            }
            if (s.capUsed >= SEAT_REASSERT_CAP) {
                c[FREE_SEAT_CAP]++;
                return;
            }
            int clause = s.fence.refusingClause(weapon, r.shipOf(weapon), body, kind, delegate);
            if (clause != AutofireFollowFence.PASS) {
                s.fenceByClause[clause > 0 && clause < AutofireFollowFence.CLAUSE_CODES ? clause : 0]++;
                c[FREE_FENCE]++;
                return;
            }
            boolean fromIdle = r.state(delegate) == STATE_OTHER;
            r.setTarget(delegate, body);
            r.setState(delegate, STATE_HAS_TARGET);
            s.capUsed++;
            c[REASSERT]++;
            if (fromIdle) {
                c[REASSERT_FROM_IDLE]++;
            }
            if (putBack) {
                c[PUT_BACK]++;
            } else {
                lastChangeTick = tick;
                lastRowKind = kind;
                lastRowId = id;
            }
            state = STATE_HAS_TARGET;
        } else {
            state = r.state(delegate);
        }
        if (block.fire(row)) {
            if (state == STATE_HAS_TARGET && r.valid(delegate) && r.onTarget(delegate)) {
                r.updateConserve(delegate);
                if (r.conserve(delegate)) {
                    r.setState(delegate, STATE_FIRE);
                    c[PROMOTE]++;
                }
            }
        } else if (state == STATE_FIRE) {
            r.setState(delegate, STATE_HAS_TARGET);
            c[DEMOTE]++;
        }
        c[FOLLOW]++;
    }

    /** Vanilla's missile-first gun: (PD or PD_ONLY) and neither PD_ALSO nor STRIKE; PD with PD_ALSO scans ships
     *  first, so it is not kept. */
    private boolean missileFirstGun(EngineReach r) throws Throwable {
        if (missileFirst == 0) {
            boolean pd = r.hasHint(weapon, HINT_PD) || r.hasHint(weapon, HINT_PD_ONLY);
            boolean yes = pd && !r.hasHint(weapon, HINT_PD_ALSO) && !r.hasHint(weapon, HINT_STRIKE);
            missileFirst = yes ? (byte) 1 : (byte) 2;
        }
        return missileFirst == 1;
    }

    /**
     * Wrap every vanilla plugin of one weapon group's autofire-AI list IN PLACE ({@code list.set(i, proxy)}, the gun
     * = that plugin's own {@code getWeapon()}), for {@code seat}. Idempotent: a plugin already wrapped is left in
     * place and re-pointed at {@code seat}; a plugin that is not vanilla's class stays unwrapped and is counted
     * ({@link #NOT_VANILLA}, once a plugin a seat); a vanilla plugin whose binding, weapon or mount cannot be read
     * stays unwrapped, counted ({@link #INSTALL_FAILED}), with ONE printed line for the call.
     *
     * @return the plugins wrapped by THIS call ({@code 0} on a repeat)
     */
    public static int install(List<?> ais, Seat seat) {
        if (ais == null || seat == null) {
            throw new NullPointerException("af_install");
        }
        EngineReach r = seat.reach;
        int wrapped = 0;
        int failed = 0;
        String firstFailure = null;
        for (int i = 0; i < ais.size(); i++) {
            Object plugin = ais.get(i);
            if (plugin == null) {
                continue;
            }
            AutofireFollowProxy mine = handlerOf(plugin);
            if (mine != null) {
                mine.seat = seat;
                continue;
            }
            if (!r.isVanillaPlugin(plugin)) {
                if (seat.foreignCounted.add(plugin)) {
                    seat.counts[NOT_VANILLA]++;
                }
                continue;
            }
            try {
                Class<?> api = r.bind(plugin);
                Object gun = r.weaponOf(plugin);
                int at = mountOf(r, gun);
                if (at < 0) {
                    throw new IllegalStateException("af_mount");
                }
                AutofireFollowProxy handler = new AutofireFollowProxy(plugin, gun, at, seat);
                Object proxy = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[] {api}, handler);
                put(ais, i, proxy);
                wrapped++;
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable installFailure) {
                seat.counts[INSTALL_FAILED]++;
                failed++;
                if (firstFailure == null) {
                    firstFailure = installFailure.getClass().getName();
                }
            }
        }
        if (failed > 0) {
            System.out.println("autofire-follow install FAILED (guns left vanilla) guns=" + failed
                    + " first=" + firstFailure);
        }
        return wrapped;
    }

    /**
     * Put the exact delegate back in place of every wrapper in {@code ais}. Idempotent.
     *
     * @return the wrappers removed by THIS call
     */
    public static int uninstall(List<?> ais) {
        if (ais == null) {
            throw new NullPointerException("af_uninstall");
        }
        int restored = 0;
        for (int i = 0; i < ais.size(); i++) {
            AutofireFollowProxy mine = handlerOf(ais.get(i));
            if (mine != null) {
                put(ais, i, mine.delegate);
                restored++;
            }
        }
        return restored;
    }

    /** The vanilla plugin a wrapper delegates to, or {@code plugin} itself when it is not a wrapper (null-safe). */
    public static Object delegateOf(Object plugin) {
        AutofireFollowProxy mine = handlerOf(plugin);
        return mine != null ? mine.delegate : plugin;
    }

    /** A wrapper's mount (its weapon's install-time index in the ship's weapon list), or {@code -1}. */
    public static int mountOf(Object plugin) {
        AutofireFollowProxy mine = handlerOf(plugin);
        return mine != null ? mine.mount : -1;
    }

    /** True only when {@code plugin} is a wrapper whose last step pass ended {@link #FOLLOW} (read-only, null-safe).
     * */
    public static boolean lastPassFollowed(Object plugin) {
        AutofireFollowProxy mine = handlerOf(plugin);
        return mine != null && mine.followedLastPass;
    }

    private static AutofireFollowProxy handlerOf(Object plugin) {
        if (plugin == null || !Proxy.isProxyClass(plugin.getClass())) {
            return null;
        }
        InvocationHandler h = Proxy.getInvocationHandler(plugin);
        return h instanceof AutofireFollowProxy ? (AutofireFollowProxy) h : null;
    }

    private static int mountOf(EngineReach r, Object gun) throws Throwable {
        List<?> all = r.allWeapons(r.shipOf(gun));
        for (int m = 0; m < all.size(); m++) {
            if (all.get(m) == gun) {
                return m;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static void put(List<?> ais, int i, Object plugin) {
        ((List<Object>) ais).set(i, plugin);
    }

    /** The server sim tick a pass runs in ({@code >= 0}); every budget and stamp is keyed to it. */
    public interface SimClock {
        long simTick();
    }

    /** A row's id resolved BY KIND to a live engine body: a ship row only to a ship or fighter, a missile row only
     *  to a missile; null = no such body in play. Called on the sim thread. */
    public interface BodyResolve {
        /**
         * @param wireId  the row's target wire id ({@code > 0})
         * @param rowKind {@code AutofireFollowBlock.KIND_SHIP} or {@code KIND_MISSILE}
         */
        Object bodyFor(int wireId, int rowKind);
    }

    /**
     * Everything the follow reads or calls on the engine: the vanilla-class test, the public plugin and weapon reads
     * and the plugin's private members. An interface so the step runs unchanged over game-free stand-ins;
     * {@link LiveReach} binds it to the engine. Engine handles are {@code Object}: server sources cannot name engine
     * types. Every per-pass method may throw: the step counts it and leaves the gun FREE.
     *
     *
     */
    public interface EngineReach {
        /** Whether {@code plugin} is vanilla's own autofire class (only such a plugin is wrapped). */
        boolean isVanillaPlugin(Object plugin);

        /** Install time: bind every handle for {@code plugin}'s class and answer the API interface the wrapper
         *  implements. Throws = the plugin stays unwrapped. */
        Class<?> bind(Object plugin) throws Throwable;

        Object weaponOf(Object plugin) throws Throwable;

        Object shipOf(Object weapon) throws Throwable;

        List<?> allWeapons(Object ship) throws Throwable;

        boolean isDisabled(Object weapon) throws Throwable;

        boolean usesAmmo(Object weapon) throws Throwable;

        int ammo(Object weapon) throws Throwable;

        boolean isInBurst(Object weapon) throws Throwable;

        /** @param hint one of {@link #HINT_PD}, {@link #HINT_PD_ONLY}, {@link #HINT_PD_ALSO}, {@link #HINT_STRIKE} */
        boolean hasHint(Object weapon, int hint) throws Throwable;

        /** The plugin's public target getters: a ship or fighter, else null. */
        Object targetShip(Object plugin) throws Throwable;

        /** The plugin's public target getters: a missile, else null. */
        Object targetMissile(Object plugin) throws Throwable;

        /** {@link #STATE_HAS_TARGET}, {@link #STATE_FIRE} or {@link #STATE_OTHER}. */
        int state(Object plugin) throws Throwable;

        /** Writes {@link #STATE_HAS_TARGET} or {@link #STATE_FIRE} (no other state is ever written). */
        void setState(Object plugin, int state) throws Throwable;

        /** Vanilla's private target setter: the target, then the line-flag refresh. */
        void setTarget(Object plugin, Object body) throws Throwable;

        /** Vanilla's private validity test (it may clear an expired target itself). */
        boolean valid(Object plugin) throws Throwable;

        /** Vanilla's private on-target test, called with 0 as vanilla's promote does (the argument is unread). */
        boolean onTarget(Object plugin) throws Throwable;

        /** Vanilla's private conserve updater. */
        void updateConserve(Object plugin) throws Throwable;

        /** Vanilla's private conserve flag. */
        boolean conserve(Object plugin) throws Throwable;
    }

    /**
     * One seat's follow context, minted by the caller and passed to {@link #install}: the seat's wire id, its two
     * seams (the live rows, the fence), the sim tick, the id-by-kind resolve, the engine reach, the seat's re-assert
     * cap and its meters. A wrapper keeps the context it was last installed with; the meters are the gun-pass counts
     * a round line exports.
     *
     *
     */
    public static final class Seat {
        private final long seatWireId;
        private final AutofireFollowRows rows;
        private final AutofireFollowFence fence;
        private final SimClock clock;
        private final BodyResolve resolve;
        private final EngineReach reach;
        private final long[] counts = new long[METERS];
        /** Fence refusals by clause code; slot 0 = a code outside {@code 1..CLAUSE_CODES-1}. */
        private final int[] fenceByClause = new int[AutofireFollowFence.CLAUSE_CODES];
        private final Set<Object> foreignCounted = Collections.newSetFromMap(new IdentityHashMap<>());
        private long capTick = NEVER;
        private int capUsed;

        /**
         * @param seatWireId the seat's ship wire id ({@code > 0}: only a hull holder flies guns)
         */
        public Seat(long seatWireId, AutofireFollowRows rows, AutofireFollowFence fence, SimClock clock,
                BodyResolve resolve, EngineReach reach) {
            if (seatWireId <= 0) {
                throw new IllegalArgumentException("af_seat_wire_id " + seatWireId);
            }
            if (rows == null || fence == null || clock == null || resolve == null || reach == null) {
                throw new NullPointerException("af_seat_seam");
            }
            this.seatWireId = seatWireId;
            this.rows = rows;
            this.fence = fence;
            this.clock = clock;
            this.resolve = resolve;
            this.reach = reach;
        }

        public long seatWireId() {
            return seatWireId;
        }

        /** Meter {@code meter} ({@code 0..METERS-1}). */
        public long count(int meter) {
            return counts[meter];
        }

        /** Fence refusals under clause code {@code clause} ({@code 0..CLAUSE_CODES-1}). */
        public int fenceRefusals(int clause) {
            return fenceByClause[clause];
        }
    }

    /**
     * The engine binding of {@link EngineReach}: the vanilla-class test and the private members off the engine-name
     * table, the public reads off the API interfaces (resolved through the live plugin's class loader). Bound once at
     * install, per vanilla class; the per-pass calls are exact-typed method handles (no boxing, no argument arrays).
     * Private members need {@code setAccessible}: the name table never sets it, and the state enum is not public.
     *
     *
     */
    public static final class LiveReach implements EngineReach {
        private static final String API_PLUGIN = "com.fs.starfarer.api.combat.AutofireAIPlugin";
        private static final String[] HINT_NAMES = {"PD", "PD_ONLY", "PD_ALSO", "STRIKE"};
        private static final MethodType READ_Z = MethodType.methodType(boolean.class, Object.class);
        private static final MethodType READ_I = MethodType.methodType(int.class, Object.class);
        private static final MethodType READ_L = MethodType.methodType(Object.class, Object.class);
        private static final MethodType CALL_V = MethodType.methodType(void.class, Object.class);
        private static final MethodType WRITE_L = MethodType.methodType(void.class, Object.class, Object.class);
        private static final MethodType TEST_L = MethodType.methodType(boolean.class, Object.class, Object.class);

        private Class<?> lastTested;
        private boolean lastVerdict;
        private Class<?> bound;
        private Class<?> api;
        private MethodHandle hGetWeapon;
        private MethodHandle hGetTargetShip;
        private MethodHandle hGetTargetMissile;
        private MethodHandle hIsDisabled;
        private MethodHandle hUsesAmmo;
        private MethodHandle hGetAmmo;
        private MethodHandle hIsInBurst;
        private MethodHandle hHasAiHint;
        private MethodHandle hGetShip;
        private MethodHandle hGetAllWeapons;
        private MethodHandle hSetTarget;
        private MethodHandle hValid;
        private MethodHandle hOnTarget;
        private MethodHandle hUpdateConserve;
        private MethodHandle hGetState;
        private MethodHandle hPutState;
        private MethodHandle hGetConserve;
        private final Object[] hints = new Object[HINT_NAMES.length];
        private Object hasTargetValue;
        private Object fireValue;

        @Override
        public boolean isVanillaPlugin(Object plugin) {
            Class<?> c = plugin.getClass();
            if (c != lastTested) {
                lastVerdict = EngineSym.AF_PLUGIN_CLASS.names(c);
                lastTested = c;
            }
            return lastVerdict;
        }

        @Override
        public Class<?> bind(Object plugin) throws ReflectiveOperationException {
            Class<?> cls = plugin.getClass();
            if (cls == bound) {
                return api;
            }
            MethodHandles.Lookup lk = MethodHandles.lookup();
            Class<?> apiPlugin = Class.forName(API_PLUGIN, false, cls.getClassLoader());
            Method weaponGetter = apiPlugin.getMethod("getWeapon");
            Class<?> weaponApi = weaponGetter.getReturnType();
            Method shipGetter = weaponApi.getMethod("getShip");
            Method hintTest = null;
            for (Method m : weaponApi.getMethods()) {
                if ("hasAIHint".equals(m.getName()) && m.getParameterCount() == 1) {
                    hintTest = m;
                }
            }
            if (hintTest == null || !hintTest.getParameterTypes()[0].isEnum()) {
                throw new NoSuchMethodException("af_hint_test");
            }
            Object[] constants = hintTest.getParameterTypes()[0].getEnumConstants();
            Object[] hintValues = new Object[HINT_NAMES.length];
            for (int h = 0; h < HINT_NAMES.length; h++) {
                for (Object k : constants) {
                    if (((Enum<?>) k).name().equals(HINT_NAMES[h])) {
                        hintValues[h] = k;
                    }
                }
                if (hintValues[h] == null) {
                    throw new NoSuchFieldException("af_hint " + HINT_NAMES[h]);
                }
            }
            Field state = EngineSym.AF_STATE_FIELD.field(cls);
            Field conserve = EngineSym.AF_CONSERVE_FIELD.field(cls);
            Method set = EngineSym.AF_SET_TARGET_METHOD.method(cls);
            Method val = EngineSym.AF_VALID_METHOD.method(cls);
            Method upd = EngineSym.AF_CONSERVE_UPDATE_METHOD.method(cls);
            Method on = EngineSym.AF_SLEW_METHOD.method(cls);
            Field has = EngineSym.AF_STATE_HAS_TARGET.field(state.getType());
            Field fire = EngineSym.AF_STATE_FIRE.field(state.getType());
            for (AccessibleObject a : new AccessibleObject[] {state, conserve, set, val, upd, on, has, fire}) {
                a.setAccessible(true);
            }
            Object hasValue = has.get(null);
            Object fireValueRead = fire.get(null);
            if (hasValue == null || fireValueRead == null || hasValue == fireValueRead) {
                throw new IllegalStateException("af_state_constants");
            }
            hGetWeapon = lk.unreflect(weaponGetter).asType(READ_L);
            hGetTargetShip = lk.unreflect(apiPlugin.getMethod("getTargetShip")).asType(READ_L);
            hGetTargetMissile = lk.unreflect(apiPlugin.getMethod("getTargetMissile")).asType(READ_L);
            hIsDisabled = lk.unreflect(weaponApi.getMethod("isDisabled")).asType(READ_Z);
            hUsesAmmo = lk.unreflect(weaponApi.getMethod("usesAmmo")).asType(READ_Z);
            hGetAmmo = lk.unreflect(weaponApi.getMethod("getAmmo")).asType(READ_I);
            hIsInBurst = lk.unreflect(weaponApi.getMethod("isInBurst")).asType(READ_Z);
            hHasAiHint = lk.unreflect(hintTest).asType(TEST_L);
            hGetShip = lk.unreflect(shipGetter).asType(READ_L);
            hGetAllWeapons = lk.unreflect(shipGetter.getReturnType().getMethod("getAllWeapons")).asType(READ_L);
            hSetTarget = lk.unreflect(set).asType(WRITE_L);
            hValid = lk.unreflect(val).asType(READ_Z);
            hOnTarget = MethodHandles.insertArguments(lk.unreflect(on), 1, 0f).asType(READ_Z);
            hUpdateConserve = lk.unreflect(upd).asType(CALL_V);
            hGetState = lk.unreflectGetter(state).asType(READ_L);
            hPutState = lk.unreflectSetter(state).asType(WRITE_L);
            hGetConserve = lk.unreflectGetter(conserve).asType(READ_Z);
            System.arraycopy(hintValues, 0, hints, 0, hints.length);
            hasTargetValue = hasValue;
            fireValue = fireValueRead;
            api = apiPlugin;
            bound = cls;
            return apiPlugin;
        }

        @Override
        public Object weaponOf(Object plugin) throws Throwable {
            return (Object) hGetWeapon.invokeExact(plugin);
        }

        @Override
        public Object shipOf(Object weapon) throws Throwable {
            return (Object) hGetShip.invokeExact(weapon);
        }

        @Override
        public List<?> allWeapons(Object ship) throws Throwable {
            return (List<?>) (Object) hGetAllWeapons.invokeExact(ship);
        }

        @Override
        public boolean isDisabled(Object weapon) throws Throwable {
            return (boolean) hIsDisabled.invokeExact(weapon);
        }

        @Override
        public boolean usesAmmo(Object weapon) throws Throwable {
            return (boolean) hUsesAmmo.invokeExact(weapon);
        }

        @Override
        public int ammo(Object weapon) throws Throwable {
            return (int) hGetAmmo.invokeExact(weapon);
        }

        @Override
        public boolean isInBurst(Object weapon) throws Throwable {
            return (boolean) hIsInBurst.invokeExact(weapon);
        }

        @Override
        public boolean hasHint(Object weapon, int hint) throws Throwable {
            return (boolean) hHasAiHint.invokeExact(weapon, hints[hint]);
        }

        @Override
        public Object targetShip(Object plugin) throws Throwable {
            return (Object) hGetTargetShip.invokeExact(plugin);
        }

        @Override
        public Object targetMissile(Object plugin) throws Throwable {
            return (Object) hGetTargetMissile.invokeExact(plugin);
        }

        @Override
        public int state(Object plugin) throws Throwable {
            Object v = (Object) hGetState.invokeExact(plugin);
            return v == hasTargetValue ? STATE_HAS_TARGET : v == fireValue ? STATE_FIRE : STATE_OTHER;
        }

        @Override
        public void setState(Object plugin, int state) throws Throwable {
            Object v = state == STATE_FIRE ? fireValue : state == STATE_HAS_TARGET ? hasTargetValue : null;
            if (v == null) {
                throw new IllegalArgumentException("af_state_write");
            }
            hPutState.invokeExact(plugin, v);
        }

        @Override
        public void setTarget(Object plugin, Object body) throws Throwable {
            hSetTarget.invokeExact(plugin, body);
        }

        @Override
        public boolean valid(Object plugin) throws Throwable {
            return (boolean) hValid.invokeExact(plugin);
        }

        @Override
        public boolean onTarget(Object plugin) throws Throwable {
            return (boolean) hOnTarget.invokeExact(plugin);
        }

        @Override
        public void updateConserve(Object plugin) throws Throwable {
            hUpdateConserve.invokeExact(plugin);
        }

        @Override
        public boolean conserve(Object plugin) throws Throwable {
            return (boolean) hGetConserve.invokeExact(plugin);
        }
    }
}
