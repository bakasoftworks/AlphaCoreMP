package cc.starsector.server.runtime;

import cc.starsector.server.bridge.AutofireFollowBodyResolve;
import cc.starsector.server.bridge.AutofireFollowFence;
import cc.starsector.server.bridge.AutofireFollowInstall;
import cc.starsector.server.bridge.AutofireFollowProxy;
import cc.starsector.server.bridge.AutofireFollowRoundLine;
import cc.starsector.server.bridge.AutofireFollowRows;
import cc.starsector.server.bridge.EngineBackedCombatStepBoundary;
import cc.starsector.server.bridge.EngineCombatBinding;
import cc.starsector.server.bridge.RealEngineDemoRoster;
import cc.starsector.server.bridge.RealEngineVariantFacts;
import cc.starsector.server.bridge.VanillaAutofireFence;
import cc.starsector.server.names.EngineSym;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToLongFunction;

/**
 * The follow-proof family of {@link RealEngineAutofireFlyInProbeMain} ({@code --follow-proof 1}, descriptor
 * {@code gauntlet:2}): the autofire follow proxy, its follow step and {@link VanillaAutofireFence} run on the REAL
 * engine, headless, as ONE smoke arm. WHY a real-engine arm: the proxy's private engine handles, the interface proxy
 * over the engine's own plugin interface, its target / state writes and the fence's public-API mirror were proven
 * only against stand-ins; only the live engine shows that they bind and move the real gun.
 *
 * <p>The rig: seat 1 = the Onslaught (its autofire groups armed by the main's setup), seats 2 and 3 = two Mudskippers
 * parked side by side at the main's standoff, groups off, kept alive through the engine's own damage-taken stats:
 * armor at zero, hull at {@link #HULL_TAKEN} (a dead foe would end the arm, never prove anything; a hull mult of zero
 * makes the engine call the ship untargetable, so no autofire gun would ever pick it). Every vanilla plugin of every
 * Onslaught group is wrapped in place under ONE seat context: a probe-local rows seam answering the phase's scripted
 * block (or throwing), the live fence, the probe's tick, a probe-local id resolve (a ship row to the flown-in hull of
 * that wire id, a missile row to none). ONE gun whose plugin holds a foe after a settle window carries the row; every
 * other gun has none.
 *
 * <p>Phases, one block each: own pick, the other foe, a refused body (the seat's own hull), an unknown-missile row,
 * fire set, fire clear, then (when vanilla's own same-pass promote kept the follow's promote from running on a non
 * point-defense row gun) the point-defense arm on a point-defense gun holding a ship, a throwing rows seam, uninstall.
 * A settle-end hold census prints first: every gun's held target, state, range, arc miss and the live fence's answer
 * for each foe. Every check passes on an ENGINE read: the delegate's public
 * target getter, its private state through this class's OWN engine-name handles bound on the delegate's class (never
 * the proxy's), the gun's public firing and ammo reads, the groups' live lists. The seat's meter deltas print beside
 * each read and name the path that ran, never a check alone. The probe never calls the plugin's fire decision, its
 * validity test or its slew test (they draw randoms or write).
 *
 * <p>Exit: 0 AF_FOLLOW_PROVEN; 1 AF_FOLLOW_FAILED ({@code checks=} the failed names); 3 AF_FOLLOW_INCONCLUSIVE (the
 * rig: no gun held a foe, a foe died, the other foe refused by range or arc, or the promote never reached: vanilla's
 * own same-pass promote latched the fire state first on a non point-defense row gun and no point-defense gun held a
 * ship, or vanilla's refresh latched it first on the point-defense arm's opening pass); 2 a boundary threw (stack
 * printed).
 *
 * <p>Read-only beside every arm: the serve's own decision witness polls after every engine step (check
 * {@code decide_state}: a wrapped gun's row reads vanilla's state through the delegate and carries the follow mode),
 * and the engine's own default-AI test is read on every wrapped gun right after the wrap and right after the restore
 * (check {@code default_ai_flag}). {@code --follow-missiles 1} adds the missile arm: a foe's missiles and the rows
 * aimed at them (checks {@code missile_keep}, {@code missile_not_pd}, {@code missile_row}).
 *
 *
 *
 */
final class AutofireFollowRealEngineProbe {

    private static final String P = "af-flyin-probe";
    private static final String SHIP_API = "com.fs.starfarer.api.combat.ShipAPI";
    private static final String WEAPON_API = "com.fs.starfarer.api.combat.WeaponAPI";
    private static final String PLUGIN_API = "com.fs.starfarer.api.combat.AutofireAIPlugin";
    private static final String STATS_API = "com.fs.starfarer.api.combat.MutableShipStatsAPI";
    private static final String MUTABLE_STAT = "com.fs.starfarer.api.combat.MutableStat";
    private static final String FLUX_API = "com.fs.starfarer.api.combat.FluxTrackerAPI";
    private static final String IMMUNE_SOURCE = "cc_af_follow_probe";
    /**
     * The foes' hull damage-taken mult: positive, because the engine's targetable test refuses a ship whose hull mult
     * is at or below zero (its hull-damageable read), and vanilla autofire only picks a targetable ship, so a zero
     * here leaves every gun empty (census: the fence answered clause 9 on every gun for both foes). Small enough that
     * a whole arm of the Onslaught's fire leaves a Mudskipper far from dead.
     */
    private static final float HULL_TAKEN = 0.001f;
    private static final String ENGINE_API = "com.fs.starfarer.api.combat.CombatEngineAPI";
    private static final String FOG_API = "com.fs.starfarer.api.combat.FogOfWarAPI";
    private static final String ENTITY_API = "com.fs.starfarer.api.combat.CombatEntityAPI";

    private static final int FRAMES_BURN = 300;
    private static final int FRAMES_OWN = 180;
    private static final int FRAMES_OTHER = 240;
    private static final int FRAMES_REFUSED = 180;
    private static final int FRAMES_KIND3 = 120;
    private static final int FRAMES_FIRE_SET = 180;
    private static final int FRAMES_FIRE_CLEAR = 180;
    private static final int FRAMES_THROW = 120;
    /** The point-defense arm's clear window: long enough for a point-defense gun's chargedown to end (flak: 20). */
    private static final int FRAMES_PD_CLEAR = 60;
    /** Past the clear window, the frames the arm waits for vanilla's own refresh (seen as the follow's demote). */
    private static final int FRAMES_PD_REFRESH_WAIT = 120;
    private static final int QUIESCE_CAP = 900;
    private static final float QUIESCE_FLUX = 0.3f;
    /**
     * The cost arm's sizes: each timed window's engine steps, and each pure-read loop's batches (a batch's mean per
     * call; the warm figure = the median batch). A forced resolver rebuild reads a clock value below every real tick.
     *
     */
    private static final int FRAMES_COST = 240;
    private static final int READ_BATCHES = 21;
    private static final int READ_BATCH = 200;
    private static final long REBUILD_TICK_BASE = -1_000L;
    /** Seat 2 steps this far out of the fly-in corridor (away from the Onslaught) while seat 3 burns in. */
    private static final float EVICT = 1200f;
    /** Seat 3 parks this far from seat 2, across the line of fire: both inside the Onslaught's reach. */
    private static final float FOE_GAP = 250f;
    /**
     * The missile arm: missiles a phase (spawned side by side across the line of fire), their lateral spacing, the
     * frames a phase waits for a gun to hold one, and a row's frames (cut short once its missiles are gone).
     *
     */
    private static final int MISSILES_A_PHASE = 3;
    private static final float MISSILE_SPREAD = 90f;
    private static final int FRAMES_MISSILE_WAIT = 180;
    private static final int FRAMES_MISSILE_ROW = 90;
    private static final String GROUP_API = "com.fs.starfarer.api.combat.WeaponGroupAPI";

    private final RealEngineAutofireFlyInProbeMain.Rig rig;
    private final EngineCombatBinding binding;
    private final EngineBackedCombatStepBoundary step;
    private final float fixedDt;
    private final long[] wireIds;
    /** Index k = seat k + 1: the Onslaught, seat 2, seat 3 (seat 3 once flown in). */
    private final Object[] ships = new Object[3];
    private final ProbeRows rows;
    private final StateRead stateRead = new StateRead();
    private long tick;
    private long simTick;
    private long resolveCalls;
    private String stage = "setup";
    private float parkX;
    private float parkY;

    private Method getTargetShip;
    private Method isFiring;
    private Method usesAmmo;
    private Method getAmmo;
    private Method weaponId;
    private Method hasAiHint;
    private Object hintPd;
    private Method isAlive;
    private Method getMutableStats;
    private Method hullTakenMult;
    private Method armorTakenMult;
    private Method modifyMult;
    private Method getFluxTracker;
    private Method fluxLevel;
    private Method fluxVenting;
    private Method fluxVent;
    private Method getWeapon;
    private Method weaponRange;
    private Method weaponLocation;
    private Method weaponDisabled;
    private Method distanceFromArc;
    private Method shipFacing;
    private Method engineFog;
    private Method fogVisible;
    private Method statValue;
    private Method isTargetable;
    /** The settle window's length in frames and whether the foes are made damage-immune (the main's arguments). */
    private final int settleFrames;
    private final boolean immune;
    /**
     * The follow's production seams, each behind its own knob: {@code resolveLive} = the round's live body resolver
     * answers every row (else the probe's own seat-order lookup); {@code homeLive} = the round's live install home
     * takes and leaves the hull (else the probe's own install and uninstall walks); {@code costArm} = the timed
     * engine-step windows and the pure-read loops run (notes only: the verdict never reads them).
     *
     */
    private final boolean resolveLive;
    private final boolean homeLive;
    private final boolean costArm;
    /** The missile arm ({@code --follow-missiles 1}) and the vanilla missile weapon id it spawns. */
    private final boolean missileArm;
    private final String missileWeapon;
    /** Where the missiles spawn on the line to the foes: 0 = the Onslaught's collision edge, 1 = the foes. */
    private final float missileSpawnFrac;
    /** The live resolver's ship registry, seeded the serve's way off the fly-ins' stable map (live resolve only). */
    private ShipNetworkIdRegistry registry;
    private long registryCeiling;
    private AutofireFollowBodyResolve liveResolve;
    private AutofireFollowInstall home;
    private final AutofireFollowRoundLine roundLine = new AutofireFollowRoundLine();
    /** Non-null only while a cost window runs: each engine step's nanoseconds, filled by {@link #frame()}. */
    private long[] costNs;
    private int costN;
    private int stormRows = -1;
    private long readSink;
    private Method engineProjectiles;
    /**
     * The serve's own decision witness, read-only, polled after every engine step: seat 1 alone, round 0, the binding's
     * position map, a probe-built position-to-wire map (the serve's comes from its snapshot source), the binding's
     * non-minting missile id peek. Its rows print through {@link #decideTee}, which counts them.
     *
     */
    private final SeatAutofireDecisionWitness witness = new SeatAutofireDecisionWitness();
    private final Map<Long, Integer> witnessSeats;
    private final ToLongFunction<Object> missileIds;
    private DecideTee decideTee;
    private PrintStream decideOut;
    private int entityMapSize = -1;
    /** True while the missile phases run: the binding's minting missile read once a frame gives each missile its id. */
    private boolean mintMissiles;
    private boolean missileStopped;
    private int missilesSpawned;
    private Method isUsingDefaultAi;
    /** The wrapped guns the default-AI read met at the wrap ({group index, weapon}), read again after the restore. */
    private final List<Object[]> defaultAiSlots = new ArrayList<>();
    private int defaultAiWrappedTrue = -1;
    private int defaultAiWrappedFalse = -1;
    private int defaultAiRestoredTrue = -1;
    private int defaultAiRestoredFalse = -1;
    private int defaultAiFailed;
    private Method getTargetMissile;
    private Method spawnProjectile;
    private Method entityInPlay;
    private Method entityLocation;
    private Method entityOwner;
    private Object hintPdOnly;
    private Object hintPdAlso;
    private Object hintStrike;

    private AutofireFollowProxy.Seat seat;
    private final List<List<Object>> recorded = new ArrayList<>();
    private Object rowDelegate;
    private Object rowWeapon;
    private boolean rowUsesAmmo;
    private final StringBuilder passed = new StringBuilder();
    private final StringBuilder fails = new StringBuilder();
    private final StringBuilder inconclusive = new StringBuilder();
    private final StringBuilder notes = new StringBuilder();
    private int wrapped;
    /** {@code >= 0}: the running phase ends on the first frame from this one on in which the follow demoted. */
    private int stopOnDemoteFrom = -1;

    private AutofireFollowRealEngineProbe(RealEngineAutofireFlyInProbeMain.Rig rig, EngineCombatBinding binding,
            EngineBackedCombatStepBoundary step, Object srv, Object foe, float fixedDt, long tick, long[] wireIds,
            int settleFrames, boolean immune, boolean resolveLive, boolean homeLive, boolean costArm,
            boolean missileArm, String missileWeapon, float missileSpawnFrac) {
        this.rig = rig;
        this.settleFrames = settleFrames;
        this.immune = immune;
        this.resolveLive = resolveLive;
        this.homeLive = homeLive;
        this.costArm = costArm;
        this.missileArm = missileArm;
        this.missileWeapon = missileWeapon;
        this.missileSpawnFrac = missileSpawnFrac;
        this.witnessSeats = Collections.singletonMap(wireIds[0], 1);
        this.missileIds = binding::missileStableIdOrMinus1;
        this.binding = binding;
        this.step = step;
        this.fixedDt = fixedDt;
        this.tick = tick;
        this.wireIds = wireIds.clone();
        this.ships[0] = srv;
        this.ships[1] = foe;
        this.rows = new ProbeRows(wireIds[0]);
    }

