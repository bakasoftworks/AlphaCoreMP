package cc.starsector.server.runtime;

import cc.starsector.server.bridge.EngineCombatBinding;
import cc.starsector.server.bridge.PilotApplyState;
import cc.starsector.server.bridge.RealEngineDemoRoster;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * The held-bit REAL-ENGINE measurement: two held-button laws of the pilot applier (the vent
 * re-press seen-latch, and "a readable IDLE outranks isActive()" on the ship-system bit) read on
 * the real engine, A/B against the applier before them. A MEASUREMENT, not a gate: per-tick rows
 * plus one {@code arm_done} line an arm, each carrying this build's side of the arm's expectation
 * ({@code hit=}); the wrapper runs this build and the same build with the two pre-remedy applier
 * classes first on the classpath, and joins both into a table.
 *
 *
 * <p><b>Build label:</b> the first line names the build the wrapper asked for and whether
 * {@link PilotApplyState} carries the seen-vent latch field: a base-shadow run that finds it, or a
 * head run that does not, stops before boot (the shadow did not take).
 *
 * <p><b>Drive:</b> {@link RealEngineFlyInVentProbeMain#boot} (the descriptor minted game-free, the
 * seat flown in mid-round), then one {@link PilotIntentFrame} a tick through the serve's own entry
 * {@code EngineCombatBinding.applyPilotIntent} and one engine step at the fixed dt. The vent family's
 * frames also hold the regroup (fighter-mode) bit, so a carrier's engaged-fighter flux floor stays off
 * and the settle can read zero flux ({@link #REGROUP}). Every arm (and
 * every settle before it) gets its own fresh {@link PilotApplyState}, held across the whole arm,
 * so its meters are the arm's own. Probe-side writes only stage a scene the engine reaches on its
 * own in play, and each one is printed ({@code staged=}): the hull's flux through the engine's own
 * flux-tracker setters, and in arm S2 the hull's velocity.
 *
 * <p><b>Vent witness:</b> with the minimum vent fraction at zero, a vent pressed at a flux within
 * one advance's vent amount starts AND ends inside that advance, so no {@code isVenting()} read
 * between advances can see it. The tracker's own time-spent-venting counter is zeroed by every
 * advance outside the vent and overload branches and grows inside the vent branch,
 *
 * so a non-zero read after an advance (no overload)
 * means that advance ran a vent, and one with no venting read before it is a vent START.
 *
 * <p><b>Families</b> (one descriptor shape and one JVM each): {@code vent} = V1..V5 on a hull with
 * a shield and flux; {@code system} = S1, S2 on a Burn Drive hull; {@code sysvent} = V6 (the held
 * system bit beside a held vent bit) on a hull whose system the vent forces OUT and whose OUT plus
 * COOLDOWN fit inside the staged vent ({@link #armSysVent}); {@code cloakvent} = V7 (the held cloak bit
 * beside a held vent bit) on a phase hull whose cloak the vent forces OUT ({@link #armCloakVent}). Exit:
 * 0 = every arm read;
 * 3 = a scene never staged ({@code staging_failed} line; the other arms still run); 2 = boot or
 * step threw (stack printed). Never calls {@code getPlayerShip()}. No product code touched.
 *
 */
public final class RealEngineHeldBitProbeMain {

    private static final String P = "heldbit-probe";
    private static final String SHIELD_API = "com.fs.starfarer.api.combat.ShieldAPI";
    private static final String SYSTEM_API = "com.fs.starfarer.api.combat.ShipSystemAPI";
    private static final String WEAPON_API = "com.fs.starfarer.api.combat.WeaponAPI";
    private static final String HULL_SPEC_API = "com.fs.starfarer.api.combat.ShipHullSpecAPI";
    private static final String VARIANT_API = "com.fs.starfarer.api.combat.ShipVariantAPI";
    private static final String APPLIER_CLASS = "cc.starsector.server.bridge.PilotCommandApplier";
    /** The seen-vent latch: present on the remedied applier's state only. */
    private static final String LATCH_FIELD = "ventSeenThisHold";
    /** The concrete flux tracker's vent-branch counter; not on the API (fail loud if it moves). */
    private static final String TIME_SPENT_VENTING = "getTimeSpentVentingOrOverloaded";
    /** The concrete tracker's last dissipation amount (one advance's reduction); not on the API. */
    private static final String PREVIOUS_REDUCTION = "getPreviousReduction";
    private static final String BURN_DRIVE_ID = "burndrive";

    private static final int VENT = PilotIntentFrame.VENT_FLUX;
    private static final int SHIELD = PilotIntentFrame.SHIELD_ON;
    private static final int SYSTEM = PilotIntentFrame.USE_SHIP_SYSTEM;
    private static final int CLOAK = PilotIntentFrame.PHASE_CLOAK;
    private static final int ACCEL = PilotIntentFrame.MOVE_ACCELERATE;
    private static final int DECEL = PilotIntentFrame.MOVE_DECELERATE;
    /**
     * The wire's carrier fighter-mode level (regroup), held in every vent-family frame: a carrier whose
     * fighters are engaged has its flux held at about the zero-flux level each frame, so its flux never
     * reads zero and a vent arm's staged flux would race that writer; regrouped, the engine skips it.
     *
     *
     */
    private static final int REGROUP = PilotIntentFrame.PULL_BACK_FIGHTERS;

    private static final float VENT_STAGE_LEVEL = 0.4f;
    private static final float FLUX_ADD_LEVEL = 0.1f;
    private static final float RESIDUAL_FLUX = 1f;
    private static final int LOW_TAIL_TICKS = 60;
    private static final int ADD_AFTER_END_TICKS = 10;
    private static final int[] V1_D = {1, 6, 30};
    private static final int V2_D = 30;
    private static final int V3_HOLD_TICKS = 40;
    private static final int V3_ADD_K = 10;
    private static final int[] V4_D = {6, 21, 60};
    /**
     * V6's staged flux level: the vent must outlast the system's forced OUT plus its COOLDOWN, so the
     * system is back at IDLE (its press refused only by the vent) before the vent ends. The seat's
     * Mudskipper Mk.II needs 1 s OUT + 5 s COOLDOWN (Maneuvering Jets); its whole-flux vent is about
     * 12 s (max flux over twice its dissipation), so V4's 0.4 would end the vent first.
     *
     */
    private static final float V6_STAGE_LEVEL = 0.8f;
    private static final int V6_LEAD_CAP = 120;
    /**
     * V7's staged flux level: the vent must outlast the cloak's forced OUT plus its COOLDOWN (0.5 s + 3 s =
     * 210 ticks), so the cloak is back at a pressable IDLE (refused only by the vent) well before the vent
     * ends. The seat's Grendel (HVD) carries 6000 base flux plus the flux coil (1800 + 600 built in) = 8400,
     * and 600 base dissipation plus 8 vents = 680, so a vent runs at 1360/s: 0.9 is about 333 ticks of vent
     * (about 120 at IDLE before the end), and leaves 840 flux of headroom, so the cloak's own upkeep raise
     * on the press advance can only fail on the vent, never on the cap (a failed cloak raise past the cap
     * overloads the hull).
     *
     *
     */
    private static final float V7_STAGE_LEVEL = 0.9f;
    private static final int V7_LEAD_CAP = 120;
    private static final int COMPANION_LEAD_TICKS = 30;
    private static final int SYSTEM_HOLD_TICKS = 2400;
    private static final int SYSTEM_STAGED_CAP = 3600;
    private static final int CLAMP_STAGE_AFTER_IDLE_TICKS = 180;
    private static final float CLAMP_STAGE_SPEED_MULT = 1.3f;
    private static final int VENT_ARM_CAP = 3600;
    private static final int FLYIN_CAP = 1800;
    private static final int DRIVE_OFF_TICKS = 30;
    private static final int SETTLE_CAP = 6000;
    private static final int SETTLE_HOLD_TICKS = 10;
    private static final float REST_SPEED = 1f;
    private static final int LIST_CAP = 16;

    private RealEngineHeldBitProbeMain() {
    }

    /** Engine reads the fly-in rig lacks, plus the run's own tallies. */
    private static final class H {
        Method shipGetShield;
        Method shieldIsOn;
        Method shieldGetActiveArc;
        Method shipGetSystem;
        Method sysGetState;
        Method sysIsActive;
        Method sysIsOn;
        Method sysCanBeActivated;
        Method sysGetCooldownRemaining;
        Method sysGetId;
        Method shipGetMaxSpeed;
        Method shipGetAllWeapons;
        Method weaponIsFiring;
        Method shipGetHullSpec;
        Method hullSpecGetHullId;
        Method shipGetVariant;
        Method variantGetId;
        Method fluxGetMaxFlux;
        Method fluxSetCurrFlux;
        Method fluxIncreaseFlux;
        Method fluxIsOverloaded;
        Method fluxGetHardFlux;
        Method trackerTimeSpentVenting;
        Method trackerPrevReduction;
        Method weaponGetId;
        Method weaponGetAmmo;
        Method shipIsPullBackFighters;
        Method shipGetPhaseCloak;
        Method shipIsPhased;
        Field stateLatch;
        String build = "head";
        String only = "";
        int fighterMode;
        int stagingFailed;
        int armsRead;
    }

    /** One read of the seat hull after an engine step (what the next apply sees). */
    private static final class S {
        boolean venting;
        boolean overloaded;
        float ventTime;
        float flux;
        float hard;
        float diss;
        float maxFlux;
        boolean shieldOn;
        float arc;
        String sys = "-";
        boolean active;
        boolean on;
        boolean canAct;
        float cd;
        float speed;
        float top;
        boolean regroup;
        int firing;
        String latch = "-";
        String cloak = "-";
        boolean cloakOn;
        boolean cloakCanAct;
        float cloakCd;
        boolean phased;
    }

    /** One arm (or settle) in flight: its own apply state and its last read. */
    private static final class Arm {
        final String id;
        final int d;
        final boolean vent;
        final boolean quiet;
        final PilotApplyState state = new PilotApplyState(0);
        S last;
        int k;
        int rejected;
        boolean countFiring;
        boolean sysCols;
        boolean cloakCols;

        Arm(String id, int d, boolean vent, boolean quiet) {
            this.id = id;
            this.d = d;
            this.vent = vent;
            this.quiet = quiet;
        }
    }

    /** One driven tick: the read before the apply, the read after the step, the derived edges. */
    private static final class T {
        int k;
        S pre;
        S post;
        float fluxBefore;
        float fluxApplied;
        boolean branch;
        boolean start;
        boolean visibleStart;
        boolean sysPress;
        boolean cloakIssued;
    }

    public static void main(String[] args) throws Exception {
        RealEngineFlyInVentProbeMain.Ctx c = new RealEngineFlyInVentProbeMain.Ctx();
        c.fixedDt = 1f / 60f;
        H h = new H();
        String family = "vent";
        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "--build": h.build = args[++i]; break;
                case "--family": family = args[++i]; break;
                case "--fixed-dt": c.fixedDt = Float.parseFloat(args[++i]); break;
                case "--only": h.only = args[++i]; break;
                default: break;
            }
        }
        h.fighterMode = "vent".equals(family) ? REGROUP : 0;
        h.stateLatch = latchField();
        boolean hasLatch = h.stateLatch != null;
        System.out.println(P + " build=" + h.build + " pca_has_latch=" + hasLatch + " family=" + family
                + " fixed_dt=" + c.fixedDt + " pca_src=" + codeSource(APPLIER_CLASS)
                + " state_src=" + codeSource(PilotApplyState.class.getName())
                + " descriptor=" + System.getProperty("cc.match.descriptor", "(unset)"));
        boolean knownBuild = "head".equals(h.build) || "base-shadow".equals(h.build);
        if (!knownBuild || hasLatch != "head".equals(h.build)) {
            stagingFailed(h, "ALL", 0, "build " + h.build + " loaded an applier with pca_has_latch=" + hasLatch);
            System.out.println(P + "-end build=" + h.build + " family=" + family + " arms_read=0 staging_failed=1");
            System.exit(3);
            return;
        }
        try {
            RealEngineFlyInVentProbeMain.boot(c);
            if (flyIn(c, h)) {
                if ("system".equals(family)) {
                    if (want(h, "S1")) {
                        armSystem(c, h, false);
                    }
                    if (want(h, "S2")) {
                        armSystem(c, h, true);
                    }
                } else if ("sysvent".equals(family)) {
                    for (int d : V4_D) {
                        if (want(h, "V6", d)) {
                            armSysVent(c, h, d);
                        }
                    }
                } else if ("cloakvent".equals(family)) {
                    for (int d : V4_D) {
                        if (want(h, "V7", d)) {
                            armCloakVent(c, h, d);
                        }
                    }
                } else {
                    for (int d : V1_D) {
                        if (want(h, "V1")) {
                            armVentHold(c, h, d, false);
                        }
                    }
                    if (want(h, "V2")) {
                        armVentHold(c, h, V2_D, true);
                    }
                    if (want(h, "V3")) {
                        armResidual(c, h);
                    }
                    for (int d : V4_D) {
                        if (want(h, "V4")) {
                            armCompanion(c, h, d, false);
                        }
                    }
                    for (int d : V4_D) {
                        if (want(h, "V5")) {
                            armCompanion(c, h, d, true);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Throwable cause = RealEngineFlyInVentProbeMain.unwrap(t);
            System.out.println(P + "-end verdict=BOOT_OR_STEP_THREW build=" + h.build + " tick=" + c.tick
                    + " boundary=" + cause.getClass().getName() + ": " + cause.getMessage());
            cause.printStackTrace(System.out);
            System.exit(2);
            return;
        }
        System.out.println(P + "-end build=" + h.build + " family=" + family + " arms_read=" + h.armsRead
                + " staging_failed=" + h.stagingFailed + " end_tick=" + c.tick);
        System.exit(h.stagingFailed > 0 ? 3 : 0);
    }

    // ---------------------------------------------------------------- fly-in + reads

    private static boolean flyIn(RealEngineFlyInVentProbeMain.Ctx c, H h) throws Exception {
        long flyInTick = c.tick;
        c.ship = RealEngineDemoRoster.midDeploySeat(RealEngineFlyInVentProbeMain.SEAT_ID);
        if (c.ship == null) {
            stagingFailed(h, "ALL", 0, "the seat never flew in");
            return false;
        }
        RealEngineFlyInVentProbeMain.quietOthers(c);
        c.step.step(c.fixedDt, c.tick++); // the fly-in step itself, no apply (the serve's order)
        c.binding.installFastTimeReinjectShim(c.ship);
        resolve(c, h);
        Arm a = new Arm("flyin", 0, true, true);
        c.state = a.state;
        a.last = sample(c, h, a);
        int off = 0;
        while (a.k < FLYIN_CAP && off < DRIVE_OFF_TICKS) {
            drive(c, h, a, 0, false, "-");
            off = (Boolean) c.rig.shipIsTravelDriveOn.invoke(c.ship) ? 0 : off + 1;
        }
        Object sys = h.shipGetSystem.invoke(c.ship);
        System.out.println(P + " flown_in build=" + h.build + " fly_in_tick=" + flyInTick
                + " id=" + c.rig.shipGetId.invoke(c.ship)
                + " hull=" + h.hullSpecGetHullId.invoke(h.shipGetHullSpec.invoke(c.ship))
                + " variant=" + h.variantGetId.invoke(h.shipGetVariant.invoke(c.ship))
                + " system=" + (sys == null ? "none" : h.sysGetId.invoke(sys))
                + " shield=" + (h.shipGetShield.invoke(c.ship) != null)
                + " max_flux=" + f1(a.last.maxFlux) + " flux=" + f1(a.last.flux) + " firing=" + a.last.firing
                + " top=" + f1(a.last.top) + " drive_off_after=" + a.k + " tick=" + c.tick
                + " hard=" + f1(a.last.hard) + " regroup=" + b(a.last.regroup) + " weapons=" + weapons(c, h));
        if (off < DRIVE_OFF_TICKS) {
            stagingFailed(h, "ALL", 0, "the fly-in drive never ended in " + FLYIN_CAP + " ticks");
            return false;
        }
        return true;
    }

    private static void resolve(RealEngineFlyInVentProbeMain.Ctx c, H h) throws Exception {
        ClassLoader loader = RealEngineHeldBitProbeMain.class.getClassLoader();
        Class<?> shipApi = Class.forName(RealEngineFlyInVentProbeMain.SHIP_API, false, loader);
        Class<?> fluxApi = Class.forName(RealEngineFlyInVentProbeMain.FLUX_TRACKER_API, false, loader);
        Class<?> shieldApi = Class.forName(SHIELD_API, false, loader);
        Class<?> sysApi = Class.forName(SYSTEM_API, false, loader);
        Class<?> weaponApi = Class.forName(WEAPON_API, false, loader);
        h.shipGetShield = shipApi.getMethod("getShield");
        h.shieldIsOn = shieldApi.getMethod("isOn");
        h.shieldGetActiveArc = shieldApi.getMethod("getActiveArc");
        h.shipGetSystem = shipApi.getMethod("getSystem");
        h.sysGetState = sysApi.getMethod("getState");
        h.sysIsActive = sysApi.getMethod("isActive");
        h.sysIsOn = sysApi.getMethod("isOn");
        h.sysCanBeActivated = sysApi.getMethod("canBeActivated");
        h.sysGetCooldownRemaining = sysApi.getMethod("getCooldownRemaining");
        h.sysGetId = sysApi.getMethod("getId");
        h.shipGetMaxSpeed = shipApi.getMethod("getMaxSpeed");
        h.shipGetAllWeapons = shipApi.getMethod("getAllWeapons");
        h.weaponIsFiring = weaponApi.getMethod("isFiring");
        h.shipGetHullSpec = shipApi.getMethod("getHullSpec");
        h.hullSpecGetHullId = Class.forName(HULL_SPEC_API, false, loader).getMethod("getHullId");
        h.shipGetVariant = shipApi.getMethod("getVariant");
        h.variantGetId = Class.forName(VARIANT_API, false, loader).getMethod("getHullVariantId");
        h.fluxGetMaxFlux = fluxApi.getMethod("getMaxFlux");
        h.fluxSetCurrFlux = fluxApi.getMethod("setCurrFlux", float.class);
        h.fluxIncreaseFlux = fluxApi.getMethod("increaseFlux", float.class, boolean.class);
        h.fluxIsOverloaded = fluxApi.getMethod("isOverloaded");
        h.fluxGetHardFlux = fluxApi.getMethod("getHardFlux");
        h.weaponGetId = weaponApi.getMethod("getId");
        h.weaponGetAmmo = weaponApi.getMethod("getAmmo");
        h.shipIsPullBackFighters = shipApi.getMethod("isPullBackFighters");
        h.shipGetPhaseCloak = shipApi.getMethod("getPhaseCloak");
        h.shipIsPhased = shipApi.getMethod("isPhased");
        Object tracker = c.rig.shipGetFluxTracker.invoke(c.ship);
        h.trackerTimeSpentVenting = tracker.getClass().getMethod(TIME_SPENT_VENTING);
        h.trackerTimeSpentVenting.setAccessible(true);
        h.trackerPrevReduction = tracker.getClass().getMethod(PREVIOUS_REDUCTION);
        h.trackerPrevReduction.setAccessible(true);
    }

    private static S sample(RealEngineFlyInVentProbeMain.Ctx c, H h, Arm a) throws Exception {
        RealEngineFlyInVentProbeMain.Rig r = c.rig;
        S s = new S();
        Object tracker = r.shipGetFluxTracker.invoke(c.ship);
        s.venting = (Boolean) r.fluxIsVenting.invoke(tracker);
        s.overloaded = (Boolean) h.fluxIsOverloaded.invoke(tracker);
        s.ventTime = ((Number) h.trackerTimeSpentVenting.invoke(tracker)).floatValue();
        s.flux = ((Number) r.fluxGetCurr.invoke(tracker)).floatValue();
        s.hard = ((Number) h.fluxGetHardFlux.invoke(tracker)).floatValue();
        s.diss = ((Number) h.trackerPrevReduction.invoke(tracker)).floatValue();
        s.maxFlux = ((Number) h.fluxGetMaxFlux.invoke(tracker)).floatValue();
        Object shield = h.shipGetShield.invoke(c.ship);
        s.shieldOn = shield != null && Boolean.TRUE.equals(h.shieldIsOn.invoke(shield));
        s.arc = shield == null ? 0f : ((Number) h.shieldGetActiveArc.invoke(shield)).floatValue();
        Object sys = h.shipGetSystem.invoke(c.ship);
        if (sys != null) {
            Object st = h.sysGetState.invoke(sys);
            s.sys = st instanceof Enum ? ((Enum<?>) st).name() : String.valueOf(st);
            s.active = Boolean.TRUE.equals(h.sysIsActive.invoke(sys));
            s.on = Boolean.TRUE.equals(h.sysIsOn.invoke(sys));
            s.canAct = Boolean.TRUE.equals(h.sysCanBeActivated.invoke(sys));
            s.cd = ((Number) h.sysGetCooldownRemaining.invoke(sys)).floatValue();
        }
        // The phase cloak (a ship system on its own tracker) and the hull's phased read.
        //
        Object cloak = h.shipGetPhaseCloak.invoke(c.ship);
        if (cloak != null) {
            Object st = h.sysGetState.invoke(cloak);
            s.cloak = st instanceof Enum ? ((Enum<?>) st).name() : String.valueOf(st);
            s.cloakOn = Boolean.TRUE.equals(h.sysIsOn.invoke(cloak));
            s.cloakCanAct = Boolean.TRUE.equals(h.sysCanBeActivated.invoke(cloak));
            s.cloakCd = ((Number) h.sysGetCooldownRemaining.invoke(cloak)).floatValue();
        }
        s.phased = Boolean.TRUE.equals(h.shipIsPhased.invoke(c.ship));
        Object vel = r.shipGetVelocity.invoke(c.ship);
        s.speed = (float) Math.hypot(r.vecX.getFloat(vel), r.vecY.getFloat(vel));
        s.top = ((Number) h.shipGetMaxSpeed.invoke(c.ship)).floatValue();
        s.regroup = Boolean.TRUE.equals(h.shipIsPullBackFighters.invoke(c.ship));
        if (a.countFiring || a.vent) {
            for (Object w : (List<?>) h.shipGetAllWeapons.invoke(c.ship)) {
                if (Boolean.TRUE.equals(h.weaponIsFiring.invoke(w))) {
                    s.firing++;
                }
            }
        }
        s.latch = h.stateLatch == null ? "-" : (h.stateLatch.getBoolean(a.state) ? "1" : "0");
        return s;
    }

    /** One tick: apply the frame through the serve's entry, step the engine once, read the hull. */
    private static T drive(RealEngineFlyInVentProbeMain.Ctx c, H h, Arm a, int armHeld, boolean fire,
            String staged) throws Exception {
        int held = armHeld | h.fighterMode;
        T t = new T();
        t.k = a.k++;
        t.pre = a.last;
        t.fluxBefore = ((Number) c.rig.fluxGetCurr.invoke(c.rig.shipGetFluxTracker.invoke(c.ship))).floatValue();
        long simTick = c.tick;
        long toggles0 = a.state.cloakToggleTicks();
        c.binding.beginReinjectTick();
        EngineCombatBinding.PilotApplyResult res = c.binding.applyPilotIntent(
                RealEngineFlyInVentProbeMain.frame(c, (int) simTick, held, fire), simTick, c.state);
        t.sysPress = res.systemActivated();
        t.cloakIssued = a.state.cloakToggleTicks() > toggles0;
        t.fluxApplied = ((Number) c.rig.fluxGetCurr.invoke(c.rig.shipGetFluxTracker.invoke(c.ship))).floatValue();
        if (!res.accepted()) {
            a.rejected++;
        }
        c.step.step(c.fixedDt, c.tick++);
        t.post = sample(c, h, a);
        t.branch = t.post.ventTime > 0f && !t.post.overloaded;
        t.start = t.branch && !t.pre.venting;
        t.visibleStart = t.post.venting && !t.pre.venting;
        a.last = t.post;
        if (!a.quiet || t.k % 60 == 0) {
            StringBuilder sb = new StringBuilder(260);
            sb.append(P).append(" row arm=").append(a.id).append(" d=").append(a.d)
                    .append(" build=").append(h.build).append(" k=").append(t.k).append(" tick=").append(simTick)
                    .append(" held=0x").append(Integer.toHexString(held)).append(" fire=").append(b(fire))
                    .append(" staged=").append(staged).append(" acc=").append(b(res.accepted()));
            if (a.vent) {
                sb.append(" flux_before=").append(f1(t.fluxBefore)).append(" flux_applied=").append(f1(t.fluxApplied))
                        .append(" hard=").append(f1(t.post.hard)).append(" diss=").append(f2(t.post.diss))
                        .append(" venting=").append(b(t.post.venting))
                        .append(" vent_adv=").append(b(t.branch)).append(" start=").append(b(t.start))
                        .append(" flux=").append(f1(t.post.flux)).append(" shield=").append(b(t.post.shieldOn))
                        .append(" arc=").append(f1(t.post.arc)).append(" sh_presses=").append(a.state.shieldHoldTicks())
                        .append(" firing=").append(t.post.firing).append(" latch=").append(t.post.latch)
                        .append(" vents=").append(a.state.ventsIssued())
                        .append(" represses=").append(a.state.ventRePresses())
                        .append(" overloaded=").append(b(t.post.overloaded));
                if (a.sysCols) {
                    sb.append(" pre_sys=").append(t.pre.sys).append(" sys_press=").append(b(t.sysPress))
                            .append(" sys=").append(t.post.sys).append(" on=").append(b(t.post.on))
                            .append(" can_act=").append(b(t.post.canAct)).append(" cd=").append(f1(t.post.cd))
                            .append(" speed=").append(f1(t.post.speed)).append(" top=").append(f1(t.post.top));
                }
                // The V7 cloak columns.
                if (a.cloakCols) {
                    sb.append(" pre_cloak=").append(t.pre.cloak).append(" toggle=").append(b(t.cloakIssued))
                            .append(" cloak=").append(t.post.cloak).append(" cloak_on=").append(b(t.post.cloakOn))
                            .append(" phased=").append(b(t.post.phased)).append(" cloak_can_act=")
                            .append(b(t.post.cloakCanAct)).append(" cloak_cd=").append(f1(t.post.cloakCd))
                            .append(" toggles=").append(a.state.cloakToggleTicks());
                }
            } else {
                sb.append(" pre_sys=").append(t.pre.sys).append(" pre_active=").append(b(t.pre.active))
                        .append(" sys_press=").append(b(t.sysPress)).append(" sys=").append(t.post.sys)
                        .append(" active=").append(b(t.post.active)).append(" on=").append(b(t.post.on))
                        .append(" can_act=").append(b(t.post.canAct)).append(" cd=").append(f1(t.post.cd))
                        .append(" speed=").append(f1(t.post.speed)).append(" top=").append(f1(t.post.top));
            }
            System.out.println(sb);
        }
        return t;
    }

    // ---------------------------------------------------------------- arms: vent family

    /** V1 (and V2 with the flux add): bit 8 held from tick 0 until D ticks past the vent's end. */
    private static void armVentHold(RealEngineFlyInVentProbeMain.Ctx c, H h, int d, boolean addAfterEnd)
            throws Exception {
        String id = addAfterEnd ? "V2" : "V1";
        Arm a = begin(c, h, id, d, true);
        if (a == null) {
            return;
        }
        float target = VENT_STAGE_LEVEL * a.last.maxFlux;
        if (!stageFlux(c, h, a, target)) {
            return;
        }
        String staged = "flux_set:" + f1(target);
        int r0 = a.state.ventRePresses();
        int end = -1;
        int low = 0;
        int addK = -1;
        boolean seen = false;
        int starts = 0;
        int startsAfter = 0;
        int ventingAfter = 0;
        int visibleAfterAdd = 0;
        int ventingAfterAdd = 0;
        StringBuilder at = new StringBuilder();
        while (a.k < VENT_ARM_CAP) {
            boolean hold = end < 0 || a.k <= end + d;
            if (!hold && low++ >= LOW_TAIL_TICKS) {
                break;
            }
            if (addAfterEnd && end >= 0 && a.k == end + ADD_AFTER_END_TICKS) {
                float amount = FLUX_ADD_LEVEL * a.last.maxFlux;
                if (!addFlux(c, h, a, amount)) {
                    return;
                }
                staged = "flux_add:" + f1(amount);
                addK = a.k;
            }
            T t = drive(c, h, a, hold ? VENT : 0, false, staged);
            staged = "-";
            if (t.start) {
                starts++;
                note(at, starts, t);
                if (end >= 0) {
                    startsAfter++;
                }
            }
            if (end >= 0 && t.post.venting) {
                ventingAfter++;
            }
            if (addK >= 0) {
                visibleAfterAdd += t.visibleStart ? 1 : 0;
                ventingAfterAdd += t.post.venting ? 1 : 0;
            }
            if (t.post.venting) {
                seen = true;
            } else if (seen && end < 0) {
                end = t.k;
            }
            if (!seen && t.k >= 5) {
                stagingFailed(h, id, d, "no venting read in the first 6 held ticks");
                return;
            }
        }
        if (end < 0) {
            stagingFailed(h, id, d, "the staged vent never ended in " + VENT_ARM_CAP + " ticks");
            return;
        }
        int represses = a.state.ventRePresses() - r0;
        boolean head = "head".equals(h.build);
        String cell = "starts=" + starts + " after_end=" + startsAfter + " end_k=" + end
                + " venting_ticks_after_end=" + ventingAfter + " represses=" + represses;
        boolean hit;
        String expect;
        if (addAfterEnd) {
            cell += " add_k=" + addK + " visible_starts_after_add=" + visibleAfterAdd
                    + " venting_ticks_after_add=" + ventingAfterAdd;
            hit = head ? starts == 1 && ventingAfter == 0 : visibleAfterAdd >= 1 && ventingAfterAdd >= 5;
            expect = "base a second full vent after the add; HEAD none";
        } else {
            hit = head ? starts == 1 && startsAfter == 0 : Math.abs(startsAfter - d) <= 1;
            expect = "base about D starts after the vent end; HEAD 1 start and 0 after";
        }
        done(c, h, a, expect, hit, cell + " at=" + at);
    }

    /** V3: the press lands at a flux under one advance's vent amount; the 10 % add at tick 10. */
    private static void armResidual(RealEngineFlyInVentProbeMain.Ctx c, H h) throws Exception {
        String id = "V3";
        Arm a = begin(c, h, id, 0, true);
        if (a == null || !stageFlux(c, h, a, RESIDUAL_FLUX)) {
            return;
        }
        String staged = "flux_set:" + f1(RESIDUAL_FLUX);
        int r0 = a.state.ventRePresses();
        int startsBefore = 0;
        int visibleFrom = 0;
        int firstVisible = -1;
        int startsAfterVisible = 0;
        int starts = 0;
        boolean k0Venting = false;
        boolean latched = false;
        StringBuilder at = new StringBuilder();
        while (a.k < V3_HOLD_TICKS + LOW_TAIL_TICKS) {
            boolean hold = a.k < V3_HOLD_TICKS;
            if (a.k == V3_ADD_K) {
                float amount = FLUX_ADD_LEVEL * a.last.maxFlux;
                if (!addFlux(c, h, a, amount)) {
                    return;
                }
                staged = "flux_add:" + f1(amount);
            }
            T t = drive(c, h, a, hold ? VENT : 0, false, staged);
            staged = "-";
            if (t.k == 0) {
                k0Venting = t.post.venting;
            }
            if (t.start) {
                starts++;
                note(at, starts, t);
            }
            if (t.k < V3_ADD_K && t.start) {
                startsBefore++;
            }
            if (t.k >= V3_ADD_K && t.visibleStart) {
                visibleFrom++;
                if (firstVisible < 0) {
                    firstVisible = t.k;
                }
            }
            if (hold && firstVisible >= 0 && t.k > firstVisible && t.start) {
                startsAfterVisible++;
            }
            if (hold && firstVisible >= 0 && "1".equals(t.post.latch)) {
                latched = true;
            }
        }
        boolean head = "head".equals(h.build);
        boolean common = startsBefore >= V3_ADD_K - 1 && visibleFrom == 1;
        boolean hit = head ? common && latched && startsAfterVisible == 0 : common;
        String cell = "k0_venting=" + k0Venting + " starts_before_add=" + startsBefore
                + " represses=" + (a.state.ventRePresses() - r0) + " visible_starts_from_add=" + visibleFrom
                + " first_visible_k=" + firstVisible + " starts_after_visible_in_hold=" + startsAfterVisible
                + " latch_set_after_add=" + (head ? String.valueOf(latched) : "n/a") + " at=" + at;
        done(c, h, a, "both builds re-press until the add, then ONE vent; HEAD latch then sets, no further start",
                hit, cell);
    }

    /**
     * V4 (shield bit) / V5 (fire): the companion held 30 ticks before the vent, then the vent bit
     * beside it through the server's vent and D ticks past its end, then both low.
     */
    private static void armCompanion(RealEngineFlyInVentProbeMain.Ctx c, H h, int d, boolean fire)
            throws Exception {
        String id = fire ? "V5" : "V4";
        Arm a = begin(c, h, id, d, true);
        if (a == null) {
            return;
        }
        a.countFiring = fire;
        int companion = fire ? 0 : SHIELD;
        float leadFlux0 = a.last.flux;
        int leadOn = 0;
        for (int i = 0; i < COMPANION_LEAD_TICKS; i++) {
            T t = drive(c, h, a, companion, fire, "-");
            leadOn += (fire ? t.post.firing > 0 : t.post.shieldOn) ? 1 : 0;
        }
        if (!fire && !a.last.shieldOn) {
            stagingFailed(h, id, d, "the shield never read on after the " + COMPANION_LEAD_TICKS + "-tick lead");
            return;
        }
        if (fire && leadOn == 0) {
            System.out.println(P + " arm_dropped arm=" + id + " d=" + d + " build=" + h.build
                    + " why=no weapon read firing in the " + COMPANION_LEAD_TICKS + "-tick unaimed lead (flux "
                    + f1(leadFlux0) + " to " + f1(a.last.flux) + ")");
            return;
        }
        float target = VENT_STAGE_LEVEL * a.last.maxFlux;
        if (!stageFlux(c, h, a, target)) {
            return;
        }
        String staged = "flux_set:" + f1(target);
        int ventK = a.k;
        int end = -1;
        int low = 0;
        int winOn = 0;
        int winStarts = 0;
        int onDuringVent = 0;
        float fluxAtEnd = Float.NaN;
        float fluxAtWinEnd = Float.NaN;
        boolean seen = false;
        while (a.k < VENT_ARM_CAP) {
            boolean hold = end < 0 || a.k <= end + d;
            if (!hold && low++ >= LOW_TAIL_TICKS) {
                break;
            }
            T t = drive(c, h, a, hold ? (VENT | companion) : 0, fire && hold, staged);
            staged = "-";
            boolean on = fire ? t.post.firing > 0 : t.post.shieldOn;
            if (end < 0 && seen && on) {
                onDuringVent++;
            }
            if (end >= 0 && t.k > end && t.k <= end + d) {
                winOn += on ? 1 : 0;
                winStarts += t.start ? 1 : 0;
                if (t.k == end + d) {
                    fluxAtWinEnd = t.post.flux;
                }
            }
            if (t.post.venting) {
                seen = true;
            } else if (seen && end < 0) {
                end = t.k;
                fluxAtEnd = t.post.flux;
            }
            if (!seen && t.k >= ventK + 5) {
                stagingFailed(h, id, d, "no venting read in the first 6 ticks after the vent press");
                return;
            }
        }
        if (end < 0) {
            stagingFailed(h, id, d, "the staged vent never ended in " + VENT_ARM_CAP + " ticks");
            return;
        }
        boolean head = "head".equals(h.build);
        // HEAD: the shield bit beside a held vent bit never raises (none in the window, none during the vent);
        // fire keeps a burst weapon's duty cycle (12 on, 5 off) so at least half the window. Base: shield pops of
        // one tick only (about one per 22 ticks), fire at most one tick.
        boolean hit = fire
                ? (head ? winOn >= d / 2 : winOn <= 1)
                : (head ? winOn == 0 && onDuringVent == 0 : winOn <= 1 + d / 22);
        String what = fire ? "firing" : "shield_on";
        String cell = what + "_ticks_in_window=" + winOn + "/" + d + " starts_in_window=" + winStarts
                + " flux_at_end=" + f1(fluxAtEnd) + " flux_at_window_end=" + f1(fluxAtWinEnd) + " end_k=" + end
                + " " + what + "_during_vent=" + onDuringVent + " lead_" + what + "=" + leadOn;
        String expect = fire
                ? "base at most a one-tick fire pop; HEAD fires at least D/2 ticks (a 12-on / 5-off burst)"
                : "base one-tick shield pops only (at most 1 + D/22); HEAD no shield in the window and none during"
                        + " the vent";
        done(c, h, a, expect, hit, cell);
    }

    /**
     * V6: the ship-system bit held until the server's system reads on, then the vent bit beside it (the
     * system bit still held: the pre-vent level a client holds while its own body vents) through the
     * server's vent and D ticks past its end, then both low; forward accelerate held throughout, so a
     * movement system's start shows as speed. The precondition is read, never assumed: the system on
     * at the vent press, and IDLE with {@code canBeActivated()} true on an apply inside the vent (the
     * vent forces an on system OUT, and its OUT + COOLDOWN must end before the vent does); a run that
     * misses either never staged its scene. Inside the vent the engine refuses every system press (its
     * activation flux raise fails while venting), so the window after the vent end is the only place
     * the held bit can start the system.
     *
     *
     */
    private static void armSysVent(RealEngineFlyInVentProbeMain.Ctx c, H h, int d) throws Exception {
        String id = "V6";
        Arm a = begin(c, h, id, d, true, true);
        if (a == null) {
            return;
        }
        a.sysCols = true;
        Object sys = h.shipGetSystem.invoke(c.ship);
        if (sys == null) {
            stagingFailed(h, id, d, "the seat hull has no ship system");
            return;
        }
        String sysId = String.valueOf(h.sysGetId.invoke(sys));
        int leadPresses = 0;
        while (a.k < V6_LEAD_CAP && !a.last.on) {
            T t = drive(c, h, a, SYSTEM | ACCEL, false, "-");
            leadPresses += t.sysPress ? 1 : 0;
        }
        if (!a.last.on) {
            stagingFailed(h, id, d, "the system never read on in the " + V6_LEAD_CAP + "-tick lead (sys " + a.last.sys
                    + ", can_act " + a.last.canAct + ", presses " + leadPresses + ")");
            return;
        }
        float target = V6_STAGE_LEVEL * a.last.maxFlux;
        if (!stageFlux(c, h, a, target)) {
            return;
        }
        String staged = "flux_set:" + f1(target);
        int ventK = a.k;
        String sysAfterPress = "-";
        int end = -1;
        int low = 0;
        int idleK = -1;
        int pressesDuringVent = 0;
        int onDuringVent = 0;
        int winPresses = 0;
        int winOn = 0;
        int winStarts = 0;
        int firstOnK = -1;
        int repressAtEnd = 0;
        int winRepresses = 0;
        String sysAtEnd = "-";
        String sysAtWinEnd = "-";
        float fluxAtEnd = Float.NaN;
        float fluxAtWinEnd = Float.NaN;
        float speedAtEnd = Float.NaN;
        float speedAtWinEnd = Float.NaN;
        float topAtEnd = Float.NaN;
        float topAtWinEnd = Float.NaN;
        float[] locAtEnd = null;
        float dist = Float.NaN;
        boolean seen = false;
        while (a.k < VENT_ARM_CAP) {
            boolean hold = end < 0 || a.k <= end + d;
            if (!hold && low++ >= LOW_TAIL_TICKS) {
                break;
            }
            T t = drive(c, h, a, hold ? (VENT | SYSTEM | ACCEL) : 0, false, staged);
            staged = "-";
            if (t.k == ventK) {
                sysAfterPress = t.post.sys;
            }
            if (end < 0 && t.pre.venting) {
                pressesDuringVent += t.sysPress ? 1 : 0;
                if (idleK < 0 && "IDLE".equals(t.pre.sys) && t.pre.canAct) {
                    idleK = t.k;
                }
            }
            if (end < 0 && t.post.venting && t.post.on) {
                onDuringVent++;
            }
            if (end >= 0 && t.k > end && t.k <= end + d) {
                winPresses += t.sysPress ? 1 : 0;
                winOn += t.post.on ? 1 : 0;
                winStarts += t.start ? 1 : 0;
                if (firstOnK < 0 && t.post.on) {
                    firstOnK = t.k;
                }
                if (t.k == end + d) {
                    sysAtWinEnd = t.post.sys;
                    fluxAtWinEnd = t.post.flux;
                    speedAtWinEnd = t.post.speed;
                    topAtWinEnd = t.post.top;
                    float[] loc = location(c);
                    dist = (float) Math.hypot(loc[0] - locAtEnd[0], loc[1] - locAtEnd[1]);
                    winRepresses = a.state.ventRePresses() - repressAtEnd;
                }
            }
            if (t.post.venting) {
                seen = true;
            } else if (seen && end < 0) {
                end = t.k;
                sysAtEnd = t.post.sys;
                fluxAtEnd = t.post.flux;
                speedAtEnd = t.post.speed;
                topAtEnd = t.post.top;
                locAtEnd = location(c);
                repressAtEnd = a.state.ventRePresses();
            }
            if (!seen && t.k >= ventK + 5) {
                stagingFailed(h, id, d, "no venting read in the first 6 ticks after the vent press");
                return;
            }
        }
        if (end < 0) {
            stagingFailed(h, id, d, "the staged vent never ended in " + VENT_ARM_CAP + " ticks");
            return;
        }
        if (idleK < 0) {
            stagingFailed(h, id, d, "the system never read IDLE with canBeActivated true inside the vent (" + sysId
                    + " after the vent press " + sysAfterPress + ", at the vent end " + sysAtEnd + ", vent_k " + ventK
                    + ", end_k " + end + ")");
            return;
        }
        boolean head = "head".equals(h.build);
        // HEAD: no vent re-press past the vent end, but the vent bit still held beside the system bit means no
        // activation press, so the system stays off and IDLE through the window. Base: every tail tick re-presses
        // the vent, the press lands inside that tick's zero-length vent and the engine refuses it.
        boolean hit = head ? winOn == 0 && "IDLE".equals(sysAtWinEnd) : winOn == 0;
        String cell = "system=" + sysId + " lead_ticks=" + ventK + " sys_after_vent_press=" + sysAfterPress
                + " vent_k=" + ventK + " idle_k=" + idleK + " end_k=" + end + " idle_before_end=" + (end - idleK)
                + " sys_presses_during_vent=" + pressesDuringVent + " sys_on_during_vent=" + onDuringVent
                + " sys_presses_in_window=" + winPresses + " sys_on_ticks_in_window=" + winOn + "/" + d
                + " first_on_after_end=" + (firstOnK < 0 ? "-" : String.valueOf(firstOnK - end))
                + " sys_state_at_end=" + sysAtEnd + " sys_state_at_window_end=" + sysAtWinEnd
                + " starts_in_window=" + winStarts + " vent_represses_in_window=" + winRepresses
                + " flux_at_end=" + f1(fluxAtEnd) + " flux_at_window_end=" + f1(fluxAtWinEnd)
                + " speed_at_end=" + f1(speedAtEnd) + " speed_at_window_end=" + f1(speedAtWinEnd)
                + " top_at_end=" + f1(topAtEnd) + " top_at_window_end=" + f1(topAtWinEnd)
                + " dist_in_window=" + f1(dist) + " stage_level=" + V6_STAGE_LEVEL;
        done(c, h, a, "precondition: the system on at the vent press, IDLE with canBeActivated before the vent end;"
                + " base no system start in the window (each tail tick's vent re-press makes the engine refuse the"
                + " press); HEAD no press under the held vent bit: the system off through the window, IDLE at its"
                + " end", hit, cell);
    }

    /**
     * V7: the cloak bit held until the server's cloak reads on, then the vent bit beside it (the cloak bit
     * still held: the pre-vent level a client holds while its own body vents) through the server's vent
     * and D ticks past its end, then both low. The precondition is read, never assumed: the cloak on at the
     * vent press, and IDLE with {@code canBeActivated()} true on an apply inside the vent. The vent press
     * forces an on cloak OUT on that same advance (its upkeep raise fails while venting and a venting hull's
     * cloak can always drop), and every raise press inside the vent is refused the same way (its activation
     * raise fails while venting), so the window after the vent end is the only place the held bit can raise
     * the cloak; the applier's cloak lane withholds a raise under the held vent bit.
     *
     *
     *
     */
    private static void armCloakVent(RealEngineFlyInVentProbeMain.Ctx c, H h, int d) throws Exception {
        String id = "V7";
        Arm a = begin(c, h, id, d, true, false, true);
        if (a == null) {
            return;
        }
        a.cloakCols = true;
        if (h.shipGetPhaseCloak.invoke(c.ship) == null) {
            stagingFailed(h, id, d, "the seat hull has no phase cloak");
            return;
        }
        float leadFlux0 = a.last.flux;
        int leadToggles = 0;
        while (a.k < V7_LEAD_CAP && !a.last.cloakOn) {
            T t = drive(c, h, a, CLOAK, false, "-");
            leadToggles += t.cloakIssued ? 1 : 0;
        }
        if (!a.last.cloakOn) {
            stagingFailed(h, id, d, "the cloak never read on in the " + V7_LEAD_CAP + "-tick lead (cloak "
                    + a.last.cloak + ", can_act " + a.last.cloakCanAct + ", toggles " + leadToggles + ")");
            return;
        }
        String lead = "lead_ticks=" + a.k + " lead_toggles=" + leadToggles + " lead_flux=" + f1(leadFlux0) + "->"
                + f1(a.last.flux) + " lead_hard=" + f1(a.last.hard) + " lead_cloak=" + a.last.cloak;
        float target = V7_STAGE_LEVEL * a.last.maxFlux;
        if (!stageFlux(c, h, a, target)) {
            return;
        }
        String staged = "flux_set:" + f1(target);
        int ventK = a.k;
        long toggleAtVent = a.state.cloakToggleTicks();
        boolean onAtPress = false;
        boolean onAfterPress = true;
        String cloakAfterPress = "-";
        int end = -1;
        int low = 0;
        int idleK = -1;
        int togglesDuringVent = 0;
        int onDuringVent = 0;
        int winToggles = 0;
        int winOn = 0;
        int winPhased = 0;
        int winStarts = 0;
        int firstOnK = -1;
        int repressAtEnd = 0;
        int winRepresses = 0;
        int lowStartK = -1;
        boolean onAtLowStart = false;
        int offAfterLow = -1;
        String cloakAtEnd = "-";
        String cloakAtWinEnd = "-";
        float fluxAtEnd = Float.NaN;
        float hardAtEnd = Float.NaN;
        float fluxAtWinEnd = Float.NaN;
        float hardAtWinEnd = Float.NaN;
        boolean seen = false;
        while (a.k < VENT_ARM_CAP) {
            boolean hold = end < 0 || a.k <= end + d;
            if (!hold && low++ >= LOW_TAIL_TICKS) {
                break;
            }
            T t = drive(c, h, a, hold ? (VENT | CLOAK) : 0, false, staged);
            staged = "-";
            if (t.k == ventK) {
                onAtPress = t.pre.cloakOn;
                onAfterPress = t.post.cloakOn;
                cloakAfterPress = t.post.cloak;
            }
            if (end < 0 && t.pre.venting) {
                togglesDuringVent += t.cloakIssued ? 1 : 0;
                if (idleK < 0 && "IDLE".equals(t.pre.cloak) && t.pre.cloakCanAct) {
                    idleK = t.k;
                }
            }
            if (end < 0 && t.post.venting && t.post.cloakOn) {
                onDuringVent++;
            }
            if (end >= 0 && t.k > end && t.k <= end + d) {
                winToggles += t.cloakIssued ? 1 : 0;
                winOn += t.post.cloakOn ? 1 : 0;
                winPhased += t.post.phased ? 1 : 0;
                winStarts += t.start ? 1 : 0;
                if (firstOnK < 0 && t.post.cloakOn) {
                    firstOnK = t.k;
                }
                if (t.k == end + d) {
                    cloakAtWinEnd = t.post.cloak;
                    fluxAtWinEnd = t.post.flux;
                    hardAtWinEnd = t.post.hard;
                    winRepresses = a.state.ventRePresses() - repressAtEnd;
                }
            }
            if (!hold) {
                if (lowStartK < 0) {
                    lowStartK = t.k;
                    onAtLowStart = t.pre.cloakOn;
                }
                if (offAfterLow < 0 && !t.post.cloakOn) {
                    offAfterLow = t.k - lowStartK + 1;
                }
            }
            if (t.post.venting) {
                seen = true;
            } else if (seen && end < 0) {
                end = t.k;
                cloakAtEnd = t.post.cloak;
                fluxAtEnd = t.post.flux;
                hardAtEnd = t.post.hard;
                repressAtEnd = a.state.ventRePresses();
            }
            if (!seen && t.k >= ventK + 5) {
                stagingFailed(h, id, d, "no venting read in the first 6 ticks after the vent press");
                return;
            }
        }
        if (end < 0) {
            stagingFailed(h, id, d, "the staged vent never ended in " + VENT_ARM_CAP + " ticks");
            return;
        }
        if (!onAtPress) {
            stagingFailed(h, id, d, "the cloak was not on at the vent press (after the press " + cloakAfterPress
                    + ", vent_k " + ventK + ")");
            return;
        }
        if (idleK < 0) {
            stagingFailed(h, id, d, "the cloak never read IDLE with canBeActivated true inside the vent (after the"
                    + " vent press " + cloakAfterPress + ", at the vent end " + cloakAtEnd + ", vent_k " + ventK
                    + ", end_k " + end + ")");
            return;
        }
        boolean head = "head".equals(h.build);
        // Both builds: the vent press drops the cloak and no cloak reads on inside the vent. HEAD: the cloak lane
        // withholds a raise under the held vent bit, so no toggle inside the vent and none in the window: the cloak
        // stays off through the window, IDLE at its end. Base: every tail tick re-presses the vent, the toggle lands
        // inside that tick's zero-length vent and the engine refuses it.
        //
        boolean common = !onAfterPress && onDuringVent == 0;
        boolean hit = common && winOn == 0
                && (!head || ("IDLE".equals(cloakAtWinEnd) && togglesDuringVent == 0));
        String cell = lead + " cloak_after_vent_press=" + cloakAfterPress + " vent_k=" + ventK + " idle_k=" + idleK
                + " end_k=" + end + " idle_before_end=" + (end - idleK)
                + " cloak_toggles_during_vent=" + togglesDuringVent + " cloak_on_during_vent=" + onDuringVent
                + " cloak_toggles_in_window=" + winToggles + " cloak_on_ticks_in_window=" + winOn + "/" + d
                + " phased_ticks_in_window=" + winPhased + "/" + d
                + " first_on_after_end=" + (firstOnK < 0 ? "-" : String.valueOf(firstOnK - end))
                + " cloak_state_at_end=" + cloakAtEnd + " cloak_state_at_window_end=" + cloakAtWinEnd
                + " starts_in_window=" + winStarts + " vent_represses_in_window=" + winRepresses
                + " flux_at_end=" + f1(fluxAtEnd) + " hard_at_end=" + f1(hardAtEnd)
                + " flux_at_window_end=" + f1(fluxAtWinEnd) + " hard_at_window_end=" + f1(hardAtWinEnd)
                + " cloak_off_after_low="
                + (!onAtLowStart ? "-" : offAfterLow < 0 ? "never" : String.valueOf(offAfterLow))
                + " toggles_from_vent_press=" + (a.state.cloakToggleTicks() - toggleAtVent)
                + " stage_level=" + V7_STAGE_LEVEL;
        done(c, h, a, "precondition: the cloak on at the vent press, IDLE with canBeActivated before the vent end;"
                + " both builds the vent press drops the cloak and none reads on inside the vent; base no cloak in"
                + " the window (each tail tick's vent re-press makes the engine refuse the raise); HEAD no raise"
                + " under the held vent bit: no cloak toggle inside the vent, the cloak off through the window, IDLE"
                + " at its end", hit, cell);
    }

    /** The seat hull's location (x, y). */
    private static float[] location(RealEngineFlyInVentProbeMain.Ctx c) throws Exception {
        Object loc = c.rig.shipGetLocation.invoke(c.ship);
        return new float[] {c.rig.vecX.getFloat(loc), c.rig.vecY.getFloat(loc)};
    }

    // ---------------------------------------------------------------- arms: system family

    /**
     * S1 (natural) / S2 (velocity staged at 1.3 x the hull's resting top speed, read at the arm's
     * start, along its facing: from the burn's first OUT read, through COOLDOWN, until 180 ticks after
     * the first apply that sees IDLE): the ship-system bit and forward accelerate held from rest. The
     * write starts inside OUT because the clamp is decided on the deactivation step itself (speed over
     * the unmodified top, else it clears);
     * an S2 whose isActive() never read true under IDLE never staged its scene.
     */
    private static void armSystem(RealEngineFlyInVentProbeMain.Ctx c, H h, boolean stagedClamp) throws Exception {
        String id = stagedClamp ? "S2" : "S1";
        Arm a = begin(c, h, id, 0, false);
        if (a == null) {
            return;
        }
        Object sys = h.shipGetSystem.invoke(c.ship);
        String sysId = sys == null ? "none" : String.valueOf(h.sysGetId.invoke(sys));
        if (!BURN_DRIVE_ID.equals(sysId)) {
            stagingFailed(h, id, 0, "no Burn Drive on the hull: system=" + sysId);
            return;
        }
        int cap = stagedClamp ? SYSTEM_STAGED_CAP : SYSTEM_HOLD_TICKS;
        float topRest = a.last.top;
        float stageV = CLAMP_STAGE_SPEED_MULT * topRest;
        float[] speeds = new float[cap];
        int firstCd = -1;
        int clampEnd = -1;
        int idleApply = -1;
        int idleActive = 0;
        int canActTrue = 0;
        int canActFalse = 0;
        int firstCanActIdle = -1;
        int pressIdleK = -1;
        boolean pressUnderClamp = false;
        int presses = 0;
        int pressInWindow = 0;
        int stagedTicks = 0;
        int burnIn = 0;
        int burnActive = 0;
        int burnOut = 0;
        boolean burnDone = false;
        float burnMaxSpeed = 0f;
        float burnMaxTop = 0f;
        float speedAtCd = Float.NaN;
        float topAtCd = Float.NaN;
        StringBuilder pressAt = new StringBuilder();
        StringBuilder next3 = new StringBuilder();
        while (a.k < cap) {
            String staged = "-";
            boolean clampPhase = firstCd < 0 ? "OUT".equals(a.last.sys)
                    : "COOLDOWN".equals(a.last.sys) || "IDLE".equals(a.last.sys);
            if (stagedClamp && clampPhase && (idleApply < 0 || a.k <= idleApply + CLAMP_STAGE_AFTER_IDLE_TICKS)) {
                setVelocityAlongFacing(c, stageV);
                staged = "velocity:" + f1(stageV);
                stagedTicks++;
            }
            T t = drive(c, h, a, ACCEL | SYSTEM, false, staged);
            speeds[t.k] = t.post.speed;
            boolean preIdle = "IDLE".equals(t.pre.sys);
            if (t.sysPress) {
                presses++;
                if (presses <= LIST_CAP) {
                    pressAt.append(" k").append(t.k).append('@').append(t.pre.sys).append(t.pre.active ? "/active" : "");
                }
            }
            if (firstCd < 0 && "COOLDOWN".equals(t.post.sys)) {
                firstCd = t.k;
                speedAtCd = t.post.speed;
                topAtCd = t.post.top;
            }
            if (firstCd >= 0 && clampEnd < 0 && pressIdleK < 0 && t.k > firstCd && !t.post.active) {
                clampEnd = t.k;
            }
            if (firstCd >= 0 && idleApply < 0 && t.k > firstCd && preIdle) {
                idleApply = t.k;
            }
            if (firstCd >= 0 && pressIdleK < 0 && "IDLE".equals(t.post.sys) && t.post.active) {
                idleActive++;
            }
            if (firstCd >= 0 && pressIdleK < 0 && t.k > firstCd && preIdle) {
                if (t.pre.canAct) {
                    canActTrue++;
                    if (firstCanActIdle < 0) {
                        firstCanActIdle = t.k;
                    }
                } else {
                    canActFalse++;
                }
            }
            if (t.sysPress && firstCd >= 0 && pressIdleK < 0 && preIdle) {
                pressIdleK = t.k;
                pressUnderClamp = t.pre.active;
            }
            if (stagedClamp && idleApply >= 0 && t.sysPress && t.k <= idleApply + CLAMP_STAGE_AFTER_IDLE_TICKS) {
                pressInWindow++;
            }
            if (pressIdleK >= 0 && t.k < pressIdleK + 3) {
                next3.append(t.post.sys).append(t.post.active ? "/a" : "").append(t.k < pressIdleK + 2 ? "," : "");
            }
            if (pressIdleK >= 0 && !burnDone) {
                switch (t.post.sys) {
                    case "IN": burnIn++; break;
                    case "ACTIVE": burnActive++; break;
                    case "OUT": burnOut++; break;
                    case "COOLDOWN": burnDone = true; break;
                    default: break;
                }
                burnMaxSpeed = Math.max(burnMaxSpeed, t.post.speed);
                burnMaxTop = Math.max(burnMaxTop, t.post.top);
            }
            if (stagedClamp && burnDone && idleApply >= 0 && t.k > idleApply + CLAMP_STAGE_AFTER_IDLE_TICKS + 60) {
                break;
            }
        }
        if (firstCd < 0) {
            stagingFailed(h, id, 0, "the burn never read COOLDOWN in " + a.k + " ticks");
            return;
        }
        if (idleApply < 0) {
            stagingFailed(h, id, 0, "no apply saw IDLE after the first COOLDOWN in " + a.k + " ticks");
            return;
        }
        if (stagedClamp && idleActive == 0) {
            stagingFailed(h, id, 0, "isActive never read true under IDLE with the velocity staged at " + f1(stageV)
                    + " from the first OUT read (cd_k " + firstCd + ", clamp_end_k " + clampEnd + ", idle_apply_k "
                    + idleApply + ")");
            return;
        }
        int clampStop = clampEnd >= 0 ? clampEnd : (pressIdleK >= 0 ? pressIdleK : a.k - 1);
        float bleed = (speedAtCd - speeds[clampStop]) / Math.max(1, clampStop - firstCd) / c.fixedDt;
        boolean head = "head".equals(h.build);
        boolean hit;
        String expect;
        if (stagedClamp) {
            hit = head ? pressIdleK >= 0 && pressIdleK == firstCanActIdle
                    && pressIdleK <= idleApply + CLAMP_STAGE_AFTER_IDLE_TICKS : pressInWindow == 0;
            expect = "base IDLE with NO press through the staged window; HEAD the press on the first IDLE apply"
                    + " whose canBeActivated reads true";
        } else {
            hit = head ? idleActive > 0 && pressIdleK == idleApply : idleActive > 0 && !pressUnderClamp;
            expect = "isActive holds past COOLDOWN into IDLE (the clamp); base no press under it; HEAD the press"
                    + " on the first IDLE apply";
        }
        String cell = "cd_k=" + firstCd + " speed_at_cd=" + f1(speedAtCd) + " top_at_cd=" + f1(topAtCd)
                + " idle_apply_k=" + idleApply + " idle_reads_under_active=" + idleActive
                + " clamp_end_k=" + clampEnd + " clamp_ticks=" + (clampStop - firstCd)
                + " bleed=" + f1(bleed) + "u/s/s press_idle_k=" + pressIdleK + " press_under_clamp=" + pressUnderClamp
                + " next3=" + next3 + " can_act_idle=" + canActTrue + "t/" + canActFalse + "f"
                + " new_burn_in/active/out=" + burnIn + "/" + burnActive + "/" + burnOut
                + " new_burn_max_speed=" + f1(burnMaxSpeed) + " new_burn_max_top=" + f1(burnMaxTop)
                + (stagedClamp ? " stage_v=" + f1(stageV) + " top_rest=" + f1(topRest) + " staged_ticks=" + stagedTicks
                        + " press_in_window=" + pressInWindow : "")
                + " presses=" + presses + pressAt;
        done(c, h, a, expect, hit, cell);
    }

    // ---------------------------------------------------------------- staging + settle + lines

    /** Settle (its own fresh state), then a fresh arm state and its first read. Null = never settled. */
    private static Arm begin(RealEngineFlyInVentProbeMain.Ctx c, H h, String id, int d, boolean vent)
            throws Exception {
        return begin(c, h, id, d, vent, false);
    }

    /**
     * {@link #begin} where a vent arm can also require rest with the system IDLE ({@code sysRest}: the
     * vent settle plus the system settle, decelerating), so an arm whose system ran in the last arm's
     * tail starts from IDLE.
     */
    private static Arm begin(RealEngineFlyInVentProbeMain.Ctx c, H h, String id, int d, boolean vent,
            boolean sysRest) throws Exception {
        return begin(c, h, id, d, vent, sysRest, false);
    }

    /**
     * {@link #begin} where a vent arm can also require the phase cloak off and IDLE ({@code cloakRest}: the
     * last arm's low tail can leave it in its COOLDOWN, which refuses the next arm's raise press).
     *
     */
    private static Arm begin(RealEngineFlyInVentProbeMain.Ctx c, H h, String id, int d, boolean vent,
            boolean sysRest, boolean cloakRest) throws Exception {
        RealEngineFlyInVentProbeMain.quietOthers(c);
        Arm s = new Arm("settle-" + id, d, vent, true);
        c.state = s.state;
        s.last = sample(c, h, s);
        int ok = 0;
        while (s.k < SETTLE_CAP && ok < SETTLE_HOLD_TICKS) {
            T t = drive(c, h, s, vent && !sysRest ? 0 : DECEL, false, "-");
            boolean ventSettled = !t.post.venting && !t.post.overloaded && t.post.flux <= 1f && !t.post.shieldOn;
            boolean restSettled = t.post.speed < REST_SPEED && "IDLE".equals(t.post.sys) && !t.post.active;
            boolean cloakSettled = !cloakRest || (!t.post.cloakOn && "IDLE".equals(t.post.cloak));
            boolean settled = vent ? ventSettled && (!sysRest || restSettled) && cloakSettled : restSettled;
            ok = settled ? ok + 1 : 0;
        }
        if (ok < SETTLE_HOLD_TICKS) {
            stagingFailed(h, id, d, "the settle never reached " + (vent ? "zero flux, no vent, shield off"
                    + (sysRest ? ", rest with the system IDLE" : "") + (cloakRest ? ", the cloak IDLE" : "")
                    : "rest with the system IDLE") + " in " + SETTLE_CAP + " ticks (flux " + f1(s.last.flux)
                    + " hard " + f1(s.last.hard) + " regroup " + s.last.regroup + " shield " + s.last.shieldOn + " speed " + f1(s.last.speed)
                    + " sys " + s.last.sys + " cloak " + s.last.cloak + " weapons " + weapons(c, h) + ")");
            return null;
        }
        Arm a = new Arm(id, d, vent, false);
        c.state = a.state;
        a.last = sample(c, h, a);
        System.out.println(P + " arm_begin arm=" + id + " d=" + d + " build=" + h.build + " tick=" + c.tick
                + " settle_ticks=" + s.k + " flux=" + f1(a.last.flux) + " max_flux=" + f1(a.last.maxFlux)
                + " shield=" + b(a.last.shieldOn) + " regroup=" + b(a.last.regroup) + " sys=" + a.last.sys
                + " active=" + b(a.last.active)
                + " speed=" + f1(a.last.speed) + " top=" + f1(a.last.top));
        return a;
    }

    /** Stage the hull's flux through the engine's own tracker setter; false = the write did not take. */
    private static boolean stageFlux(RealEngineFlyInVentProbeMain.Ctx c, H h, Arm a, float target) throws Exception {
        Object tracker = c.rig.shipGetFluxTracker.invoke(c.ship);
        h.fluxSetCurrFlux.invoke(tracker, target);
        float read = ((Number) c.rig.fluxGetCurr.invoke(tracker)).floatValue();
        System.out.println(P + " staged arm=" + a.id + " d=" + a.d + " build=" + h.build + " k=" + a.k
                + " what=flux_set target=" + f1(target) + " read=" + f1(read));
        if (Math.abs(read - target) > 0.5f) {
            stagingFailed(h, a.id, a.d, "the flux write did not take: target " + f1(target) + " read " + f1(read));
            return false;
        }
        return true;
    }

    /** Add hard flux the way incoming damage does (the tracker's own increase); false = refused. */
    private static boolean addFlux(RealEngineFlyInVentProbeMain.Ctx c, H h, Arm a, float amount) throws Exception {
        Object tracker = c.rig.shipGetFluxTracker.invoke(c.ship);
        float before = ((Number) c.rig.fluxGetCurr.invoke(tracker)).floatValue();
        Object ok = h.fluxIncreaseFlux.invoke(tracker, amount, true);
        float read = ((Number) c.rig.fluxGetCurr.invoke(tracker)).floatValue();
        System.out.println(P + " staged arm=" + a.id + " d=" + a.d + " build=" + h.build + " k=" + a.k
                + " what=flux_add amount=" + f1(amount) + " before=" + f1(before) + " read=" + f1(read)
                + " returned=" + ok);
        if (read - before < amount - 0.5f) {
            stagingFailed(h, a.id, a.d, "the flux add did not take: before " + f1(before) + " read " + f1(read));
            return false;
        }
        return true;
    }

    private static void setVelocityAlongFacing(RealEngineFlyInVentProbeMain.Ctx c, float speed) throws Exception {
        double rad = Math.toRadians((Float) c.rig.shipGetFacing.invoke(c.ship));
        Object vel = c.rig.shipGetVelocity.invoke(c.ship);
        c.rig.vecX.setFloat(vel, (float) (Math.cos(rad) * speed));
        c.rig.vecY.setFloat(vel, (float) (Math.sin(rad) * speed));
    }

    private static void note(StringBuilder at, int n, T t) {
        if (n <= LIST_CAP) {
            at.append(at.length() == 0 ? "" : ",").append('k').append(t.k).append('@').append(f1(t.fluxBefore))
                    .append(t.visibleStart ? "v" : "i");
        } else if (n == LIST_CAP + 1) {
            at.append(",...");
        }
    }

    private static void done(RealEngineFlyInVentProbeMain.Ctx c, H h, Arm a, String expect, boolean hit,
            String cell) {
        if (a.rejected > 0) {
            stagingFailed(h, a.id, a.d, a.rejected + " frames were rejected by the apply gate");
            return;
        }
        h.armsRead++;
        System.out.println(P + " arm_done arm=" + a.id + " d=" + a.d + " build=" + h.build + " hit=" + hit
                + " expect=\"" + expect + "\" cell=\"" + cell + "\" ticks=" + a.k + " end_tick=" + c.tick);
    }

    private static void stagingFailed(H h, String arm, int d, String why) {
        h.stagingFailed++;
        System.out.println(P + " staging_failed arm=" + arm + " d=" + d + " build=" + h.build + " why=" + why);
    }

    /** The latch field on the loaded apply state, or null on the pre-remedy class (the build read). */
    private static Field latchField() {
        try {
            Field f = PilotApplyState.class.getDeclaredField(LATCH_FIELD);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException absent) {
            return null; // the build line prints pca_has_latch=false: this IS the read
        }
    }

    private static String codeSource(String className) {
        try {
            Class<?> k = Class.forName(className, false, RealEngineHeldBitProbeMain.class.getClassLoader());
            return String.valueOf(k.getProtectionDomain().getCodeSource().getLocation());
        } catch (Throwable t) {
            return "?(" + t.getClass().getSimpleName() + ")"; // printed on the build line
        }
    }

    /** The {@code --only} arm filter (a smoke boot runs one arm id; empty = every arm). */
    private static boolean want(H h, String id) {
        return h.only.isEmpty() || h.only.equals(id);
    }

    /** {@link #want} for a windowed arm: its id runs every window, {@code id:D} that window alone. */
    private static boolean want(H h, String id, int d) {
        return want(h, id) || h.only.equals(id + ":" + d);
    }

    private static String b(boolean v) {
        return v ? "1" : "0";
    }

    private static String f1(float f) {
        return RealEngineFlyInVentProbeMain.f1(f);
    }

    private static String f2(float f) {
        return String.format(java.util.Locale.ROOT, "%.2f", f);
    }

    /** Every weapon on the hull as id:firing:ammo (bounded: the variant's own slots). */
    private static String weapons(RealEngineFlyInVentProbeMain.Ctx c, H h) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Object w : (List<?>) h.shipGetAllWeapons.invoke(c.ship)) {
            sb.append(sb.length() == 0 ? "" : ",").append(h.weaponGetId.invoke(w)).append(':')
                    .append(b(Boolean.TRUE.equals(h.weaponIsFiring.invoke(w)))).append(':')
                    .append(h.weaponGetAmmo.invoke(w));
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }
}
