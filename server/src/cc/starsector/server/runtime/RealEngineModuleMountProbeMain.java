package cc.starsector.server.runtime;

import cc.starsector.server.bridge.ModuleMountRefused;
import cc.starsector.server.bridge.RealEngineDemoRoster;
import cc.starsector.server.bridge.SeatRebind;
import cc.starsector.server.match.MatchDescriptor;
import cc.starsector.server.match.MatchDescriptors;
import cc.starsector.server.names.EngineSym;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The game-free REAL-ENGINE measure of a killed fortress module's mount: when an UNSEATED station
 * module dies through the engine's own death cycle, what do the three liveness reads of
 * {@link SeatRebind#mountStationModule} see, from which frame, and what does the mount call then
 * do: a typed {@link ModuleMountRefused} (which kind), another throw (the serve-ending kind), or a
 * mount of a dead body.
 *
 * <p><b>Boot</b> = {@link RealEngineFlyInVentProbeMain#boot}'s (shared, never copied) on a fortress
 * descriptor minted game-free by the wrapper; frames advance at a fixed dt on this thread, which
 * also makes every mount call. The station base and its modules come from the product's own
 * descriptor roster, so the mount's first guards (roster deployed, a station base, an active
 * descriptor) read as on a serve. The claim row (slot id + expected module variant) is the serve's
 * census row for the descriptor's station variant ({@link MatchDescriptors#moduleSeatCensus}).
 * Foe hulls (side 1) lose their AI and hold fire so no fight touches the station; side 0 stays stock.
 *
 * <p><b>Seat</b> = the descriptor's lowest seat, never flown in: its wire id is not live-mapped, the
 * state the mount's live-map guard reads at a respawn (the serve's despawn drain vacates a dead
 * hull's mapping before the next claim).
 *
 * <p><b>Arms</b> (one boot, in this order): {@code kill-late} kills module A with
 * {@link SeatRebind#forceKillShip} (the engine's applyDamage death cycle), reads child / parented /
 * alive / hulk / in-engine after every frame for 600 frames (a row at +1, +60, +600 and on every
 * change) and mounts at +600; {@code kill-now} kills module B, advances ONE frame and mounts (the
 * earliest a claim could land); {@code control} mounts untouched module C and must read MOUNTED,
 * else the probe's call shape is not the serve's (STAGING FAILED). A kill arm that MOUNTS is
 * dismounted before the next arm, so the seat is unmapped again.
 *
 * <p>Exit: 0 = every arm read (each outcome is a reading, a MOUNTED or another throw on a killed
 * module included); 1 = staging failed (no fortress, a module that would not die, the control not
 * mounted); 2 = boot or the probe itself threw. NEVER calls getPlayerShip(). Pure probe:
 * no product code touched; the one read the product lacks (the station base hull) is reflective.
 *
 */
public final class RealEngineModuleMountProbeMain {

    private static final String P = "modmount-probe";
    private static final int LATE_FRAMES = 600;
    private static final int MSG_CAP = 200;
    private static final String EXPECT_KILL_LATE = "REFUSED:not_alive|REFUSED:no_child";
    private static final String EXPECT_KILL_NOW = "REFUSED:not_alive";
    private static final String EXPECT_CONTROL = "MOUNTED";

    private RealEngineModuleMountProbeMain() {
    }

    /** Ends the run as STAGING FAILED with one bounded reason token. */
    private static final class StagingFailed extends Exception {
        final String why;

        StagingFailed(String why) {
            super(why);
            this.why = why;
        }
    }

    /** The reflective handles the liveness reads need beyond the shared rig. */
    private static final class Reads {
        RealEngineFlyInVentProbeMain.Ctx c;
        Object base;
        Method getChildModulesCopy;
        Method getStationSlot;
        Method getParentStation;
        Method getHitpoints;
        Method getOwner;
        Method isShipAlive;
    }

    /** One claimable module: the serve's census row + the body under its slot at census time. */
    private static final class Module {
        MatchDescriptors.ModuleSeat row;
        Object body;
    }

    /** One frame's read of a module body: the mount's three liveness predicates + hulk + in-engine. */
    private record Read(boolean child, boolean parented, boolean alive, boolean hulk,
            boolean inEngine, float hp) {
        String fields() {
            return "child=" + child + " parented=" + parented + " alive=" + alive + " hulk=" + hulk
                    + " in_engine=" + inEngine + " hp=" + RealEngineFlyInVentProbeMain.f1(hp)
                    + " dead_per_hypothesis=" + dead();
        }

        String compact() {
            return "c=" + bit(child) + " p=" + bit(parented) + " a=" + bit(alive) + " h=" + bit(hulk)
                    + " e=" + bit(inEngine);
        }

        /** The hypothesis' death signs: a hulk, not engine-alive, or detached from its slot. */
        boolean dead() {
            return hulk || !alive || !child;
        }

        boolean sameFlags(Read o) {
            return child == o.child && parented == o.parented && alive == o.alive && hulk == o.hulk
                    && inEngine == o.inEngine;
        }
    }

    /** One arm's mount reading. */
    private static final class Outcome {
        String token;   // REFUSED:<kind> | FATAL:<simple class> | MOUNTED
        String printed; // the brief's outcome=<...> form
        String msg;
        boolean match;
    }

    public static void main(String[] args) {
        RealEngineFlyInVentProbeMain.Ctx c = new RealEngineFlyInVentProbeMain.Ctx();
        c.fixedDt = 1f / 60f;
        int settle = 60;
        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "--fixed-dt": c.fixedDt = Float.parseFloat(args[++i]); break;
                case "--settle-frames": settle = Integer.parseInt(args[++i]); break;
                default: break;
            }
        }
        System.out.println(P + "-begin fixed_dt=" + c.fixedDt + " settle_frames=" + settle
                + " late_frames=" + LATE_FRAMES
                + " descriptor_set=" + (System.getProperty("cc.match.descriptor") != null));
        try {
            RealEngineFlyInVentProbeMain.boot(c);
        } catch (Throwable t) {
            Throwable cause = RealEngineFlyInVentProbeMain.unwrap(t);
            System.out.println(P + "-end staging=FAILED why=boot_threw class="
                    + cause.getClass().getSimpleName() + " msg=\"" + clip(cause.getMessage()) + "\"");
            cause.printStackTrace(System.out);
            System.exit(2);
            return;
        }
        try {
            String[] out = run(c, settle);
            System.out.println(P + "-end staging=OK kill-now=" + out[1] + " kill-late=" + out[0]
                    + " control=" + out[2] + " end_tick=" + c.tick);
            System.exit(0);
        } catch (StagingFailed failed) {
            System.out.println(P + "-end staging=FAILED why=" + failed.why + " end_tick=" + c.tick);
            System.exit(1);
        } catch (Throwable t) {
            Throwable cause = RealEngineFlyInVentProbeMain.unwrap(t);
            System.out.println(P + "-end staging=FAILED why=probe_threw class="
                    + cause.getClass().getSimpleName() + " msg=\"" + clip(cause.getMessage())
                    + "\" end_tick=" + c.tick);
            cause.printStackTrace(System.out);
            System.exit(2);
        }
    }

    /** Settle, census, the three arms; returns {kill-late, kill-now, control} outcome tokens. */
    private static String[] run(RealEngineFlyInVentProbeMain.Ctx c, int settle) throws Exception {
        for (int i = 0; i < settle; i++) {
            c.step.step(c.fixedDt, c.tick++);
        }
        if (!RealEngineDemoRoster.deployed() || !RealEngineDemoRoster.stationDeployed()) {
            throw new StagingFailed("fortress_not_deployed");
        }
        MatchDescriptor descriptor = RealEngineDemoRoster.deployedDescriptorOrNull();
        if (descriptor == null) {
            throw new StagingFailed("no_deployed_descriptor");
        }
        String censusVariantId = null;
        for (MatchDescriptor.RosterRow row : descriptor.roster()) {
            if (MatchDescriptors.isStationVariantId(row.variantId())) {
                censusVariantId = row.variantId();
            }
        }
        if (censusVariantId == null) {
            throw new StagingFailed("no_station_roster_row");
        }
        Reads rd = buildReads(c);
        int foes = quietFoes(rd);
        List<Module> census = census(rd, censusVariantId);
        System.out.println(P + " staged tick=" + c.tick + " station_variant=" + censusVariantId
                + " base_hulk=" + RealEngineDemoRoster.stationBaseHulk() + " claimable="
                + census.size() + " foes_quieted=" + foes);
        if (census.size() < 3) {
            throw new StagingFailed("census_short_of_three_live_modules");
        }

        List<MatchDescriptor.Seat> seats = new ArrayList<>(descriptor.seats());
        seats.sort(Comparator.comparingInt(MatchDescriptor.Seat::seatId));
        int seatId = seats.get(0).seatId();
        long seatWireId = seats.get(0).shipId();
        boolean mapped = RealEngineDemoRoster.liveShipForWireIdOrNull(seatWireId) != null;
        System.out.println(P + " seat seat=" + seatId + " wire=" + seatWireId + " live_mapped="
                + mapped + " state=never_flown_in");
        if (mapped) {
            throw new StagingFailed("seat_wire_live_mapped_at_start");
        }
        System.out.println(P + " hypothesis dead=\"hulk=true alive=false, or child=false (detached)\""
                + " kill-late=" + EXPECT_KILL_LATE + " kill-now=" + EXPECT_KILL_NOW
                + " control=" + EXPECT_CONTROL);

        String late = killArm(rd, "kill-late", census.get(0), LATE_FRAMES, seatId, seatWireId,
                EXPECT_KILL_LATE);
        String now = killArm(rd, "kill-now", census.get(1), 1, seatId, seatWireId, EXPECT_KILL_NOW);
        String control = controlArm(rd, census.get(census.size() - 1), seatId, seatWireId);
        return new String[] {late, now, control};
    }

    private static Reads buildReads(RealEngineFlyInVentProbeMain.Ctx c) throws Exception {
        ClassLoader loader = RealEngineModuleMountProbeMain.class.getClassLoader();
        Reads rd = new Reads();
        rd.c = c;
        // Package-private on the roster with no public getter: the base hull the mount compares to.
        Field baseField = RealEngineDemoRoster.class.getDeclaredField("stationBaseShip");
        baseField.setAccessible(true);
        rd.base = baseField.get(null);
        if (rd.base == null) {
            throw new StagingFailed("station_base_null");
        }
        Class<?> shipClass = c.rig.shipClass;
        Class<?> shipApi = Class.forName(RealEngineFlyInVentProbeMain.SHIP_API, false, loader);
        rd.getChildModulesCopy = shipClass.getMethod("getChildModulesCopy");
        rd.getStationSlot = shipClass.getMethod("getStationSlot");
        rd.getParentStation = shipClass.getMethod("getParentStation");
        rd.getHitpoints = shipApi.getMethod("getHitpoints");
        rd.getOwner = shipApi.getMethod("getOwner");
        rd.isShipAlive = EngineSym.COMBAT_ENGINE_CLASS.load(loader).getMethod("isShipAlive", shipApi);
        return rd;
    }

    /** Side-1 hulls lose their AI and hold fire (idempotent); returns how many were quieted. */
    private static int quietFoes(Reads rd) throws Exception {
        RealEngineFlyInVentProbeMain.Rig r = rd.c.rig;
        int n = 0;
        for (Object s : engineShips(rd)) {
            if (((Number) rd.getOwner.invoke(s)).intValue() != 1) {
                continue;
            }
            if (r.shipGetShipAI.invoke(s) != null && r.shipSetShipAI != null) {
                r.shipSetShipAI.invoke(s, new Object[] {null});
            }
            r.shipSetHoldFire.invoke(s, true);
            n++;
        }
        return n;
    }

    /** One census row a claimable module; keeps the rows whose slot holds an engine-alive child. */
    private static List<Module> census(Reads rd, String censusVariantId) throws Exception {
        List<Module> live = new ArrayList<>();
        for (MatchDescriptors.ModuleSeat row : MatchDescriptors.moduleSeatCensus(censusVariantId)) {
            Module m = new Module();
            m.row = row;
            m.body = childInSlot(rd, row.slotId());
            String state = "child=false";
            if (m.body != null) {
                Read r = read(rd, m);
                state = r.fields();
                if (r.alive && !r.hulk) {
                    live.add(m);
                }
            }
            System.out.println(P + " census token=" + row.token() + " slot=\"" + row.slotId()
                    + "\" variant=" + row.moduleVariantId() + " " + state);
        }
        return live;
    }

    /** The mount's own slot lookup: the first Ship child of the base whose station slot id matches. */
    private static Object childInSlot(Reads rd, String slotId) throws Exception {
        Object raw = rd.getChildModulesCopy.invoke(rd.base);
        if (!(raw instanceof List)) {
            return null;
        }
        for (Object child : (List<?>) raw) {
            if (child == null || !rd.c.rig.shipClass.isInstance(child)) {
                continue;
            }
            Object slot = rd.getStationSlot.invoke(child);
            if (slot != null && slotId.equals(slot.getClass().getMethod("getId").invoke(slot))) {
                return child;
            }
        }
        return null;
    }

    private static List<?> engineShips(Reads rd) throws Exception {
        RealEngineFlyInVentProbeMain.Rig r = rd.c.rig;
        return new ArrayList<Object>((List<?>) r.repoGetList.invoke(r.getObjects.invoke(r.engine),
                r.shipClass));
    }

    private static Read read(Reads rd, Module m) throws Exception {
        Object found = childInSlot(rd, m.row.slotId());
        boolean inEngine = false;
        for (Object s : engineShips(rd)) {
            if (s == m.body) {
                inEngine = true;
                break;
            }
        }
        return new Read(found != null && found == m.body,
                rd.getParentStation.invoke(m.body) == rd.base,
                Boolean.TRUE.equals(rd.isShipAlive.invoke(rd.c.rig.engine, m.body)),
                Boolean.TRUE.equals(rd.c.rig.shipIsHulk.invoke(m.body)),
                inEngine,
                ((Number) rd.getHitpoints.invoke(m.body)).floatValue());
    }

    /**
     * A kill arm: the engine's own death cycle on an unseated module, {@code frames} advances with a
     * read after each (a row at +1, +60, +600 and on every change), then the mount call.
     */
    private static String killArm(Reads rd, String arm, Module m, int frames, int seatId,
            long seatWireId, String expect) throws Exception {
        Read pre = read(rd, m);
        row(arm, "pre", pre);
        if (pre.dead()) {
            throw new StagingFailed(arm + "_module_dead_before_kill");
        }
        boolean killCall = SeatRebind.forceKillShip(m.body, P);
        Read last = read(rd, m);
        StringBuilder timeline = new StringBuilder("+0 " + last.compact());
        row(arm, "+0", last);
        int diedAt = last.dead() ? 0 : -1;
        for (int f = 1; f <= frames; f++) {
            rd.c.step.step(rd.c.fixedDt, rd.c.tick++);
            Read r = read(rd, m);
            if (f == 1 || f == 60 || f == LATE_FRAMES || !r.sameFlags(last)) {
                row(arm, "+" + f, r);
                timeline.append(" | +").append(f).append(' ').append(r.compact());
            }
            if (diedAt < 0 && r.dead()) {
                diedAt = f;
            }
            last = r;
        }
        Outcome o = null;
        if (diedAt >= 0 || frames < LATE_FRAMES) {
            o = mount(rd, arm, "+" + frames, seatId, seatWireId, m, expect);
        }
        if (diedAt < 0) {
            // Not dead at the mount frame: watch on to tell "not dead yet" from "would not die".
            for (int f = frames + 1; f <= LATE_FRAMES && diedAt < 0; f++) {
                rd.c.step.step(rd.c.fixedDt, rd.c.tick++);
                Read r = read(rd, m);
                if (!r.sameFlags(last)) {
                    row(arm, "+" + f + " post_mount", r);
                    timeline.append(" | +").append(f).append(" post_mount ").append(r.compact());
                }
                if (r.dead()) {
                    diedAt = f;
                }
                last = r;
            }
        }
        System.out.println(P + " arm_done arm=" + arm + " token=" + m.row.token() + " slot=\""
                + m.row.slotId() + "\" seat=" + seatId + " kill_call=" + killCall + " died_at="
                + (diedAt < 0 ? "never" : "+" + diedAt) + " timeline=\"" + timeline + "\""
                + " outcome=" + (o == null ? "NOT_CALLED" : o.token) + " expect=\"" + expect
                + "\" grade=" + (o == null ? "NONE" : o.match ? "MATCH" : "BREAK")
                + " msg=\"" + (o == null ? "" : o.msg) + "\"");
        if (diedAt < 0) {
            throw new StagingFailed(arm + "_module_would_not_die");
        }
        unmapIfMounted(arm, o, seatId, seatWireId);
        return o.token;
    }

    /** The control: an untouched module, the same call; anything but MOUNTED = the probe is wrong. */
    private static String controlArm(Reads rd, Module m, int seatId, long seatWireId) throws Exception {
        Read pre = read(rd, m);
        row("control", "pre", pre);
        if (pre.dead()) {
            throw new StagingFailed("control_module_dead_before_mount");
        }
        Outcome o = mount(rd, "control", "+0", seatId, seatWireId, m, EXPECT_CONTROL);
        System.out.println(P + " arm_done arm=control token=" + m.row.token() + " slot=\""
                + m.row.slotId() + "\" seat=" + seatId + " kill_call=none died_at=never"
                + " timeline=\"pre " + pre.compact() + "\" outcome=" + o.token + " expect=\""
                + EXPECT_CONTROL + "\" grade=" + (o.match ? "MATCH" : "BREAK") + " msg=\"" + o.msg
                + "\"");
        if (!o.match) {
            throw new StagingFailed("control_not_mounted_" + o.token.replace(':', '_'));
        }
        return o.token;
    }

    /** The serve's call shape: seat id + its wire id, the census row's slot id + module variant id. */
    private static Outcome mount(Reads rd, String arm, String frame, int seatId, long seatWireId,
            Module m, String expect) {
        Outcome o = new Outcome();
        try {
            SeatRebind.ModuleMountResult r = SeatRebind.mountStationModule(seatId, seatWireId,
                    m.row.slotId(), m.row.moduleVariantId());
            o.token = "MOUNTED";
            o.printed = "MOUNTED";
            o.msg = clip("variant=" + r.variantId() + " side=" + r.side() + " cr_per_mille="
                    + r.crPerMille() + " stable_id_set=" + (r.stableId() != null
                            && !r.stableId().isBlank()) + " live_mapped="
                    + (RealEngineDemoRoster.liveShipForWireIdOrNull(seatWireId) == m.body));
        } catch (ModuleMountRefused refused) {
            o.token = "REFUSED:" + refused.kind().word();
            o.printed = "REFUSED kind=" + refused.kind().word();
            o.msg = clip(refused.getMessage());
        } catch (Throwable t) {
            o.token = "FATAL:" + t.getClass().getSimpleName();
            o.printed = "FATAL class=" + t.getClass().getSimpleName();
            Throwable cause = RealEngineFlyInVentProbeMain.unwrap(t.getCause() == null ? t : t.getCause());
            o.msg = clip(t.getMessage() + (cause != t ? " cause=" + cause.getClass().getSimpleName() : ""));
        }
        o.match = ("|" + expect + "|").contains("|" + o.token + "|");
        System.out.println(P + " mount arm=" + arm + " frame=" + frame + " tick=" + rd.c.tick
                + " outcome=" + o.printed + " msg=\"" + o.msg + "\" expect=\"" + expect
                + "\" grade=" + (o.match ? "MATCH" : "BREAK"));
        return o;
    }

    /** A kill arm that MOUNTED leaves the seat live-mapped; the next arm needs it unmapped. */
    private static void unmapIfMounted(String arm, Outcome o, int seatId, long seatWireId)
            throws StagingFailed {
        if (!"MOUNTED".equals(o.token)) {
            return;
        }
        String how;
        try {
            how = "dismount:" + SeatRebind.dismountStationModule(seatId, seatWireId);
        } catch (Throwable t) {
            how = "dismount_threw:" + t.getClass().getSimpleName();
            RealEngineDemoRoster.vacateSeatHull(seatId, seatWireId);
        }
        boolean mapped = RealEngineDemoRoster.liveShipForWireIdOrNull(seatWireId) != null;
        System.out.println(P + " unmap arm=" + arm + " how=" + clip(how) + " live_mapped=" + mapped);
        if (mapped) {
            throw new StagingFailed("seat_still_mapped_after_" + arm);
        }
    }

    private static void row(String arm, String frame, Read r) {
        System.out.println(P + " row arm=" + arm + " frame=" + frame + " " + r.fields());
    }

    private static String bit(boolean b) {
        return b ? "1" : "0";
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String flat = s.replace('"', '\'').replace('\r', ' ').replace('\n', ' ');
        return flat.length() <= MSG_CAP ? flat : flat.substring(0, MSG_CAP);
    }
}