    /**
     * Runs the family on the main's armed setup and EXITS the JVM with the verdict's code.
     *
     * @param seatWireIds the descriptor's three seat wire ids ({@code > 0}, seat order)
     * @param foeAt       seat 2's landing spot the main parked the Onslaught against (x, y)
     * @param settleFrames the settle window before the row gun is picked ({@code > 0} frames)
     * @param immune      {@code true} = both foes keep their armor and take a token of hull damage (the engine's own
     *                    damage-taken stats); {@code false} = vanilla damage
     * @param resolveLive {@code true} = the production body resolver over the binding answers every row (checked as
     *                    {@code resolve_live}); {@code false} = the probe's own seat-order lookup
     * @param homeLive    {@code true} = the production install home takes the hull (wraps) and leaves it (unwraps),
     *                    checked as {@code home_take} + {@code home_leave}; {@code false} = the probe's own walks
     * @param costArm     {@code true} = timed engine-step windows (FREE, FOLLOW, STORM, BARE) and pure-read loops,
     *                    printed as notes, never graded
     * @param missileArm  {@code true} = the missile arm (live resolve only): checks {@code missile_keep},
     *                    {@code missile_not_pd}, {@code missile_row}
     * @param missileWeapon the vanilla missile weapon id the arm spawns (a foe's)
     * @param missileSpawnFrac where on the line to the foes the arm spawns (0 = the Onslaught's edge, 1 = the foes)
     */
    static void run(RealEngineAutofireFlyInProbeMain.Rig rig, EngineCombatBinding binding,
            EngineBackedCombatStepBoundary step, Object srv, Object foe, float fixedDt, long tick,
            long[] seatWireIds, float[] foeAt, int settleFrames, boolean immune, boolean resolveLive,
            boolean homeLive, boolean costArm, boolean missileArm, String missileWeapon, float missileSpawnFrac) {
        AutofireFollowRealEngineProbe p = new AutofireFollowRealEngineProbe(rig, binding, step, srv, foe, fixedDt,
                tick, seatWireIds, settleFrames, immune, resolveLive, homeLive, costArm, missileArm, missileWeapon,
                missileSpawnFrac);
        int code;
        try {
            code = p.go(foeAt);
        } catch (Throwable t) {
            Throwable cause = RealEngineAutofireFlyInProbeMain.unwrap(t);
            System.out.println(P + "-end verdict=AF_FOLLOW_BOUNDARY stage=" + p.stage + " tick=" + p.tick
                    + " boundary=" + cause.getClass().getName() + ": " + cause.getMessage());
            cause.printStackTrace(System.out);
            code = 2;
        }
        System.out.flush();
        System.exit(code);
    }

    private int go(float[] foeAt) throws Exception {
        bindApi();

        // ---- Seat 3: autofire held off while it burns in (seat 2 stepped out of the corridor), then both foes
        // parked beside each other at seat 2's landing spot, the spot the main parked the Onslaught against. ----
        stage = "seat3";
        RealEngineAutofireFlyInProbeMain.ensureAutofire(rig, ships[0], false);
        if (immune) {
            makeImmune(ships[1]);
        }
        float parkDir = foeAt[0] >= 0f ? 1f : -1f;
        place(ships[1], foeAt[0] + parkDir * EVICT, foeAt[1]);
        ships[2] = RealEngineAutofireFlyInProbeMain.flyIn(3, step, fixedDt, tick);
        tick++;
        if (resolveLive && !seedRegistry()) {
            return end();
        }
        RealEngineAutofireFlyInProbeMain.ensureAutofire(rig, ships[2], false);
        if (immune) {
            makeImmune(ships[2]);
        }
        for (int f = 0; f < FRAMES_BURN; f++) {
            frame();
        }
        parkX = foeAt[0];
        parkY = foeAt[1];
        parkFoes();
        int armed = RealEngineAutofireFlyInProbeMain.ensureAutofire(rig, ships[0], true);
        System.out.println(P + " follow_setup seat3_parked tick=" + tick + " owners=" + owner(ships[0]) + ","
                + owner(ships[1]) + "," + owner(ships[2]) + " foe_w" + wireIds[1] + "=" + at(ships[1])
                + " foe_w" + wireIds[2] + "=" + at(ships[2]) + " srv=" + at(ships[0])
                + " autofire_groups_armed=" + armed);
        if (armed == 0) {
            inconclusive("no_autofire_groups");
            return end();
        }

        // ---- Install: every slot of every group recorded, then wrapped in place under ONE seat context. ----
        stage = "install";
        Object settings = RealEngineVariantFacts.settings();
        VanillaAutofireFence fence =
                new VanillaAutofireFence(rig.engine, settings, VanillaAutofireFence.liveFiringTime());
        AutofireFollowProxy.BodyResolve resolver = this::resolve;
        if (resolveLive) {
            liveResolve = AutofireFollowBodyResolve.live(binding, () -> registry, () -> simTick);
            resolver = (wireId, rowKind) -> {
                resolveCalls++;
                return liveResolve.bodyFor(wireId, rowKind);
            };
        }
        List<?> groups = groups();
        int slots = 0;
        if (homeLive) {
            // The round's own home takes the hull: lists recorded first (the identity walks read them), then ONE take
            // (mode on = wrapped at once); its Seat is minted inside and joins the round line before the install.
            //
            for (Object g : groups) {
                List<?> ais = aisOf(g);
                recorded.add(new ArrayList<Object>(ais));
                slots += ais.size();
            }
            home = AutofireFollowInstall.live(binding, rows, () -> simTick, resolver, roundLine, true);
            home.take(wireIds[0], ships[0]);
            seat = home.seatOrNull(wireIds[0]);
            if (seat == null) {
                System.out.println(P + " follow home_take seat=none failures=" + home.failures() + " tick=" + tick);
                check(false, "home_take");
                return end();
            }
        } else {
            seat = new AutofireFollowProxy.Seat(wireIds[0], rows, fence, () -> simTick, resolver,
                    new AutofireFollowProxy.LiveReach());
            for (Object g : groups) {
                List<?> ais = aisOf(g);
                recorded.add(new ArrayList<Object>(ais));
                slots += ais.size();
                wrapped += AutofireFollowProxy.install(ais, seat);
            }
        }
        int freshWrappers = 0;
        int freshMismatch = 0;
        List<?> fresh = groups();
        if (fresh.size() != recorded.size()) {
            freshMismatch++;
        }
        for (int gi = 0; gi < fresh.size() && gi < recorded.size(); gi++) {
            List<?> ais = aisOf(fresh.get(gi));
            List<Object> rec = recorded.get(gi);
            for (int i = 0; i < ais.size(); i++) {
                Object slot = ais.get(i);
                if (AutofireFollowProxy.mountOf(slot) != -1) {
                    freshWrappers++;
                    if (i >= rec.size() || AutofireFollowProxy.delegateOf(slot) != rec.get(i)) {
                        freshMismatch++;
                    }
                }
            }
        }
        if (homeLive) {
            // The take's wraps, read back off the live lists after it.
            wrapped = freshWrappers;
            long notVanilla = seat.count(AutofireFollowProxy.NOT_VANILLA);
            boolean hullOk = home.hullOf(wireIds[0]) == ships[0];
            boolean ran = home.installRan(wireIds[0]);
            long failures = home.failures();
            System.out.println(P + " follow home_take hull=" + (hullOk ? "srv" : bodyName(home.hullOf(wireIds[0])))
                    + " install_ran=" + ran + " failures=" + failures + " wrappers=" + freshWrappers
                    + " slots=" + slots + " not_vanilla=" + notVanilla + " fresh_mismatch=" + freshMismatch
                    + " tick=" + tick);
            // Flips if the take misses a real group's list, wraps a non-vanilla slot, records another hull or fails.
            check(hullOk && ran && failures == 0 && wrapped >= 1 && wrapped == slots - notVanilla, "home_take");
        }

        // ---- The engine's own default-AI test on every wrapped gun, right after the wrap (no engine write). ----
        defaultAiRead(true);

        // ---- Settle (no block: every gun FREE), then pick the row gun off the delegates' own targets. ----
        stage = "settle";
        long[] m0 = meters();
        Hold hold = new Hold();
        for (int f = 0; f < settleFrames; f++) {
            frame();
            hold.frame(f, foesHeld());
        }
        long[] m1 = meters();
        census(fence, hold);
        if (liveResolve != null) {
            resolveLiveCheck();
        }
        long settlePasses = passes(m1, m0);
        boolean bindOk = wrapped >= 1 && seat.count(AutofireFollowProxy.INSTALL_FAILED) == 0
                && freshWrappers == wrapped && freshMismatch == 0 && settlePasses > 0;

        stage = "choose";
        List<?> weapons = (List<?>) rig.shipGetAllWeapons.invoke(ships[0]);
        Candidate best = null;
        Candidate pdBest = null;
        int candidates = 0;
        int precheckThrows = 0;
        String precheckThrow = "-";
        for (int gi = 0; bindOk && gi < recorded.size(); gi++) {
            List<?> ais = aisOf(groups().get(gi));
            for (int i = 0; i < ais.size(); i++) {
                int mount = AutofireFollowProxy.mountOf(ais.get(i));
                if (mount < 0 || mount >= weapons.size()) {
                    continue;
                }
                Object delegate = AutofireFollowProxy.delegateOf(ais.get(i));
                int held = seatOf(getTargetShip.invoke(delegate));
                if (held != 1 && held != 2) {
                    continue;
                }
                candidates++;
                Object weapon = weapons.get(mount);
                int otherSeat = held == 1 ? 2 : 1;
                int pre;
                try {
                    pre = fence.refusingClause(weapon, ships[0], ships[otherSeat], AutofireFollowBlock.KIND_SHIP,
                            delegate);
                } catch (RuntimeException e) {
                    pre = -1;
                    if (precheckThrows++ == 0) {
                        precheckThrow = RealEngineAutofireFlyInProbeMain.unwrap(e).getClass().getName();
                    }
                }
                boolean pd = (Boolean) hasAiHint.invoke(weapon, hintPd);
                boolean ammo = (Boolean) usesAmmo.invoke(weapon);
                // Rank: the other foe passes the fence now; a point-defense gun (vanilla's same-pass promote skips
                // a point-defense gun holding a ship, so only there can the follow's own promote run); no ammo.
                int score = (pre == AutofireFollowFence.PASS ? 4 : 0) + (pd ? 2 : 0) + (ammo ? 0 : 1);
                Candidate cand = new Candidate(gi, i, mount, delegate, weapon, held, otherSeat, pre, pd, ammo, score);
                if (best == null || score > best.score) {
                    best = cand;
                }
                if (pd && pdBest == null) {
                    pdBest = cand;
                }
            }
        }
        String gun = best == null ? "none" : "mount=" + best.mount + " group=" + best.group + " slot=" + best.slot
                + " weapon=" + weaponId.invoke(best.weapon) + " pd=" + best.pd + " uses_ammo=" + best.ammo
                + " holds=w" + wireIds[best.held] + " other=w" + wireIds[best.other]
                + " other_precheck=" + best.precheck;
        gun += pdBest == null ? " pd_gun=none" : " pd_gun=mount:" + pdBest.mount + ":" + weaponId.invoke(pdBest.weapon)
                + ":holds_w" + wireIds[pdBest.held];
        System.out.println(P + " follow install groups=" + recorded.size() + " slots=" + slots
                + " wrapped=" + wrapped + " install_failed=" + seat.count(AutofireFollowProxy.INSTALL_FAILED)
                + " not_vanilla=" + seat.count(AutofireFollowProxy.NOT_VANILLA)
                + " fresh_wrappers=" + freshWrappers + " fresh_mismatch=" + freshMismatch
                + " settle_frames=" + settleFrames + " settle_passes=" + settlePasses
                + " settle_meters[" + meterDeltas(m1, m0) + "] plugin_classes=" + pluginClasses()
                + " candidates=" + candidates
                + " precheck_throws=" + precheckThrows + " precheck_throw=" + precheckThrow
                + " row_gun[" + gun + "] tick=" + tick);
        check(bindOk, "bind");
        if (!bindOk) {
            return end(); // the premise failed: the phases would read nothing the proxy did
        }
        if (best == null) {
            inconclusive("no_gun_held_a_foe");
            return end();
        }
        rowDelegate = best.delegate;
        rowWeapon = best.weapon;
        rowUsesAmmo = best.ammo;
        int mount = best.mount;

        // ---- (a) own pick: the row names the body the delegate holds now, fire bit set. ----
        Object own = getTargetShip.invoke(rowDelegate);
        int ownSeat = seatOf(own);
        if (ownSeat != 1 && ownSeat != 2) {
            inconclusive("own_pick_lost");
            return end();
        }
        int otherSeat = ownSeat == 1 ? 2 : 1;
        Phase a = runPhase("own_pick", shipRow(mount, ownSeat, true), false, FRAMES_OWN, ships[ownSeat]);
        check(a.d(AutofireFollowProxy.REASSERT) == 0 && a.d(AutofireFollowProxy.FREE_FENCE) == 0
                && a.d(AutofireFollowProxy.FOLLOW) > 0 && a.endHeld == ships[ownSeat], "own_pick");

        // ---- (b) the other foe: the follow must move the real gun. ----
        Phase b = runPhase("other", shipRow(mount, otherSeat, true), false, FRAMES_OTHER, ships[otherSeat]);
        if (b.d(AutofireFollowProxy.REASSERT) >= 1) {
            check(b.heldRowAfterFirstReassert, "reassert_other");
        } else if (b.d(AutofireFollowProxy.FREE_FENCE) > 0 && onlyClauses(b, 14, 15)) {
            inconclusive("other_fence_refused_range_or_arc");
        } else {
            check(false, "reassert_other");
        }

        // ---- (c) a refused body: the seat's own hull (a ship row). ----
        Phase c = runPhase("refused", shipRow(mount, 0, true), false, FRAMES_REFUSED, ships[0]);
        int clause = soleClause(c);
        check(c.d(AutofireFollowProxy.FREE_FENCE) >= 1 && clause > 0 && c.holdSelf == 0
                && c.d(AutofireFollowProxy.REASSERT) == 0, "fence_refused");

        // ---- (d) an unknown-missile row (kind 3, id 0): never steers. ----
        AutofireFollowBlock kind3 = AutofireFollowBlock.of(new int[] {mount},
                new int[] {AutofireFollowBlock.KIND_MISSILE_UNKNOWN | AutofireFollowBlock.KF_FIRE}, new int[] {0});
        Phase d = runPhase("kind3", kind3, false, FRAMES_KIND3, null);
        check(d.d(AutofireFollowProxy.FREE_MISSILE_UNKNOWN) >= 1 && d.d(AutofireFollowProxy.REASSERT) == 0,
                "kind3_free");

        // ---- (e) fire set, then (f) fire clear, on the body the delegate holds. ----
        int heldSeat = seatOf(getTargetShip.invoke(rowDelegate));
        if (heldSeat != 1 && heldSeat != 2) {
            heldSeat = otherSeat;
        }
        Phase e = runPhase("fire_set", shipRow(mount, heldSeat, true), false, FRAMES_FIRE_SET, ships[heldSeat]);
        boolean fired = e.firingFrames > 0 || (rowUsesAmmo && e.ammo1 < e.ammo0);
        boolean promoteOwedToPd = false;
        if (e.d(AutofireFollowProxy.PROMOTE) >= 1) {
            check(e.promoteFireFrames >= 1 && fired, "fire_set");
        } else if (!best.pd) {
            promoteOwedToPd = true; // vanilla's own same-pass promote latched first: the point-defense arm owes it
        } else {
            check(false, "fire_set");
        }
        Phase f = runPhase("fire_clear", shipRow(mount, heldSeat, false), false, FRAMES_FIRE_CLEAR,
                ships[heldSeat]);
        check(f.d(AutofireFollowProxy.FOLLOW) >= 1 && f.fireAfterFollow == 0, "fire_clear");

        // ---- (f') the point-defense arm: the follow's own promote, reachable only on a point-defense gun. ----
        if (promoteOwedToPd) {
            if (pdBest == null) {
                inconclusive("fire_set_promote_unreached");
            } else {
                pdArm(pdBest);
            }
        }

        // ---- (f''') the missile arm: a foe's missiles and the rows aimed at them (live resolve only). ----
        if (missileArm) {
            missileArm(best);
        }

        // ---- (f'') the cost arm: timed engine steps on the wrapped hull, then pure reads (notes, never graded). ----
        CostWindow costFree = null;
        CostWindow costFollow = null;
        CostWindow costStorm = null;
        if (costArm) {
            costFree = costWindow("FREE", null);
            costFollow = costWindow("FOLLOW", followRowAt(mount, heldSeat));
            costStorm = costWindow("STORM", stormRowsAt());
            costReads(fence, best.group, best.slot);
            costAlternating();
        }

        // ---- (g) the rows seam throws: every gun FREE, every frame steps, the gun still answers. ----
        Phase g = runPhase("throw", null, true, FRAMES_THROW, null);
        boolean readsAnswer;
        try {
            getTargetShip.invoke(rowDelegate);
            isFiring.invoke(rowWeapon);
            readsAnswer = true;
        } catch (ReflectiveOperationException ex) {
            readsAnswer = false;
            System.out.println(P + " follow_read_after_throw_failed " + ex.getClass().getName());
        }
        check(g.d(AutofireFollowProxy.FREE_THROW) >= 1 && g.stepped == g.planned && g.escaped == null
                && readsAnswer, "throw_free");

        // ---- (h) uninstall: vanilla's own objects back in every slot, by identity. ----
        stage = homeLive ? "leave" : "uninstall";
        int restored = 0;
        if (homeLive) {
            int before = wrappersLive();
            home.leave(wireIds[0]);
            restored = before - wrappersLive();
        } else {
            List<?> live = groups();
            for (Object grp : live) {
                restored += AutofireFollowProxy.uninstall(aisOf(grp));
            }
        }
        int identityBreaks = 0;
        int wrappersLeft = 0;
        List<?> after = groups();
        if (after.size() != recorded.size()) {
            identityBreaks++;
        }
        for (int gi = 0; gi < after.size() && gi < recorded.size(); gi++) {
            List<?> ais = aisOf(after.get(gi));
            List<Object> rec = recorded.get(gi);
            if (ais.size() != rec.size()) {
                identityBreaks++;
            }
            for (int i = 0; i < ais.size() && i < rec.size(); i++) {
                if (ais.get(i) != rec.get(i)) {
                    identityBreaks++;
                }
                if (AutofireFollowProxy.mountOf(ais.get(i)) != -1) {
                    wrappersLeft++;
                }
            }
        }
        defaultAiRead(false);
        long[] u0 = meters();
        long t0 = tick;
        frame();
        long passesAfter = passes(meters(), u0);
        System.out.println(P + " follow phase=uninstall frames=1/1 ticks=" + t0 + "-" + tick
                + " via=" + (homeLive ? "home_leave" : "probe") + " restored=" + restored + "/" + wrapped
                + " identity_breaks=" + identityBreaks
                + " wrappers_left=" + wrappersLeft + " passes_after=" + passesAfter);
        check(restored == wrapped && identityBreaks == 0 && wrappersLeft == 0 && passesAfter == 0,
                "uninstall_identity");
        if (homeLive) {
            // The leave unwraps the hull RECORDED at the take and empties the record.
            boolean hullGone = home.hullOf(wireIds[0]) == null;
            long failures = home.failures();
            System.out.println(P + " follow home_leave hull=" + (hullGone ? "none" : "kept")
                    + " install_ran=" + home.installRan(wireIds[0]) + " failures=" + failures
                    + " restored=" + restored + "/" + wrapped + " identity_breaks=" + identityBreaks
                    + " wrappers_left=" + wrappersLeft + " passes_after=" + passesAfter);
            // Flips if the leave misses a list, leaves a wrapper or a foreign slot, keeps the record or fails.
            check(hullGone && failures == 0 && restored == wrapped && identityBreaks == 0 && wrappersLeft == 0
                    && passesAfter == 0, "home_leave");
        }
        if (costArm && costFree != null) {
            CostWindow bare = costWindow("BARE", null);
            costDerived(costFree, costFollow, costStorm, bare);
        }
        decideStateCheck();
        return end();
    }

    /**
     * The point-defense arm: the follow's OWN promote on the real engine. WHY: vanilla promotes a non point-defense
     * gun to fire inside the same advance pass, ahead of the follow step, so on such a gun the follow's promote never
     * gets a pass; a point-defense gun holding a ship skips that same-pass promote, so there the follow's promote is
     * the one that starts the gun. A clear window first (fire bit off: the gun demoted and idle by its end, an engine
     * firing read), ended on the pass right after vanilla's own refresh (a point-defense gun holding a ship re-picks
     * and re-promotes only there), then the fire bit set with no vent frames between, so the opening pass meets the
     * demoted state with vanilla's next refresh still ahead.
     * Checks: {@code fire_clear_pd} (the gun stopped) and {@code fire_set_pd} (a promote, the fire state after it and
     * the gun firing from that frame, not before). Vanilla's own refresh landing first on the opening pass reads
     * INCONCLUSIVE ({@code pd_promote_preempted}), never a red.
     */
    private void pdArm(Candidate pd) throws Exception {
        Object keepDelegate = rowDelegate;
        Object keepWeapon = rowWeapon;
        boolean keepAmmo = rowUsesAmmo;
        rowDelegate = pd.delegate;
        rowWeapon = pd.weapon;
        rowUsesAmmo = pd.ammo;
        try {
            int held = seatOf(getTargetShip.invoke(rowDelegate));
            if (held != 1 && held != 2) {
                held = pd.held;
            }
            // End the clear on the pass right after vanilla's own refresh promoted (the follow demoted it at once):
            // vanilla's next refresh is then at least half its refresh interval away, so the set phase's opening
            // pass meets the demoted state instead of racing vanilla's refresh for it.
            stopOnDemoteFrom = FRAMES_PD_CLEAR - 1;
            Phase clear;
            try {
                clear = runPhase("pd_clear", shipRow(pd.mount, held, false), false,
                        FRAMES_PD_CLEAR + FRAMES_PD_REFRESH_WAIT, ships[held]);
            } finally {
                stopOnDemoteFrom = -1;
            }
            check(clear.d(AutofireFollowProxy.FOLLOW) >= 1 && clear.fireAfterFollow == 0 && !clear.endFiring,
                    "fire_clear_pd");
            Phase set = runPhase("pd_fire_set", shipRow(pd.mount, held, true), false, FRAMES_FIRE_SET, ships[held],
                    false);
            if (set.d(AutofireFollowProxy.PROMOTE) >= 1) {
                check(set.promoteFireFrames >= 1 && set.firingFromPromote >= 1
                        && set.firstFiringFrame >= set.firstPromoteFrame, "fire_set_pd");
                note("promote_on_non_pd_row_gun_unreached");
            } else if (set.firstState == StateRead.FIRE) {
                inconclusive("pd_promote_preempted");
            } else {
                check(false, "fire_set_pd");
            }
        } finally {
            rowDelegate = keepDelegate;
            rowWeapon = keepWeapon;
            rowUsesAmmo = keepAmmo;
        }
    }

    // ---- the settle census ----

    /**
     * The settle window's per-frame hold tally: how many slot plugins held a foe each frame. WHY: a census read only
     * at the window's end cannot tell "never acquired" from "acquired, then dropped".
     *
     */
    private static final class Hold {
        int frames;
        int first = -1;
        int last = -1;
        int max;

        void frame(int f, int held) {
            if (held > 0) {
                frames++;
                if (first < 0) {
                    first = f;
                }
                last = f;
                max = Math.max(max, held);
            }
        }
    }

    /** The recorded slot plugins (vanilla's, or a foreign one the install left in place) holding seat 2 or 3 now. */
    private int foesHeld() throws Exception {
        int n = 0;
        for (List<Object> rec : recorded) {
            for (Object plugin : rec) {
                Object t = plugin == null ? null : getTargetShip.invoke(plugin);
                if (t != null && (t == ships[1] || t == ships[2])) {
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * The settle-end hold census: one line a gun (its slot plugin's target and autofire state, the gun's range, its
     * distance and arc miss to each foe, the live fence's answer for each foe, disabled, point defense, ammo), then
     * one summary line (the counts, the owner-0 fog read of each foe, the foes' hull damage-taken stat, the
     * Onslaught's facing and the settle's hold tally). WHY: an arm that finds no gun holding a foe must name the
     * vanilla gate that kept every gun empty, read off the engine, before any rig knob is turned. Pure reads (the
     * fence writes nothing); runs whether or not the install bound, on the delegate of a wrapped slot or the slot's
     * own plugin otherwise.
     *
     */
    private void census(VanillaAutofireFence fence, Hold hold) throws Exception {
        List<?> weapons = (List<?>) rig.shipGetAllWeapons.invoke(ships[0]);
        List<?> live = groups();
        int guns = 0;
        int[] heldBy = new int[5]; // none, self, seat 2, seat 3, else
        int[] states = new int[4]; // OTHER, HAS_TARGET, FIRE, unreadable
        int pass2 = 0;
        int pass3 = 0;
        int fenceThrows = 0;
        int disabledGuns = 0;
        for (int gi = 0; gi < live.size(); gi++) {
            List<?> ais = aisOf(live.get(gi));
            for (int i = 0; i < ais.size(); i++) {
                Object slot = ais.get(i);
                Object plugin = AutofireFollowProxy.mountOf(slot) != -1 ? AutofireFollowProxy.delegateOf(slot) : slot;
                if (plugin == null) {
                    continue;
                }
                guns++;
                Object weapon = getWeapon.invoke(plugin);
                Object tgt = getTargetShip.invoke(plugin);
                int k = seatOf(tgt);
                heldBy[tgt == null ? 0 : k < 0 ? 4 : k + 1]++;
                String state;
                try {
                    int st = stateRead.read(plugin);
                    states[st]++;
                    state = stateName(st) + "/" + stateRead.ordinal(plugin);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    states[3]++;
                    state = "unread";
                }
                int[] clause = new int[3];
                for (int s = 1; s <= 2; s++) {
                    try {
                        clause[s] = fence.refusingClause(weapon, ships[0], ships[s], AutofireFollowBlock.KIND_SHIP,
                                plugin);
                    } catch (RuntimeException e) {
                        clause[s] = -1;
                        fenceThrows++;
                    }
                }
                pass2 += clause[1] == AutofireFollowFence.PASS ? 1 : 0;
                pass3 += clause[2] == AutofireFollowFence.PASS ? 1 : 0;
                boolean disabled = (Boolean) weaponDisabled.invoke(weapon);
                disabledGuns += disabled ? 1 : 0;
                Object wl = weaponLocation.invoke(weapon);
                float range = ((Number) weaponRange.invoke(weapon)).floatValue();
                String ammo = (Boolean) usesAmmo.invoke(weapon) ? String.valueOf(getAmmo.invoke(weapon)) : "-";
                System.out.println(P + " follow census g=" + gi + " s=" + i + " mount=" + indexOf(weapons, weapon)
                        + " weapon=" + weaponId.invoke(weapon) + " tgt=" + bodyName(tgt) + " state=" + state
                        + " range=" + RealEngineAutofireFlyInProbeMain.f1(range)
                        + " dist_w" + wireIds[1] + "=" + dist(wl, ships[1])
                        + " dist_w" + wireIds[2] + "=" + dist(wl, ships[2])
                        + " arc_miss_w" + wireIds[1] + "=" + arcMiss(weapon, ships[1])
                        + " arc_miss_w" + wireIds[2] + "=" + arcMiss(weapon, ships[2])
                        + " fence_w" + wireIds[1] + "=" + clause[1] + " fence_w" + wireIds[2] + "=" + clause[2]
                        + " disabled=" + disabled + " pd=" + hasAiHint.invoke(weapon, hintPd)
                        + " ammo=" + ammo);
            }
        }
        Object fog = engineFog.invoke(rig.engine, 0);
        System.out.println(P + " follow census_sum guns=" + guns + " held_none=" + heldBy[0] + " held_self=" + heldBy[1]
                + " held_w" + wireIds[1] + "=" + heldBy[2] + " held_w" + wireIds[2] + "=" + heldBy[3]
                + " held_else=" + heldBy[4] + " state_other=" + states[0] + " state_has_target=" + states[1]
                + " state_fire=" + states[2] + " state_unread=" + states[3]
                + " fence_pass_w" + wireIds[1] + "=" + pass2 + " fence_pass_w" + wireIds[2] + "=" + pass3
                + " fence_throws=" + fenceThrows + " disabled=" + disabledGuns
                + " fog0_w" + wireIds[1] + "=" + (fog == null ? "null" : fogVisible.invoke(fog, ships[1]))
                + " fog0_w" + wireIds[2] + "=" + (fog == null ? "null" : fogVisible.invoke(fog, ships[2]))
                + " hull_taken_w" + wireIds[1] + "=" + hullTaken(ships[1])
                + " hull_taken_w" + wireIds[2] + "=" + hullTaken(ships[2])
                + " targetable_w" + wireIds[1] + "=" + isTargetable.invoke(ships[1])
                + " targetable_w" + wireIds[2] + "=" + isTargetable.invoke(ships[2])
                + " immune=" + immune + " srv=" + at(ships[0]) + " srv_facing="
                + RealEngineAutofireFlyInProbeMain.f1(((Number) shipFacing.invoke(ships[0])).floatValue())
                + " foe_w" + wireIds[1] + "=" + at(ships[1]) + " foe_w" + wireIds[2] + "=" + at(ships[2])
                + " foe_down=" + (foeDown(ships[1]) || foeDown(ships[2]))
                + " settle_frames=" + settleFrames + " hold_frames=" + hold.frames + " hold_first=" + hold.first
                + " hold_last=" + hold.last + " hold_max=" + hold.max + " tick=" + tick);
    }

    private static int indexOf(List<?> list, Object item) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == item) {
                return i;
            }
        }
        return -1;
    }

    private String dist(Object from, Object ship) throws Exception {
        Object to = rig.shipGetLocation.invoke(ship);
        float dx = rig.vecX.getFloat(to) - rig.vecX.getFloat(from);
        float dy = rig.vecY.getFloat(to) - rig.vecY.getFloat(from);
        return RealEngineAutofireFlyInProbeMain.f1((float) Math.sqrt(dx * dx + dy * dy));
    }

    private String arcMiss(Object weapon, Object ship) throws Exception {
        return RealEngineAutofireFlyInProbeMain.f1(
                ((Number) distanceFromArc.invoke(weapon, rig.shipGetLocation.invoke(ship))).floatValue());
    }

    private String hullTaken(Object ship) throws Exception {
        Object stats = getMutableStats.invoke(ship);
        return String.valueOf(((Number) statValue.invoke(hullTakenMult.invoke(stats))).floatValue());
    }

    // ---- the phase runner ----

    /** One phase's engine reads (frame ends) and the seat's meter / clause snapshots around it. */
    private static final class Phase {
        final String name;
        final int planned;
        int stepped;
        int quiesceFrames;
        long t0;
        long t1;
        long[] m0;
        long[] m1;
        int[] c0;
        int[] c1;
        int holdRow;
        int holdSelf;
        int holdSeat2;
        int holdSeat3;
        int holdNone;
        int holdElse;
        int fireStateFrames;
        int firingFrames;
        int lastFiringFrame = -1;
        int followFrames;
        int fireAfterFollow;
        int promoteFrames;
        int promoteFireFrames;
        int firstPromoteFrame = -1;
        int firstFiringFrame = -1;
        int firingFromPromote;
        int firstState = -1;
        boolean endFiring;
        boolean stoppedOnDemote;
        int firstReassertFrame = -1;
        boolean heldRowAfterFirstReassert;
        int ammo0 = -1;
        int ammo1 = -1;
        Object endHeld;
        String endState = "-";
        String escaped;
        boolean foeDown;

        Phase(String name, int planned) {
            this.name = name;
            this.planned = planned;
        }

        long d(int meter) {
            return m1[meter] - m0[meter];
        }

        int dc(int clause) {
            return c1[clause] - c0[clause];
        }
    }

    private Phase runPhase(String name, AutofireFollowBlock block, boolean throwRows, int frames, Object rowBody)
            throws Exception {
        return runPhase(name, block, throwRows, frames, rowBody, true);
    }

    /** {@code quiesceFirst false} chains a phase onto the one before it: no vent frames run in between. */
    private Phase runPhase(String name, AutofireFollowBlock block, boolean throwRows, int frames, Object rowBody,
            boolean quiesceFirst) throws Exception {
        stage = name;
        Phase ph = new Phase(name, frames);
        ph.quiesceFrames = quiesceFirst ? quiesce() : 0;
        parkFoes();
        ph.m0 = meters();
        ph.c0 = clauses();
        ph.ammo0 = ammo();
        ph.t0 = tick;
        rows.block = block;
        rows.throwNow = throwRows;
        long follow = seat.count(AutofireFollowProxy.FOLLOW);
        long reassert = seat.count(AutofireFollowProxy.REASSERT);
        long promote = seat.count(AutofireFollowProxy.PROMOTE);
        long demote = seat.count(AutofireFollowProxy.DEMOTE);
        try {
            for (int f = 0; f < frames; f++) {
                try {
                    frame();
                } catch (RuntimeException escape) {
                    if (!throwRows) {
                        throw escape;
                    }
                    ph.escaped = RealEngineAutofireFlyInProbeMain.unwrap(escape).getClass().getName();
                    break;
                }
                ph.stepped++;
                Object tgt = getTargetShip.invoke(rowDelegate);
                int st = stateRead.read(rowDelegate);
                boolean firing = (Boolean) isFiring.invoke(rowWeapon);
                long followNow = seat.count(AutofireFollowProxy.FOLLOW);
                long reassertNow = seat.count(AutofireFollowProxy.REASSERT);
                long promoteNow = seat.count(AutofireFollowProxy.PROMOTE);
                tally(ph, tgt, rowBody);
                if (st == StateRead.FIRE) {
                    ph.fireStateFrames++;
                }
                if (f == 0) {
                    ph.firstState = st;
                }
                if (promoteNow > promote && ph.firstPromoteFrame < 0) {
                    ph.firstPromoteFrame = f;
                }
                if (firing) {
                    ph.firingFrames++;
                    ph.lastFiringFrame = f;
                    if (ph.firstFiringFrame < 0) {
                        ph.firstFiringFrame = f;
                    }
                    if (ph.firstPromoteFrame >= 0) {
                        ph.firingFromPromote++;
                    }
                }
                ph.endFiring = firing;
                if (followNow > follow) {
                    ph.followFrames++;
                    if (st == StateRead.FIRE) {
                        ph.fireAfterFollow++;
                    }
                }
                if (reassertNow > reassert && ph.firstReassertFrame < 0) {
                    ph.firstReassertFrame = f;
                    ph.heldRowAfterFirstReassert = rowBody != null && tgt == rowBody;
                }
                if (promoteNow > promote) {
                    ph.promoteFrames++;
                    if (st == StateRead.FIRE) {
                        ph.promoteFireFrames++;
                    }
                }
                follow = followNow;
                reassert = reassertNow;
                promote = promoteNow;
                long demoteNow = seat.count(AutofireFollowProxy.DEMOTE);
                boolean demotedNow = demoteNow > demote;
                demote = demoteNow;
                if (stopOnDemoteFrom >= 0 && f >= stopOnDemoteFrom && demotedNow) {
                    ph.stoppedOnDemote = true;
                    break;
                }
            }
        } finally {
            rows.block = null;
            rows.throwNow = false;
        }
        ph.t1 = tick;
        ph.m1 = meters();
        ph.c1 = clauses();
        ph.ammo1 = ammo();
        ph.endHeld = getTargetShip.invoke(rowDelegate);
        ph.endState = stateName(stateRead.read(rowDelegate));
        ph.foeDown = foeDown(ships[1]) || foeDown(ships[2]);
        if (ph.foeDown) {
            inconclusive("foe_died_in_" + name);
        }
        System.out.println(P + " follow phase=" + name + " frames=" + ph.stepped + "/" + ph.planned
                + " ticks=" + ph.t0 + "-" + ph.t1 + " quiesce_frames=" + ph.quiesceFrames
                + " row=" + rowToken(block, throwRows)
                + " engine[hold_row=" + ph.holdRow + " hold_self=" + ph.holdSelf
                + " hold_w" + wireIds[1] + "=" + ph.holdSeat2 + " hold_w" + wireIds[2] + "=" + ph.holdSeat3
                + " hold_none=" + ph.holdNone + " hold_else=" + ph.holdElse
                + " fire_state_frames=" + ph.fireStateFrames + " firing_frames=" + ph.firingFrames
                + " last_firing_frame=" + ph.lastFiringFrame + " follow_frames=" + ph.followFrames
                + " fire_after_follow=" + ph.fireAfterFollow + " promote_frames=" + ph.promoteFrames
                + " promote_fire_frames=" + ph.promoteFireFrames + " first_promote_frame=" + ph.firstPromoteFrame
                + " first_firing_frame=" + ph.firstFiringFrame + " firing_from_promote=" + ph.firingFromPromote
                + " first_state=" + (ph.firstState < 0 ? "-" : stateName(ph.firstState)) + " end_firing=" + ph.endFiring
                + " stopped_on_demote=" + ph.stoppedOnDemote
                + " first_reassert_frame=" + ph.firstReassertFrame
                + " held_row_after_first_reassert=" + ph.heldRowAfterFirstReassert
                + " ammo=" + ph.ammo0 + "->" + ph.ammo1 + " end_held=" + bodyName(ph.endHeld)
                + " end_state=" + ph.endState + " foe_down=" + ph.foeDown + "]"
                + " meters[" + meterDeltas(ph.m1, ph.m0) + "] clauses[" + clauseDeltas(ph) + "]"
                + " escaped=" + (ph.escaped == null ? "none" : ph.escaped) + " flux=" + fluxText());
        return ph;
    }

    private void tally(Phase ph, Object tgt, Object rowBody) {
        if (rowBody != null && tgt == rowBody) {
            ph.holdRow++;
        }
        if (tgt == null) {
            ph.holdNone++;
        } else if (tgt == ships[0]) {
            ph.holdSelf++;
        } else if (tgt == ships[1]) {
            ph.holdSeat2++;
        } else if (tgt == ships[2]) {
            ph.holdSeat3++;
        } else {
            ph.holdElse++;
        }
    }

    // ---- the seams the seat context reads ----

    /** The rows seam: the phase's scripted block (null = every gun FREE), or a throw on the throw phase. */
    private static final class ProbeRows implements AutofireFollowRows {
        private final long expectWire;
        AutofireFollowBlock block;
        boolean throwNow;
        long calls;
        long wrongWire;

        ProbeRows(long expectWire) {
            this.expectWire = expectWire;
        }

        @Override
        public AutofireFollowBlock liveBlockFor(long seatWireId, long simTick) {
            calls++;
            if (seatWireId != expectWire) {
                wrongWire++;
            }
            if (throwNow) {
                throw new IllegalStateException("probe rows seam throw");
            }
            return block;
        }
    }

    // ---- the production seams' arms: the registry seed, the resolver's check ----

    /**
     * Seeds the live resolver's registry the serve's way: the reserved band's ceiling = the descriptor's largest seat
     * wire id, then every fly-in's stable id interned at its wire id. A seat the fly-ins never recorded, or a refused
     * intern, = INCONCLUSIVE {@code resolve_seed_missing} (the rig's deploy lane, not the resolver).
     *
     */
    private boolean seedRegistry() {
        stage = "resolve_seed";
        Map<Long, String> stable = RealEngineDemoRoster.seatStableIdByWireId();
        long ceiling = 0L;
        for (long w : RealEngineDemoRoster.descriptorSeatShipIds()) {
            ceiling = Math.max(ceiling, w);
        }
        int missing = 0;
        for (long w : wireIds) {
            if (!stable.containsKey(w)) {
                missing++;
            }
        }
        String refused = "-";
        if (missing == 0) {
            try {
                ShipNetworkIdRegistry seeded = new ShipNetworkIdRegistry(ceiling);
                for (Map.Entry<Long, String> e : stable.entrySet()) {
                    seeded.internReserved(e.getValue(), e.getKey());
                }
                registry = seeded;
            } catch (RuntimeException e) {
                refused = e.getClass().getName();
            }
        }
        registryCeiling = ceiling;
        StringBuilder map = new StringBuilder();
        for (Map.Entry<Long, String> e : new TreeMap<>(stable).entrySet()) {
            map.append(map.length() == 0 ? "" : ",").append(e.getKey()).append(':').append(e.getValue());
        }
        System.out.println(P + " follow resolve_seed ceiling=" + ceiling + " entries=" + stable.size()
                + " missing=" + missing + " refused=" + refused + " map=" + (map.length() == 0 ? "-" : map)
                + " tick=" + tick);
        if (registry == null) {
            inconclusive("resolve_seed_missing");
            return false;
        }
        return true;
    }

    /**
     * The production resolver read on the real engine right after the settle: each seat's wire id answers that seat's
     * own body on the ship tier, a ship's wire id answers no missile, an id past the reserved band answers nothing,
     * and no tier build threw.
     */
    private void resolveLiveCheck() {
        StringBuilder ships3 = new StringBuilder();
        boolean ok = true;
        for (int k = 0; k < ships.length && k < wireIds.length; k++) {
            Object body = liveResolve.bodyFor((int) wireIds[k], AutofireFollowBlock.KIND_SHIP);
            boolean hit = body != null && body == ships[k];
            ok &= hit;
            ships3.append(" ship_w").append(wireIds[k]).append('=').append(hit ? "ok" : "wrong:" + bodyName(body));
        }
        Object missile = liveResolve.bodyFor((int) wireIds[2], AutofireFollowBlock.KIND_MISSILE);
        Object past = liveResolve.bodyFor((int) (registryCeiling + 1), AutofireFollowBlock.KIND_SHIP);
        long failed = liveResolve.failedRebuilds();
        System.out.println(P + " follow resolve_live" + ships3 + " missile_w" + wireIds[2] + "=" + bodyName(missile)
                + " past_ceiling_w" + (registryCeiling + 1) + "=" + bodyName(past) + " rebuilds="
                + liveResolve.rebuilds() + " walked=" + liveResolve.bodiesWalked() + " failed=" + failed
                + " tick=" + tick);
        // Flips if the ship tier misses a real seat body, answers the wrong kind, invents an id or a build throws.
        check(ok && missile == null && past == null && failed == 0, "resolve_live");
    }

    /** Wrappers in the hull's live lists now (a slot whose mount reads back {@code != -1}). */
    private int wrappersLive() throws Exception {
        int n = 0;
        for (Object grp : groups()) {
            for (Object slot : aisOf(grp)) {
                if (AutofireFollowProxy.mountOf(slot) != -1) {
                    n++;
                }
            }
        }
        return n;
    }

    // ---- the cost arm (notes only: no check reads a figure below) ----

    /** A cost window's rows for one frame (read after the window's quiesce and park, so frame 0 sees the settled hull). */
    private interface BlockAt {
        AutofireFollowBlock at(int frame) throws Exception;
    }

    /** One timed window: each engine step's nanoseconds plus the seat's meter deltas over the window. */
    private static final class CostWindow {
        final String name;
        final long[] sorted;
        final long sum;
        final long passes;
        final long reasserts;
        final long fenceRefusals;

        CostWindow(String name, long[] ns, long passes, long reasserts, long fenceRefusals) {
            this.name = name;
            this.sorted = ns.clone();
            Arrays.sort(this.sorted);
            long s = 0;
            for (long v : ns) {
                s += v;
            }
            this.sum = s;
            this.passes = passes;
            this.reasserts = reasserts;
            this.fenceRefusals = fenceRefusals;
        }

        int frames() {
            return sorted.length;
        }

        /** The nearest-rank percentile ({@code -1} on an empty window). */
        long pct(int p) {
            if (sorted.length == 0) {
                return -1;
            }
            int i = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(sorted.length - 1, i))];
        }

        long max() {
            return sorted.length == 0 ? -1 : sorted[sorted.length - 1];
        }

        double mean() {
            return sorted.length == 0 ? 0d : (double) sum / sorted.length;
        }
    }

    /**
     * One timed window of {@link #FRAMES_COST} frames: the hull vented, the foes re-parked, then each engine step
     * timed while the rows read {@code rowsAt} (null = no block: every gun FREE, or no wrapper at all after the
     * leave). The window's figures are printed, never graded.
     */
    private CostWindow costWindow(String name, BlockAt rowsAt) throws Exception {
        stage = "cost_" + name;
        int quiesced = ventFully();
        parkFoes();
        String flux0 = fluxText();
        int proj0 = projectiles();
        long[] m0 = meters();
        long t0 = tick;
        long[] ns = new long[FRAMES_COST];
        costN = 0;
        costNs = ns;
        try {
            for (int f = 0; f < FRAMES_COST; f++) {
                rows.block = rowsAt == null ? null : rowsAt.at(f);
                frame();
            }
        } finally {
            costNs = null;
            rows.block = null;
        }
        long[] m1 = meters();
        CostWindow w = new CostWindow(name, Arrays.copyOf(ns, costN), passes(m1, m0),
                m1[AutofireFollowProxy.REASSERT] - m0[AutofireFollowProxy.REASSERT],
                m1[AutofireFollowProxy.FREE_FENCE] - m0[AutofireFollowProxy.FREE_FENCE]);
        System.out.println(P + " follow cost window=" + name + " frames=" + w.frames() + " ns_sum=" + w.sum
                + " ns_p50=" + w.pct(50) + " ns_p99=" + w.pct(99) + " ns_max=" + w.max() + " passes=" + w.passes
                + " reasserts=" + w.reasserts + " fence_refusals=" + w.fenceRefusals
                + (name.equals("STORM") ? " rows=" + stormRows : "") + " quiesce_frames=" + quiesced
                + " flux=" + flux0 + "->" + fluxText() + " projectiles=" + proj0 + "->" + projectiles()
                + " ticks=" + t0 + "-" + tick + " meters[" + meterDeltas(m1, m0) + "]");
        return w;
    }

    /**
     * The cost windows' shared prelude: a vent forced at any flux level (the phases' own quiesce vents only past its
     * threshold), then waited out, so every window, the unwrapped one included, starts on a hull just vented.
     */
    private int ventFully() throws Exception {
        Object tracker = getFluxTracker.invoke(ships[0]);
        if (tracker == null) {
            return 0;
        }
        if (!(Boolean) fluxVenting.invoke(tracker)) {
            fluxVent.invoke(tracker);
        }
        int n = 0;
        while (n < QUIESCE_CAP && (Boolean) fluxVenting.invoke(tracker)) {
            frame();
            n++;
        }
        return n;
    }

    /** The engine's live projectile count (a state read beside each cost window; bound on first use). */
    private int projectiles() throws Exception {
        if (engineProjectiles == null) {
            engineProjectiles = Class.forName(ENGINE_API, false, ships[0].getClass().getClassLoader())
                    .getMethod("getProjectiles");
        }
        return ((List<?>) engineProjectiles.invoke(rig.engine)).size();
    }

    /**
     * ALT: FREE and BARE interleaved frame by frame on one stretch of combat (wrapped on even frames, unwrapped on
     * odd ones, every wrap and unwrap outside the timer, through whichever home the run flies), so the machine's load
     * and the combat's drift fall on both arms alike; the pair's difference over the wrapped frames' passes = a FREE
     * pass's cost. Ends wrapped (the phases after it run on the wrapped hull). Notes only.
     */
    private void costAlternating() throws Exception {
        stage = "cost_ALT";
        int quiesced = ventFully();
        parkFoes();
        String flux0 = fluxText();
        int proj0 = projectiles();
        long[] m0 = meters();
        long t0 = tick;
        long[] ns = new long[2 * FRAMES_COST];
        int toggleMismatch = 0;
        costN = 0;
        costNs = ns;
        try {
            for (int f = 0; f < ns.length; f++) {
                boolean wrapNow = (f & 1) == 0;
                setWrapped(wrapNow);
                if (wrappersLive() != (wrapNow ? wrapped : 0)) {
                    toggleMismatch++;
                }
                frame();
            }
        } finally {
            costNs = null;
            rows.block = null;
            setWrapped(true);
        }
        long[] m1 = meters();
        int n = costN / 2;
        long[] onNs = new long[n];
        long[] offNs = new long[n];
        for (int i = 0; i < n; i++) {
            onNs[i] = ns[2 * i];
            offNs[i] = ns[2 * i + 1];
        }
        CostWindow on = new CostWindow("ALT_FREE", onNs, passes(m1, m0),
                m1[AutofireFollowProxy.REASSERT] - m0[AutofireFollowProxy.REASSERT],
                m1[AutofireFollowProxy.FREE_FENCE] - m0[AutofireFollowProxy.FREE_FENCE]);
        CostWindow off = new CostWindow("ALT_BARE", offNs, 0, 0, 0);
        for (CostWindow w : new CostWindow[] {on, off}) {
            System.out.println(P + " follow cost window=" + w.name + " frames=" + w.frames() + " ns_sum=" + w.sum
                    + " ns_p50=" + w.pct(50) + " ns_p99=" + w.pct(99) + " ns_max=" + w.max() + " passes=" + w.passes
                    + " reasserts=" + w.reasserts + " fence_refusals=" + w.fenceRefusals);
        }
        double delta = on.mean() - off.mean();
        double deltaP50 = on.pct(50) - off.pct(50);
        String perPass = on.passes > 0 ? String.valueOf(Math.round(delta * on.frames() / on.passes)) : "-";
        String perPassP50 = on.passes > 0 ? String.valueOf(Math.round(deltaP50 * on.frames() / on.passes)) : "-";
        String share = off.mean() > 0 ? pct2(delta / off.mean()) : "-";
        System.out.println(P + " follow cost alt interleaved=" + costN + " toggle_mismatch=" + toggleMismatch
                + " free_mean_ns=" + Math.round(on.mean()) + " bare_mean_ns=" + Math.round(off.mean())
                + " ns_per_pass=" + perPass + " ns_per_pass_p50=" + perPassP50 + " pass_share_pct=" + share
                + " quiesce_frames=" + quiesced + " flux=" + flux0 + "->" + fluxText() + " projectiles=" + proj0
                + "->" + projectiles() + " ticks=" + t0 + "-" + tick + " meters[" + meterDeltas(m1, m0) + "]");
        note("cost_alt_ns_per_pass:" + perPass);
        note("cost_alt_pass_share_pct:" + share);
    }

    /** Wraps (or unwraps) the hull through the run's home: the round's take / leave, else the probe's own walks. */
    private void setWrapped(boolean on) throws Exception {
        if (homeLive) {
            if (on) {
                home.take(wireIds[0], ships[0]);
            } else {
                home.leave(wireIds[0]);
            }
            return;
        }
        for (Object grp : groups()) {
            if (on) {
                AutofireFollowProxy.install(aisOf(grp), seat);
            } else {
                AutofireFollowProxy.uninstall(aisOf(grp));
            }
        }
    }

    /** FOLLOW: the row gun's own pick at the window's first frame (a foe it holds, else {@code fallbackSeat}). */
    private BlockAt followRowAt(int mount, int fallbackSeat) {
        AutofireFollowBlock[] row = new AutofireFollowBlock[1];
        return f -> {
            if (f == 0) {
                int own = seatOf(getTargetShip.invoke(rowDelegate));
                row[0] = shipRow(mount, own == 1 || own == 2 ? own : fallbackSeat, true);
            }
            return row[0];
        };
    }

    /**
     * STORM: one row per wrapped gun holding a foe at the window's first frame (mount order, at most the block's row
     * bound), every row's target flipped between the other foe and the held one each gun-change budget, so every gun
     * asks a re-assert as often as its budget allows and the seat's per-tick cap is met.
     */
    private BlockAt stormRowsAt() {
        AutofireFollowBlock[] flip = new AutofireFollowBlock[2];
        return f -> {
            if (f == 0) {
                TreeMap<Integer, Integer> heldByMount = new TreeMap<>();
                for (Object grp : groups()) {
                    for (Object slot : aisOf(grp)) {
                        int m = AutofireFollowProxy.mountOf(slot);
                        if (m < 0) {
                            continue;
                        }
                        int held = seatOf(getTargetShip.invoke(AutofireFollowProxy.delegateOf(slot)));
                        if (held == 1 || held == 2) {
                            heldByMount.put(m, held);
                        }
                    }
                }
                flip[0] = stormBlock(heldByMount, true);
                flip[1] = stormBlock(heldByMount, false);
                stormRows = flip[0].count();
            }
            return flip[(f / AutofireFollowProxy.GUN_CHANGE_TICKS) % 2];
        };
    }

    private AutofireFollowBlock stormBlock(Map<Integer, Integer> heldByMount, boolean other) {
        int n = Math.min(heldByMount.size(), AutofireFollowBlock.MAX_ROWS);
        int[] mounts = new int[n];
        int[] kf = new int[n];
        int[] ids = new int[n];
        int i = 0;
        for (Map.Entry<Integer, Integer> e : heldByMount.entrySet()) {
            if (i == n) {
                break;
            }
            int target = other ? (e.getValue() == 1 ? 2 : 1) : e.getValue();
            mounts[i] = e.getKey();
            kf[i] = AutofireFollowBlock.KIND_SHIP | AutofireFollowBlock.KF_FIRE;
            ids[i] = (int) wireIds[target];
            i++;
        }
        return AutofireFollowBlock.of(mounts, kf, ids);
    }

    /** One pure read timed by {@link #timeRead}: no engine write. */
    private interface Read {
        Object run() throws Exception;
    }

    /** {first call's ns, warm median ns a call}: the first call alone, then batches (each batch's mean a call). */
    private long[] timeRead(Read read) throws Exception {
        long s0 = System.nanoTime();
        Object first = read.run();
        long firstNs = System.nanoTime() - s0;
        long live = first == null ? 0 : 1;
        long[] perCall = new long[READ_BATCHES];
        for (int b = 0; b < READ_BATCHES; b++) {
            long s = System.nanoTime();
            for (int i = 0; i < READ_BATCH; i++) {
                live += read.run() == null ? 0 : 1;
            }
            perCall[b] = (System.nanoTime() - s) / READ_BATCH;
        }
        readSink += live; // keeps every answer live, so no loop is folded away
        Arrays.sort(perCall);
        return new long[] {firstNs, perCall[READ_BATCHES / 2]};
    }

    /**
     * The pure-read loops on the wrapped hull: the vanilla fence's refusing clause for the row gun against the foe it
     * holds; a forwarded {@code getTargetShip} on the row gun's wrapper against the same read on its delegate; under
     * the live resolver, a cached {@code bodyFor} and a forced tier rebuild (the clock read below every real tick,
     * restored in a {@code finally}).
     */
    private void costReads(VanillaAutofireFence fence, int group, int slot) throws Exception {
        stage = "cost_reads";
        int held = seatOf(getTargetShip.invoke(rowDelegate));
        int foeSeat = held == 1 || held == 2 ? held : 1;
        Object foeBody = ships[foeSeat];
        long[] fenceNs = timeRead(() -> fence.refusingClause(rowWeapon, ships[0], foeBody,
                AutofireFollowBlock.KIND_SHIP, rowDelegate));
        Object wrapper = aisOf(groups().get(group)).get(slot);
        boolean isWrapper = AutofireFollowProxy.mountOf(wrapper) != -1;
        long[] wrapNs = timeRead(() -> getTargetShip.invoke(wrapper));
        long[] delNs = timeRead(() -> getTargetShip.invoke(rowDelegate));
        String resolveText = " resolve=probe";
        if (liveResolve != null) {
            int wire = (int) wireIds[foeSeat];
            long[] cached = timeRead(() -> liveResolve.bodyFor(wire, AutofireFollowBlock.KIND_SHIP));
            long savedTick = simTick;
            long rebuildsBefore = liveResolve.rebuilds();
            long[] fake = {REBUILD_TICK_BASE};
            long[] rebuilt;
            try {
                rebuilt = timeRead(() -> {
                    simTick = --fake[0];
                    return liveResolve.bodyFor(wire, AutofireFollowBlock.KIND_SHIP);
                });
            } finally {
                simTick = savedTick;
            }
            resolveText = " resolve_cached_first_ns=" + cached[0] + " resolve_cached_ns=" + cached[1]
                    + " resolve_rebuild_first_ns=" + rebuilt[0] + " resolve_rebuild_ns=" + rebuilt[1]
                    + " forced_rebuilds=" + (liveResolve.rebuilds() - rebuildsBefore);
            note("cost_resolve_ns:" + cached[1]);
            note("cost_resolve_rebuild_ns:" + rebuilt[1]);
        }
        System.out.println(P + " follow cost reads batches=" + READ_BATCHES + "x" + READ_BATCH
                + " fence_first_ns=" + fenceNs[0] + " fence_ns=" + fenceNs[1] + " fence_foe=w" + wireIds[foeSeat]
                + " wrapper=" + isWrapper + " forward_first_ns=" + wrapNs[0] + " forward_ns=" + wrapNs[1]
                + " delegate_first_ns=" + delNs[0] + " delegate_ns=" + delNs[1] + resolveText
                + " sink=" + readSink);
        note("cost_fence_ns:" + fenceNs[1]);
        note("cost_forward_extra_ns:" + (wrapNs[1] - delNs[1]));
    }

    /**
     * The derived figures: an extra re-assert's cost = (STORM - FOLLOW) over STORM's extra re-asserts, with its share
     * of BARE's mean engine step. WHY no per-pass figure here: FREE - BARE across
     * SEPARATE windows read -4305 / +5407 / -5154 ns on three runs = the frame-cost drift between windows, not the
     * follow; the pass cost is the interleaved window's ({@code cost_alt_*}, costAlternating). The re-assert figure
     * rides separate windows too: a note that drifts the same way until an interleaved STORM / FOLLOW arm exists.
     *
     */
    private void costDerived(CostWindow free, CostWindow follow, CostWindow storm, CostWindow bare) {
        double bareMean = bare.mean();
        long extra = storm.reasserts - follow.reasserts;
        double raDelta = storm.mean() - follow.mean();
        double raDeltaP50 = storm.pct(50) - follow.pct(50);
        String perRa = extra > 0 ? String.valueOf(Math.round(raDelta * storm.frames() / extra)) : "-";
        String perRaP50 = extra > 0 ? String.valueOf(Math.round(raDeltaP50 * storm.frames() / extra)) : "-";
        String raShare = bareMean > 0 ? pct2(raDelta / bareMean) : "-";
        System.out.println(P + " follow cost derived bare_mean_ns=" + Math.round(bareMean)
                + " free_mean_ns=" + Math.round(free.mean()) + " follow_mean_ns=" + Math.round(follow.mean())
                + " storm_mean_ns=" + Math.round(storm.mean()) + " free_passes_per_frame="
                + (free.frames() == 0 ? "-" : String.valueOf(free.passes / free.frames()))
                + " extra_reasserts=" + extra + " ns_per_reassert=" + perRa + " ns_per_reassert_p50=" + perRaP50
                + " reassert_share_pct=" + raShare);
        note("cost_ns_per_reassert:" + perRa);
        note("cost_reassert_share_pct:" + raShare);
    }

    private static String pct2(double fraction) {
        return String.format(Locale.ROOT, "%.2f", fraction * 100d);
    }

    /** A ship row to the flown-in hull of that wire id (seat order); a missile row to none. */
    private Object resolve(int wireId, int rowKind) {
        resolveCalls++;
        if (rowKind != AutofireFollowBlock.KIND_SHIP) {
            return null;
        }
        for (int k = 0; k < wireIds.length && k < ships.length; k++) {
            if (wireIds[k] == wireId) {
                return ships[k];
            }
        }
        return null;
    }

    /**
     * The probe's OWN read of a vanilla autofire plugin's private state, bound on the plugin's class through the
     * engine-name table (never through the proxy's handles): an engine read independent of the code under test.
     * The default family's per-frame meter reads the same field in place of the plugin's fire decision, which
     * draws a random.
     */
    static final class StateRead {
        static final int OTHER = 0;
        static final int HAS_TARGET = 1;
        static final int FIRE = 2;
        private Class<?> owner;
        private Field state;
        private Object hasTarget;
        private Object fire;

        /** {@link #FIRE}, {@link #HAS_TARGET} or {@link #OTHER}; {@code plugin} = a vanilla plugin, never a wrapper. */
        int read(Object plugin) throws ReflectiveOperationException {
            Class<?> c = plugin.getClass();
            if (c != owner) {
                Field st = EngineSym.AF_STATE_FIELD.field(c);
                st.setAccessible(true);
                Field has = EngineSym.AF_STATE_HAS_TARGET.field(st.getType());
                has.setAccessible(true);
                Field fir = EngineSym.AF_STATE_FIRE.field(st.getType());
                fir.setAccessible(true);
                Object h = has.get(null);
                Object f = fir.get(null);
                if (h == null || h == f) {
                    throw new IllegalStateException("autofire state constants not distinct on " + c.getName());
                }
                hasTarget = h;
                fire = f;
                state = st;
                owner = c;
            }
            Object v = state.get(plugin);
            return v == fire ? FIRE : v == hasTarget ? HAS_TARGET : OTHER;
        }

        boolean isFire(Object plugin) throws ReflectiveOperationException {
            return read(plugin) == FIRE;
        }

        /** The raw state's ordinal ({@code -1} = null), after {@link #read} bound the field on the plugin's class. */
        int ordinal(Object plugin) throws ReflectiveOperationException {
            read(plugin);
            Object v = state.get(plugin);
            return v instanceof Enum ? ((Enum<?>) v).ordinal() : -1;
        }
    }

    // ---- the read-only witnesses: the serve's decision witness, the engine's default-AI test ----

    /**
     * The witness's poll after the step: the seat ships' position ids (the binding's map) to their wire ids (built here
     * off the flown-in hulls, seat order), with {@code System.out} swapped to the counting tee around the call only and
     * restored in a {@code finally}. The witness never throws (its own failures print, and the tee counts them).
     *
     */
    private void observeDecisions() {
        Map<Object, Long> byShip = binding.positionShipIdByEngineShip();
        Map<Long, Long> wireByPosition = new HashMap<>(8);
        for (int k = 0; k < ships.length; k++) {
            Long position = byShip == null || ships[k] == null ? null : byShip.get(ships[k]);
            if (position != null) {
                wireByPosition.put(position, wireIds[k]);
            }
        }
        entityMapSize = wireByPosition.size();
        PrintStream prior = System.out;
        if (decideOut == null) {
            decideTee = new DecideTee(prior);
            decideOut = new PrintStream(decideTee, true);
        }
        System.setOut(decideOut);
        try {
            witness.observe(simTick, 0, witnessSeats, byShip, wireByPosition, missileIds);
        } finally {
            System.setOut(prior);
        }
    }

    /**
     * The witness's grade over the whole run: at least one row for the seat, none unread while every slot held
     * vanilla's object under the wrapper ({@code not_vanilla == 0}; a foreign plugin reads {@code ?} by design), and at
     * least one row in the follow mode carrying a named state.
     */
    private void decideStateCheck() {
        long notVanilla = seat == null ? -1 : seat.count(AutofireFollowProxy.NOT_VANILLA);
        DecideTee t = decideTee;
        StringBuilder map = new StringBuilder();
        Map<Object, Long> byShip = binding.positionShipIdByEngineShip();
        for (int k = 0; k < ships.length; k++) {
            Long position = byShip == null || ships[k] == null ? null : byShip.get(ships[k]);
            map.append(k == 0 ? "" : ",").append(position == null ? "-" : String.valueOf(position)).append(':')
                    .append(wireIds[k]);
        }
        System.out.println(P + " follow decide rows=" + (t == null ? "-" : t.rows + " state_unread=" + t.stateUnread
                + " follow=" + t.follow + " follow_named=" + t.followNamed + " missile_rows=" + t.missileRows
                + " missile_unresolved=" + t.missileUnresolved + " ship_rows=" + t.shipRows
                + " ship_unresolved=" + t.shipUnresolved + " witness_failures=" + t.witnessFailures)
                + " entity_map_size=" + entityMapSize + " entity_map=" + map + " not_vanilla=" + notVanilla
                + " tick=" + tick);
        if (notVanilla != 0) {
            note("decide_state_unread_ungraded");
        }
        if (t != null && t.shipRows > 0 && t.shipUnresolved == t.shipRows) {
            note("decide_ship_ids_unresolved");
        }
        // Flips if the witness reads the wrapper instead of its vanilla delegate (state=? on a wrapped gun), or the
        // follow outcome never reaches the row (no mode=FOLLOW row carrying a named state).
        check(t != null && t.rows >= 1 && (notVanilla != 0 || t.stateUnread == 0) && t.followNamed >= 1,
                "decide_state");
    }

    /**
     * A tee for the witness's poll: every byte goes on to the stream it wraps (the run log keeps the witness's own
     * text, unchanged), and each finished line is classified: an {@code af_decide} row (its state, mode and kind
     * tokens) or a witness failure line.
     */
    private static final class DecideTee extends OutputStream {
        private static final String ROW = "npeer-serve af_decide ";
        private static final String WITNESS = "npeer-serve af_decide_witness ";
        private final PrintStream sink;
        private final StringBuilder line = new StringBuilder(256);
        long rows;
        long stateUnread;
        long follow;
        long followNamed;
        long missileRows;
        long missileUnresolved;
        long shipRows;
        long shipUnresolved;
        long witnessFailures;

        DecideTee(PrintStream sink) {
            this.sink = sink;
        }

        @Override
        public void write(int b) {
            sink.write(b);
            take(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            sink.write(b, off, len);
            for (int i = off; i < off + len; i++) {
                take(b[i]);
            }
        }

        @Override
        public void flush() {
            sink.flush();
        }

        private void take(int b) {
            int c = b & 0xff;
            if (c == '\n') {
                classify(line.toString());
                line.setLength(0);
            } else if (c != '\r') {
                line.append((char) c);
            }
        }

        private void classify(String s) {
            if (s.startsWith(WITNESS)) {
                if (s.startsWith(WITNESS + "fail") || s.startsWith(WITNESS + "disarmed")) {
                    witnessFailures++;
                }
                return;
            }
            if (!s.startsWith(ROW)) {
                return;
            }
            rows++;
            boolean unread = s.contains(" state=" + SeatAutofireDecisionWitness.STATE_UNREAD + " ");
            boolean named = !unread && !s.contains(" state=" + SeatAutofireDecisionWitness.STATE_NA + " ");
            if (unread) {
                stateUnread++;
            }
            if (s.endsWith(" mode=FOLLOW")) {
                follow++;
                if (named) {
                    followNamed++;
                }
            }
            boolean noId = s.contains(" id=-1 ");
            if (s.contains(" kind=missile ")) {
                if (!noId && s.contains(" mspec=")) {
                    missileRows++;
                } else {
                    missileUnresolved++;
                }
            } else if (s.contains(" kind=ship ")) {
                shipRows++;
                if (noId) {
                    shipUnresolved++;
                }
            }
        }
    }

    /**
     * The engine's own default-AI test ({@code WeaponGroupAPI.isUsingDefaultAI}: an instanceof on the slot's plugin),
     * read per weapon of every wrapped slot right after the wrap (the install or the home's take) and on the same
     * weapons right after the restore (the uninstall or the leave); no engine write. The second read grades
     * {@code default_ai_flag}.
     */
    private void defaultAiRead(boolean wrappedNow) throws Exception {
        List<?> live = groups();
        int yes = 0;
        int no = 0;
        if (wrappedNow) {
            for (int gi = 0; gi < live.size(); gi++) {
                Object grp = live.get(gi);
                for (Object slot : aisOf(grp)) {
                    if (AutofireFollowProxy.mountOf(slot) == -1) {
                        continue;
                    }
                    Object weapon = getWeapon.invoke(AutofireFollowProxy.delegateOf(slot));
                    defaultAiSlots.add(new Object[] {gi, weapon});
                    int flag = defaultAi(grp, weapon);
                    yes += flag == 1 ? 1 : 0;
                    no += flag == 0 ? 1 : 0;
                }
            }
            defaultAiWrappedTrue = yes;
            defaultAiWrappedFalse = no;
        } else {
            for (Object[] slot : defaultAiSlots) {
                int gi = (Integer) slot[0];
                int flag = gi < live.size() ? defaultAi(live.get(gi), slot[1]) : 0; // a group gone = not restored
                yes += flag == 1 ? 1 : 0;
                no += flag == 0 ? 1 : 0;
            }
            defaultAiRestoredTrue = yes;
            defaultAiRestoredFalse = no;
        }
        String at = wrappedNow ? (homeLive ? "take" : "install") : (homeLive ? "leave" : "uninstall");
        System.out.println(P + " follow default_ai at=" + at + " guns=" + defaultAiSlots.size() + " true=" + yes
                + " false=" + no + " failed=" + defaultAiFailed + " tick=" + tick);
        if (!wrappedNow) {
            int guns = defaultAiSlots.size();
            // Flips if the engine's test is not an instanceof on the slot's plugin (a wrapped gun reads true), or the
            // restore leaves a non-vanilla object in a slot (a restored gun reads false).
            check(guns >= 1 && defaultAiWrappedTrue == 0 && defaultAiWrappedFalse == guns
                    && defaultAiRestoredTrue == guns && defaultAiRestoredFalse == 0 && defaultAiFailed == 0,
                    "default_ai_flag");
        }
    }

    /** 1 = the group answers its default AI for this weapon, 0 = not, -1 = the read threw (counted, logged once). */
    private int defaultAi(Object group, Object weapon) {
        try {
            return (Boolean) isUsingDefaultAi.invoke(group, weapon) ? 1 : 0;
        } catch (ReflectiveOperationException | RuntimeException ex) {
            if (defaultAiFailed++ == 0) {
                System.out.println(P + " follow default_ai_read_failed "
                        + RealEngineAutofireFlyInProbeMain.unwrap(ex).getClass().getName());
            }
            return -1;
        }
    }

    private static String countText(int n) {
        return n < 0 ? "-" : String.valueOf(n);
    }

    // ---- the missile arm ----

    /** One wrapped gun as the missile arm reads it: its mount, vanilla's delegate, the weapon, vanilla's scan hints. */
    private static final class Gun {
        final int mount;
        final Object delegate;
        final Object weapon;
        final String id;
        /** (PD or PD_ONLY) and neither PD_ALSO nor STRIKE: vanilla scans missiles first. */
        final boolean missileFirst;
        /** Any of PD, PD_ONLY, PD_ALSO: false = vanilla never lets this gun scan missiles. */
        final boolean pdAny;

        Gun(int mount, Object delegate, Object weapon, String id, boolean missileFirst, boolean pdAny) {
            this.mount = mount;
            this.delegate = delegate;
            this.weapon = weapon;
            this.id = id;
            this.missileFirst = missileFirst;
            this.pdAny = pdAny;
        }
    }

    /**
     * The missile arm ({@code --follow-missiles 1}, live resolve): a foe's missiles (the vanilla weapon id, source =
     * seat 2, owner 1) spawned between the foes and the Onslaught and aimed at it, a few a phase; the binding's minting
     * missile read runs once a frame here, so each missile has the wire id a row names and the live resolver's missile
     * tier peeks. Three phases, each after a quiesce, each graded on an engine read: (m1) {@code missile_keep}: a ship
     * row on a missile-first point-defense gun whose delegate holds a missile leaves it on the missile; (m2)
     * {@code missile_not_pd}: a missile row on a gun vanilla never lets scan missiles is refused under the
     * missile-scan-gun clause and never re-asserted; (m3) {@code missile_row}: a missile row on a missile-first gun
     * naming a live missile it does not hold re-asserts it (the delegate's missile target = the body the live resolver
     * answers), or the fence refused it under a missile clause = INCONCLUSIVE. No gun holding a missile through m1's
     * wait = INCONCLUSIVE with a missile census; a spawn that answers null or throws stops the arm.
     *
     */
    private void missileArm(Candidate rowGun) throws Exception {
        stage = "missile_guns";
        List<Gun> guns = new ArrayList<>();
        for (Object grp : groups()) {
            for (Object slot : aisOf(grp)) {
                int mount = AutofireFollowProxy.mountOf(slot);
                if (mount < 0) {
                    continue;
                }
                Object delegate = AutofireFollowProxy.delegateOf(slot);
                Object weapon = getWeapon.invoke(delegate);
                boolean pd = hintOn(weapon, hintPd) || hintOn(weapon, hintPdOnly);
                boolean also = hintOn(weapon, hintPdAlso);
                guns.add(new Gun(mount, delegate, weapon, String.valueOf(weaponId.invoke(weapon)),
                        pd && !also && !hintOn(weapon, hintStrike), pd || also));
            }
        }
        Gun notPd = null;
        Gun firstMissileFirst = null;
        int missileFirstGuns = 0;
        for (Gun gun : guns) {
            if (gun.missileFirst) {
                missileFirstGuns++;
                if (firstMissileFirst == null) {
                    firstMissileFirst = gun;
                }
            }
            // The row gun when vanilla never lets it scan missiles, else the first such gun.
            if (!gun.pdAny && (notPd == null || (rowGun != null && gun.mount == rowGun.mount))) {
                notPd = gun;
            }
        }
        System.out.println(P + " follow missile_guns wrapped=" + guns.size() + " missile_first=" + missileFirstGuns
                + " not_pd_gun=" + gunText(notPd) + " weapon=" + missileWeapon + " tick=" + tick);
        mintMissiles = true;
        try {
            Gun keeper = missileKeep(guns);
            if (!missileStopped) {
                missileNotPd(notPd);
            }
            if (!missileStopped) {
                missileRowPhase(keeper != null ? keeper : firstMissileFirst);
            }
        } finally {
            mintMissiles = false;
            rows.block = null;
        }
    }

    /** (m1): spawn, wait FREE for a missile-first gun to hold a missile, then a ship row on that gun. */
    private Gun missileKeep(List<Gun> guns) throws Exception {
        Phase ph = missilePhase("missile_keep");
        List<Object> spawned = new ArrayList<>();
        if (!spawnMissiles(spawned)) {
            return null;
        }
        Gun keeper = null;
        int wait = 0;
        int heldGunFrames = 0;
        while (keeper == null && wait < FRAMES_MISSILE_WAIT) {
            frame();
            wait++;
            for (Gun gun : guns) {
                if (getTargetMissile.invoke(gun.delegate) != null) {
                    heldGunFrames++;
                    if (keeper == null && gun.missileFirst) {
                        keeper = gun;
                    }
                }
            }
        }
        String waited = " wait_frames=" + wait + " held_gun_frames=" + heldGunFrames;
        if (keeper == null) {
            missileEnd(ph, null, "none", waited, spawned);
            inconclusive("no_gun_held_a_missile");
            return null;
        }
        ph.m0 = meters();
        ph.c0 = clauses();
        ph.t0 = tick;
        rows.block = shipRow(keeper.mount, 1, false);
        int keepHeld = 0;
        try {
            for (int f = 0; f < FRAMES_MISSILE_ROW; f++) {
                frame();
                ph.stepped++;
                boolean kept = seat.count(AutofireFollowProxy.FREE_MISSILE_KEEP)
                        > ph.m0[AutofireFollowProxy.FREE_MISSILE_KEEP];
                if (kept && getTargetMissile.invoke(keeper.delegate) != null) {
                    keepHeld++;
                }
                if (alive(spawned) == 0) {
                    break;
                }
            }
        } finally {
            rows.block = null;
        }
        missileEnd(ph, keeper, "ship:w" + wireIds[1], waited + " keep_held_frames=" + keepHeld, spawned);
        // Flips if a ship row pulls a point-defense gun off an incoming missile: no keep counted, or the delegate
        // no longer holding a missile once kept.
        check(ph.d(AutofireFollowProxy.FREE_MISSILE_KEEP) >= 1 && keepHeld >= 1, "missile_keep");
        return keeper;
    }

    /** (m2): a missile row naming a live missile on a gun vanilla never lets scan missiles. */
    private void missileNotPd(Gun gun) throws Exception {
        Phase ph = missilePhase("missile_not_pd");
        List<Object> spawned = new ArrayList<>();
        if (gun == null) {
            missileEnd(ph, null, "none", "", spawned);
            inconclusive("missile_not_pd_no_gun");
            return;
        }
        if (!spawnMissiles(spawned)) {
            return;
        }
        frame(); // the mint frame: each spawned missile listed, so a row can name it
        Object named = nearestListed(spawned, gun.weapon, null);
        if (named == null) {
            missileEnd(ph, gun, "none", "", spawned);
            inconclusive("missile_not_pd_none_listed");
            return;
        }
        long id = missileIds.applyAsLong(named);
        ph.m0 = meters();
        ph.c0 = clauses();
        ph.t0 = tick;
        rows.block = missileRow(gun.mount, id);
        try {
            for (int f = 0; f < FRAMES_MISSILE_ROW; f++) {
                frame();
                ph.stepped++;
                if (!inPlay(named)) {
                    break;
                }
            }
        } finally {
            rows.block = null;
        }
        missileEnd(ph, gun, "missile:" + id, "", spawned);
        int refused = ph.dc(AutofireFollowFence.CLAUSE_NOT_A_MISSILE_SCAN_GUN);
        long reasserts = ph.d(AutofireFollowProxy.REASSERT);
        if (refused == 0 && reasserts == 0 && ph.d(AutofireFollowProxy.FREE_FENCE) == 0) {
            inconclusive("missile_not_pd_fence_unreached");
        } else {
            // Flips if a modified client could make any gun shoot missiles: the row re-asserted, or the fence let it
            // past the missile-scan-gun clause or refused it under another.
            check(refused >= 1 && reasserts == 0 && onlyClauses(ph, AutofireFollowFence.CLAUSE_NOT_A_MISSILE_SCAN_GUN,
                    AutofireFollowFence.CLAUSE_NOT_A_MISSILE_SCAN_GUN), "missile_not_pd");
        }
    }

    /** (m3): a missile row on a missile-first gun naming a live missile it does not hold. */
    private void missileRowPhase(Gun gun) throws Exception {
        Phase ph = missilePhase("missile_row");
        List<Object> spawned = new ArrayList<>();
        if (gun == null) {
            missileEnd(ph, null, "none", "", spawned);
            inconclusive("missile_row_no_pd_gun");
            return;
        }
        if (!spawnMissiles(spawned)) {
            return;
        }
        frame(); // the mint frame
        Object held = getTargetMissile.invoke(gun.delegate);
        Object named = nearestListed(spawned, gun.weapon, held);
        if (named == null) {
            missileEnd(ph, gun, "none", "", spawned);
            inconclusive("missile_row_none_listed");
            return;
        }
        long id = missileIds.applyAsLong(named);
        Object resolved = liveResolve == null ? null : liveResolve.bodyFor((int) id, AutofireFollowBlock.KIND_MISSILE);
        ph.m0 = meters();
        ph.c0 = clauses();
        ph.t0 = tick;
        rows.block = missileRow(gun.mount, id);
        long reassert0 = seat.count(AutofireFollowProxy.REASSERT);
        int firstReassert = -1;
        boolean heldAtFirst = false;
        int heldRowFrames = 0;
        try {
            for (int f = 0; f < FRAMES_MISSILE_ROW; f++) {
                frame();
                ph.stepped++;
                Object now = getTargetMissile.invoke(gun.delegate);
                if (now == named) {
                    heldRowFrames++;
                }
                if (firstReassert < 0 && seat.count(AutofireFollowProxy.REASSERT) > reassert0) {
                    firstReassert = f;
                    heldAtFirst = now == named;
                }
                if (!inPlay(named)) {
                    break;
                }
            }
        } finally {
            rows.block = null;
        }
        missileEnd(ph, gun, "missile:" + id, " held_before=" + (held == null ? "none" : "other")
                + " resolved=" + (resolved == null ? "none" : resolved == named ? "named" : "other")
                + " first_reassert_frame=" + firstReassert + " held_row_after_first_reassert=" + heldAtFirst
                + " held_row_frames=" + heldRowFrames, spawned);
        if (ph.d(AutofireFollowProxy.REASSERT) >= 1) {
            // Flips if the follow re-asserts a missile row onto anything but the body the live resolver answers for
            // the row's id, or the delegate does not hold it after the re-assert.
            check(heldAtFirst && resolved == named, "missile_row");
        } else if (missileClauseRefusals(ph) > 0) {
            inconclusive("missile_row_fence_refused");
        } else {
            inconclusive("missile_row_unreached");
        }
    }

    /** A missile phase's head: the quiesce, the foes parked, the snapshots (re-taken where the row starts). */
    private Phase missilePhase(String name) throws Exception {
        stage = name;
        Phase ph = new Phase(name, FRAMES_MISSILE_ROW);
        ph.quiesceFrames = quiesce();
        parkFoes();
        ph.m0 = meters();
        ph.c0 = clauses();
        ph.t0 = tick;
        return ph;
    }

    private void missileEnd(Phase ph, Gun gun, String row, String extra, List<Object> spawned) throws Exception {
        ph.t1 = tick;
        ph.m1 = meters();
        ph.c1 = clauses();
        System.out.println(P + " follow phase=" + ph.name + " frames=" + ph.stepped + "/" + ph.planned
                + " ticks=" + ph.t0 + "-" + ph.t1 + " quiesce_frames=" + ph.quiesceFrames + " gun=" + gunText(gun)
                + " row=" + row + extra + missileCensus(spawned)
                + " meters[" + meterDeltas(ph.m1, ph.m0) + "] clauses[" + clauseDeltas(ph) + "] flux=" + fluxText());
    }

    /**
     * Spawns the phase's missiles through the engine's own spawn (source = seat 2, so owner 1; no weapon, so the
     * engine reads the spec by id), side by side across the line from the Onslaught to the foes, at
     * {@link #missileSpawnFrac} of the way from its collision edge to them, each aimed at its center with no inherited
     * velocity. False = the spawn answered null or
     * threw: printed once, INCONCLUSIVE, the arm stops.
     */
    private boolean spawnMissiles(List<Object> into) throws Exception {
        Object loc = rig.shipGetLocation.invoke(ships[0]);
        float sx = rig.vecX.getFloat(loc);
        float sy = rig.vecY.getFloat(loc);
        float dx = parkX - sx;
        float dy = parkY - sy;
        float len = (float) Math.hypot(dx, dy);
        float ux = len < 1f ? -1f : dx / len;
        float uy = len < 1f ? 0f : dy / len;
        float radius = ((Number) rig.shipGetCollisionRadius.invoke(ships[0])).floatValue();
        float d = radius + missileSpawnFrac * (len - radius);
        float facing = (float) Math.toDegrees(Math.atan2(-uy, -ux));
        for (int j = 0; j < MISSILES_A_PHASE; j++) {
            float lateral = (j - (MISSILES_A_PHASE - 1) * 0.5f) * MISSILE_SPREAD;
            float px = sx + ux * d - uy * lateral;
            float py = sy + uy * d + ux * lateral;
            Object missile;
            try {
                missile = spawnProjectile.invoke(rig.engine, ships[1], null, missileWeapon,
                        rig.vec2Ctor.newInstance(px, py), facing, rig.vec2Ctor.newInstance(0f, 0f));
            } catch (ReflectiveOperationException | RuntimeException ex) {
                Throwable cause = RealEngineAutofireFlyInProbeMain.unwrap(ex);
                System.out.println(P + " follow missile_spawn_failed weapon=" + missileWeapon + " err="
                        + cause.getClass().getName() + " tick=" + tick);
                inconclusive("missile_spawn_failed");
                missileStopped = true;
                return false;
            }
            if (missile == null) {
                System.out.println(P + " follow missile_spawn_null weapon=" + missileWeapon + " tick=" + tick);
                inconclusive("missile_spawn_null");
                missileStopped = true;
                return false;
            }
            into.add(missile);
            missilesSpawned++;
        }
        System.out.println(P + " follow missile_spawn phase=" + stage + " n=" + MISSILES_A_PHASE + " at_dist="
                + RealEngineAutofireFlyInProbeMain.f1(d) + " srv_radius=" + RealEngineAutofireFlyInProbeMain.f1(radius)
                + " foe_dist=" + RealEngineAutofireFlyInProbeMain.f1(len) + " facing="
                + RealEngineAutofireFlyInProbeMain.f1(facing) + " tick=" + tick);
        return true;
    }

    /** The phase's missiles now: spawned, in play, listed (a wire id), owner, distance range from the Onslaught. */
    private String missileCensus(List<Object> spawned) throws Exception {
        int alive = 0;
        int listed = 0;
        String owner = "-";
        float near = Float.MAX_VALUE;
        float far = -1f;
        Object srvAt = rig.shipGetLocation.invoke(ships[0]);
        for (Object m : spawned) {
            owner = String.valueOf(entityOwner.invoke(m));
            if (missileIds.applyAsLong(m) != -1L) {
                listed++;
            }
            if (inPlay(m)) {
                alive++;
                float dist = distance(srvAt, entityLocation.invoke(m));
                near = Math.min(near, dist);
                far = Math.max(far, dist);
            }
        }
        return " missiles[spawned=" + spawned.size() + " alive=" + alive + " listed=" + listed + " owner=" + owner
                + " dist=" + (alive == 0 ? "-" : RealEngineAutofireFlyInProbeMain.f1(near) + "-"
                        + RealEngineAutofireFlyInProbeMain.f1(far)) + "]";
    }

    /** The listed live missile nearest the weapon, never {@code exclude}; null = none. */
    private Object nearestListed(List<Object> spawned, Object weapon, Object exclude) throws Exception {
        Object at = weaponLocation.invoke(weapon);
        Object found = null;
        float best = Float.MAX_VALUE;
        for (Object m : spawned) {
            if (m == exclude || missileIds.applyAsLong(m) == -1L || !inPlay(m)) {
                continue;
            }
            float dist = distance(at, entityLocation.invoke(m));
            if (dist < best) {
                best = dist;
                found = m;
            }
        }
        return found;
    }

    private boolean inPlay(Object entity) throws Exception {
        return (Boolean) entityInPlay.invoke(rig.engine, entity);
    }

    private int alive(List<Object> spawned) throws Exception {
        int n = 0;
        for (Object m : spawned) {
            n += inPlay(m) ? 1 : 0;
        }
        return n;
    }

    private boolean hintOn(Object weapon, Object hint) throws Exception {
        return (Boolean) hasAiHint.invoke(weapon, hint);
    }

    private float distance(Object a, Object b) throws Exception {
        return (float) Math.hypot(rig.vecX.getFloat(a) - rig.vecX.getFloat(b),
                rig.vecY.getFloat(a) - rig.vecY.getFloat(b));
    }

    private static String gunText(Gun gun) {
        return gun == null ? "none" : "mount:" + gun.mount + ":" + gun.id + (gun.missileFirst ? ":missile_first" : "")
                + (gun.pdAny ? "" : ":no_pd");
    }

    /** Refusals under the fence's missile clauses (19, 20, 21, 22, 24) over the phase. */
    private static int missileClauseRefusals(Phase ph) {
        return ph.dc(VanillaAutofireFence.CLAUSE_19_MISSILE_UNHITTABLE_OR_FRIENDLY)
                + ph.dc(VanillaAutofireFence.CLAUSE_20_FLARE_IGNORED)
                + ph.dc(VanillaAutofireFence.CLAUSE_21_MISSILE_OUT_OF_RANGE)
                + ph.dc(VanillaAutofireFence.CLAUSE_22_MISSILE_OUT_OF_ARC)
                + ph.dc(VanillaAutofireFence.CLAUSE_24_NOT_VALID);
    }

    // ---- rig ----

    private void bindApi() throws Exception {
        ClassLoader loader = ships[0].getClass().getClassLoader();
        Class<?> shipApi = Class.forName(SHIP_API, false, loader);
        Class<?> weaponApi = Class.forName(WEAPON_API, false, loader);
        Class<?> pluginApi = Class.forName(PLUGIN_API, false, loader);
        Class<?> statsApi = Class.forName(STATS_API, false, loader);
        Class<?> statClass = Class.forName(MUTABLE_STAT, false, loader);
        Class<?> fluxApi = Class.forName(FLUX_API, false, loader);
        getTargetShip = pluginApi.getMethod("getTargetShip");
        isFiring = weaponApi.getMethod("isFiring");
        usesAmmo = weaponApi.getMethod("usesAmmo");
        getAmmo = weaponApi.getMethod("getAmmo");
        weaponId = weaponApi.getMethod("getId");
        Method hint = null;
        for (Method m : weaponApi.getMethods()) {
            if (m.getName().equals("hasAIHint") && m.getParameterCount() == 1 && m.getParameterTypes()[0].isEnum()) {
                hint = m;
            }
        }
        if (hint == null) {
            throw new NoSuchMethodException("WeaponAPI.hasAIHint(enum)");
        }
        hasAiHint = hint;
        hintPd = enumConstant(hint.getParameterTypes()[0], "PD");
        isAlive = shipApi.getMethod("isAlive");
        getMutableStats = shipApi.getMethod("getMutableStats");
        hullTakenMult = statsApi.getMethod("getHullDamageTakenMult");
        armorTakenMult = statsApi.getMethod("getArmorDamageTakenMult");
        modifyMult = statClass.getMethod("modifyMult", String.class, float.class);
        getFluxTracker = shipApi.getMethod("getFluxTracker");
        fluxLevel = fluxApi.getMethod("getFluxLevel");
        fluxVenting = fluxApi.getMethod("isOverloadedOrVenting");
        fluxVent = fluxApi.getMethod("ventFlux");
        getWeapon = pluginApi.getMethod("getWeapon");
        weaponRange = weaponApi.getMethod("getRange");
        weaponLocation = weaponApi.getMethod("getLocation");
        weaponDisabled = weaponApi.getMethod("isDisabled");
        distanceFromArc = weaponApi.getMethod("distanceFromArc", weaponLocation.getReturnType());
        shipFacing = shipApi.getMethod("getFacing");
        engineFog = Class.forName(ENGINE_API, false, loader).getMethod("getFogOfWar", int.class);
        fogVisible = Class.forName(FOG_API, false, loader).getMethod("isVisible",
                Class.forName(ENTITY_API, false, loader));
        statValue = statClass.getMethod("getModifiedValue");
        isTargetable = shipApi.getMethod("isTargetable");
        // The engine's default-AI test, and the missile arm's handles (bound only when it flies).
        //
        isUsingDefaultAi = Class.forName(GROUP_API, false, loader).getMethod("isUsingDefaultAI", weaponApi);
        if (missileArm) {
            Class<?> entityApi = Class.forName(ENTITY_API, false, loader);
            Class<?> engineApi = Class.forName(ENGINE_API, false, loader);
            Class<?> vec2 = rig.vec2Ctor.getDeclaringClass();
            getTargetMissile = pluginApi.getMethod("getTargetMissile");
            spawnProjectile = engineApi.getMethod("spawnProjectile", shipApi, weaponApi, String.class, vec2,
                    float.class, vec2);
            entityInPlay = engineApi.getMethod("isEntityInPlay", entityApi);
            entityLocation = entityApi.getMethod("getLocation");
            entityOwner = entityApi.getMethod("getOwner");
            hintPdOnly = enumConstant(hint.getParameterTypes()[0], "PD_ONLY");
            hintPdAlso = enumConstant(hint.getParameterTypes()[0], "PD_ALSO");
            hintStrike = enumConstant(hint.getParameterTypes()[0], "STRIKE");
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumConstant(Class<?> enumType, String name) {
        return Enum.valueOf((Class) enumType, name);
    }

    /**
     * One frame: every seat's ship AI idled (the serve loop's own suppression), the clock set, one engine step (timed
     * by {@link System#nanoTime()} only while a cost window runs; the idle calls stay outside the timer), then, outside
     * the timer, the binding's minting missile read (missile phases only) and the decision witness's read-only poll.
     */
    private void frame() {
        for (long id : wireIds) {
            binding.idleOwnedShipAi(id);
        }
        simTick = tick;
        if (costNs != null && costN < costNs.length) {
            long t0 = System.nanoTime();
            step.step(fixedDt, tick);
            costNs[costN++] = System.nanoTime() - t0;
        } else {
            step.step(fixedDt, tick);
        }
        if (mintMissiles) {
            binding.missileEntitiesOrNull(); // the snapshot's own missile read: it mints each live missile's id
        }
        observeDecisions();
        tick++;
    }

    /**
     * The engine's own damage-taken stats: armor at zero, hull at {@link #HULL_TAKEN} (above zero, so the ship stays
     * targetable): the foes take every hit and never die inside the arm.
     */
    private void makeImmune(Object ship) throws Exception {
        Object stats = getMutableStats.invoke(ship);
        modifyMult.invoke(hullTakenMult.invoke(stats), IMMUNE_SOURCE, HULL_TAKEN);
        modifyMult.invoke(armorTakenMult.invoke(stats), IMMUNE_SOURCE, 0f);
    }

    private void place(Object ship, float x, float y) throws Exception {
        Object loc = rig.shipGetLocation.invoke(ship);
        rig.vecX.setFloat(loc, x);
        rig.vecY.setFloat(loc, y);
        Object vel = rig.shipGetVelocity.invoke(ship);
        rig.vecX.setFloat(vel, 0f);
        rig.vecY.setFloat(vel, 0f);
    }

    /** Seat 3 first, then seat 2 back onto its landing spot (seat 3 may have landed there). */
    private void parkFoes() throws Exception {
        place(ships[2], parkX, parkY + FOE_GAP);
        place(ships[1], parkX, parkY);
    }

    /** Vent the Onslaught between phases (never inside one), so no phase runs on a venting or overloaded hull. */
    private int quiesce() throws Exception {
        Object tracker = getFluxTracker.invoke(ships[0]);
        if (tracker == null) {
            return 0;
        }
        float level = ((Number) fluxLevel.invoke(tracker)).floatValue();
        if (level > QUIESCE_FLUX && !(Boolean) fluxVenting.invoke(tracker)) {
            fluxVent.invoke(tracker);
        }
        int n = 0;
        while (n < QUIESCE_CAP && (Boolean) fluxVenting.invoke(tracker)) {
            frame();
            n++;
        }
        return n;
    }

    private String fluxText() throws Exception {
        Object tracker = getFluxTracker.invoke(ships[0]);
        return tracker == null ? "none"
                : RealEngineAutofireFlyInProbeMain.f1(((Number) fluxLevel.invoke(tracker)).floatValue());
    }

    private boolean foeDown(Object ship) throws Exception {
        return (Boolean) rig.shipIsHulk.invoke(ship) || !(Boolean) isAlive.invoke(ship);
    }

    private int ammo() throws Exception {
        return rowWeapon != null && rowUsesAmmo ? ((Number) getAmmo.invoke(rowWeapon)).intValue() : -1;
    }

    private List<?> groups() throws Exception {
        return (List<?>) rig.shipGetWeaponGroupsCopy.invoke(ships[0]);
    }

    private List<?> aisOf(Object group) throws Exception {
        return (List<?>) rig.groupGetAiPlugins.invoke(group);
    }

    /** The live plugin classes the install met (a class name : its slot count), in first-met order. */
    private String pluginClasses() {
        java.util.Map<String, Integer> seen = new java.util.LinkedHashMap<>();
        for (List<Object> rec : recorded) {
            for (Object plugin : rec) {
                seen.merge(plugin == null ? "null" : plugin.getClass().getName(), 1, Integer::sum);
            }
        }
        StringBuilder sb = new StringBuilder();
        seen.forEach((k, v) -> sb.append(sb.length() == 0 ? "" : ",").append(k).append(':').append(v));
        return sb.toString();
    }

    private int seatOf(Object body) {
        for (int k = 0; k < ships.length; k++) {
            if (body != null && body == ships[k]) {
                return k;
            }
        }
        return -1;
    }

    private String bodyName(Object body) {
        int k = seatOf(body);
        return body == null ? "none" : k < 0 ? "else" : k == 0 ? "self" : "w" + wireIds[k];
    }

    private String owner(Object ship) throws Exception {
        return String.valueOf(rig.shipGetOwner.invoke(ship));
    }

    private String at(Object ship) throws Exception {
        Object loc = rig.shipGetLocation.invoke(ship);
        return "(" + RealEngineAutofireFlyInProbeMain.f1(rig.vecX.getFloat(loc)) + ","
                + RealEngineAutofireFlyInProbeMain.f1(rig.vecY.getFloat(loc)) + ")";
    }

    private AutofireFollowBlock shipRow(int mount, int seatIndex, boolean fireBit) {
        int kf = AutofireFollowBlock.KIND_SHIP | (fireBit ? AutofireFollowBlock.KF_FIRE : 0);
        return AutofireFollowBlock.of(new int[] {mount}, new int[] {kf}, new int[] {(int) wireIds[seatIndex]});
    }

    /** A missile row naming a missile's wire id (the binding's missile band fits an int). */
    private static AutofireFollowBlock missileRow(int mount, long missileWireId) {
        return AutofireFollowBlock.of(new int[] {mount}, new int[] {AutofireFollowBlock.KIND_MISSILE},
                new int[] {(int) missileWireId});
    }

    private static String rowToken(AutofireFollowBlock block, boolean throwRows) {
        if (throwRows) {
            return "rows_throw";
        }
        if (block == null) {
            return "none";
        }
        return block.mount(0) + ":" + block.kind(0) + ":" + block.id(0) + ":" + (block.fire(0) ? "fire" : "clear");
    }

    private static String stateName(int state) {
        return state == StateRead.FIRE ? "FIRE" : state == StateRead.HAS_TARGET ? "HAS_TARGET" : "OTHER";
    }

    // ---- meters ----

    private long[] meters() {
        long[] m = new long[AutofireFollowProxy.METERS];
        for (int i = 0; i < m.length; i++) {
            m[i] = seat.count(i);
        }
        return m;
    }

    private int[] clauses() {
        int[] c = new int[AutofireFollowFence.CLAUSE_CODES];
        for (int i = 0; i < c.length; i++) {
            c[i] = seat.fenceRefusals(i);
        }
        return c;
    }

    /** Gun passes: every pass ends in exactly one FREE reason or a follow. */
    private static long passes(long[] m1, long[] m0) {
        long n = 0;
        for (int i = AutofireFollowProxy.FREE_NO_BLOCK; i <= AutofireFollowProxy.FOLLOW; i++) {
            n += m1[i] - m0[i];
        }
        return n;
    }

    private static String meterDeltas(long[] m1, long[] m0) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < m1.length; i++) {
            long dlt = m1[i] - m0[i];
            if (dlt != 0) {
                sb.append(sb.length() == 0 ? "" : ",").append(AutofireFollowProxy.meterName(i)).append("=+").append(dlt);
            }
        }
        return sb.toString();
    }

    private static String clauseDeltas(Phase ph) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < AutofireFollowFence.CLAUSE_CODES; i++) {
            int dlt = ph.dc(i);
            if (dlt != 0) {
                sb.append(sb.length() == 0 ? "" : ",").append(i).append("=+").append(dlt);
            }
        }
        return sb.toString();
    }

    /** The one clause code (1..CLAUSE_CODES-1) the phase's refusals rose under; 0 = none, or more than one, or slot 0. */
    private static int soleClause(Phase ph) {
        int found = 0;
        for (int i = 0; i < AutofireFollowFence.CLAUSE_CODES; i++) {
            if (ph.dc(i) != 0) {
                if (i == 0 || found != 0) {
                    return 0;
                }
                found = i;
            }
        }
        return found;
    }

    /** True iff the phase's refusals rose ONLY under {@code a} and / or {@code b} (and under at least one). */
    private static boolean onlyClauses(Phase ph, int a, int b) {
        boolean any = false;
        for (int i = 0; i < AutofireFollowFence.CLAUSE_CODES; i++) {
            if (ph.dc(i) != 0) {
                if (i != a && i != b) {
                    return false;
                }
                any = true;
            }
        }
        return any;
    }

    // ---- verdict ----

    private void check(boolean ok, String name) {
        StringBuilder to = ok ? passed : fails;
        to.append(to.length() == 0 ? "" : ",").append(name);
    }

    private void inconclusive(String reason) {
        inconclusive.append(inconclusive.length() == 0 ? "" : ",").append(reason);
    }

    /** A fact the verdict does not grade (printed on the end line). */
    private void note(String fact) {
        notes.append(notes.length() == 0 ? "" : ",").append(fact);
    }

    private int end() {
        String verdict = fails.length() > 0 ? "AF_FOLLOW_FAILED"
                : inconclusive.length() > 0 ? "AF_FOLLOW_INCONCLUSIVE" : "AF_FOLLOW_PROVEN";
        long repeat = seat == null ? -1 : seat.count(AutofireFollowProxy.REPEAT_PASS);
        long notVanilla = seat == null ? -1 : seat.count(AutofireFollowProxy.NOT_VANILLA);
        long failed = seat == null ? -1 : seat.count(AutofireFollowProxy.INSTALL_FAILED);
        if (home != null) {
            System.out.println(roundLine.lineAndReset(0)); // the home's af_follow line, once, its meters the seat's
        }
        System.out.println(P + "-end verdict=" + verdict
                + " passed=" + (passed.length() == 0 ? "-" : passed)
                + (fails.length() == 0 ? "" : " checks=" + fails)
                + (inconclusive.length() == 0 ? "" : " inconclusive=" + inconclusive)
                + (notes.length() == 0 ? "" : " notes=" + notes)
                + " wrapped=" + wrapped + " install_failed=" + failed + " not_vanilla=" + notVanilla
                + " repeat_pass=" + repeat + " rows_calls=" + rows.calls + " rows_wrong_wire=" + rows.wrongWire
                + " resolve_calls=" + resolveCalls
                + " home=" + (homeLive ? "live" : "probe") + " resolve=" + (resolveLive ? "live" : "probe")
                + (!resolveLive ? "" : liveResolve == null ? " resolve_rebuilds=- resolve_walked=- resolve_failed=-"
                        : " resolve_rebuilds=" + liveResolve.rebuilds() + " resolve_walked=" + liveResolve.bodiesWalked()
                        + " resolve_failed=" + liveResolve.failedRebuilds())
                + (!homeLive ? "" : " home_failures=" + (home == null ? "-" : String.valueOf(home.failures())))
                + " default_ai_wrapped_true=" + countText(defaultAiWrappedTrue)
                + " default_ai_restored_false=" + countText(defaultAiRestoredFalse)
                + (decideTee == null ? " decide_rows=-" : " decide_rows=" + decideTee.rows
                        + " decide_state_unread=" + decideTee.stateUnread + " decide_follow=" + decideTee.follow
                        + " decide_missile_rows=" + decideTee.missileRows)
                + (!missileArm ? "" : " missiles_spawned=" + missilesSpawned)
                + " end_tick=" + tick);
        return fails.length() > 0 ? 1 : inconclusive.length() > 0 ? 3 : 0;
    }

    /** One row-gun candidate: a wrapped gun whose delegate holds a foe after the settle window. */
    private static final class Candidate {
        final int group;
        final int slot;
        final int mount;
        final Object delegate;
        final Object weapon;
        final int held;
        final int other;
        final int precheck;
        final boolean pd;
        final boolean ammo;
        final int score;

        Candidate(int group, int slot, int mount, Object delegate, Object weapon, int held, int other, int precheck,
                boolean pd, boolean ammo, int score) {
            this.group = group;
            this.slot = slot;
            this.mount = mount;
            this.delegate = delegate;
            this.weapon = weapon;
            this.held = held;
            this.other = other;
            this.precheck = precheck;
            this.pd = pd;
            this.ammo = ammo;
            this.score = score;
        }
    }
}
