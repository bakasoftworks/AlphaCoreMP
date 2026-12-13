package cc.starsector.server.fire;

import cc.starsector.server.bridge.PilotApplyState;
import cc.starsector.server.runtime.AdoptServeRegistry;
import cc.starsector.server.runtime.ShotSweepLaw;
import com.fs.starfarer.api.combat.BoundsAPI;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.loading.ProjectileSpawnType;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;
import org.lwjgl.util.vector.Vector2f;

/**
 * The hop gate of the adopt re-pose.
 *
 * <p>WHY: an adopted newborn is moved from the point the engine spawned it at (S) to the muzzle
 * the firing client declared (M), and the engine never tests the line between the two. Before
 * that move this gate sweeps the hop S to M against the bodies present and answers one thing:
 * may the newborn be moved. It decides a teleport, never a hit: a crossing only keeps the newborn
 * where the engine spawned it. The shot still flies: on the declared bearing when that bearing
 * also holds from the spawn point, else exactly as the engine spawned it (next paragraph).
 * Nothing is damaged, rejected or reported to the firing client, and the engine's own collision
 * pass stays the only judge of what the shot hits.
 *
 * <p>THE BEARING FROM S. The fence that admitted the
 * declaration tested its bearing from the declared muzzle M only. A withheld newborn flies from
 * S, and S and M may lie far enough apart that the same bearing leaves the mount's arc when flown
 * from S: by declaring a muzzle that withholds, a client could otherwise fly a line no fence saw.
 * So whenever the hop does not sweep clear (or the track gate withholds it), the bearing is re-tested
 * from S ({@link #bearingHoldsFrom});
 * a bearing that fails there, or cannot be tested, is not written at all. The newborn then stays
 * the engine's own birth and is counted ({@link #KEEP_ENGINE}).
 *
 * <p>Shape: a public-API adapter over {@link ShotSweepLaw}. Every decision (the class table, the
 * side relation, station kin, the shield points, the outline pose, the crossing tests, the track
 * bound) is the law's; this class only reads the engine through its public interfaces, hands the
 * law plain numbers and puts the law's shield points to the engine's own arc test. No reflection.
 *
 * <p>Order of one sweep: the declaration's own numbers first (a muzzle or speed that is not
 * finite, or a bearing outside the registry's bound = nothing is written at all); then the track
 * bound (how far the ship centre the declaration implies lies from the firing ship's recorded
 * track: counted, and withholding a far hop's location write only when its gate setting is on);
 * then the walk over the tick's body list; last, for a hop that did not sweep clear or that the
 * track gate withheld, the bearing's re-test from S. A body is a candidate through the law's pair
 * gate (its class, the relation of the two sides, not the source nor its station kin; for a ray
 * also not a body launched by the ray's own source), then through a broad phase on the LISTED
 * circle. A candidate past it is re-read LIVE (pose, shield, outline: never cached): a raised
 * shield first, every point the law names put to the engine's arc test; then the hull outline
 * posed at the live location and facing, or the collision circle for a body without one. The
 * first blocking body ends the walk. Any answer the law refuses, and any throw, withholds the
 * move and is counted unswept: this gate never throws into the fire dispatch.
 *
 * <p>The body list: filled once per serve tick (its three-part key = {@link #listEngine}) from the
 * engine's ships, missiles and asteroids into reused parallel arrays that only grow, by doubling;
 * once grown, a birth allocates nothing of ours (the engine's outline read returns its own list
 * copy; a list the engine hands out without random access costs its iterator). The
 * listed circle is the body's collision radius, widened to a carried shield's reach, plus one
 * tick of the body's own motion, so a body that moved inside the tick is still found before its
 * live re-read.
 *
 * <p>NOT PORTED (as in the law): the engine's ghost flag, its pierce flag and its
 * inside-bounds-collision switch are off the public API; each omission only withholds a move the
 * engine would have let pass. TWO BLIND SPOTS: a collidable entity a mod adds outside the three
 * public lists is never seen; and the walk runs inside the engine's advance, so it reads poses
 * mid-advance (some bodies already moved this tick, some not).
 *
 *
 * <p>Threading: called only from the engine's fire dispatch on the serve thread, so plain statics
 * suffice (the emitter's idiom). The meters live in {@link AdoptServeRegistry}.
 */
public final class AdoptHopSweep {

    /** Nothing may be written: the declared muzzle or speed is not finite, or the bearing is out of bound. */
    public static final int NO_WRITE = 0;
    /** The hop swept clear and the track gate did not withhold it: the newborn may be moved to the declared muzzle. */
    public static final int REPOSE = 1;
    /**
     * The hop is blocked, could not be judged or was withheld by the track gate, and the declared bearing holds from the engine's
     * spawn point: the newborn keeps that point; the bearing, a ray's tail and the speed are
     * still written.
     */
    public static final int WITHHOLD = 2;
    /**
     * Withheld AND the declared bearing fails from the engine's spawn point (off the mount's arc
     * by more than the fence's tolerance, or not testable): nothing may be written. The newborn
     * stays the engine's own birth: its spawn point, its facing and spread draw, its velocity,
     * its tail.
     */
    public static final int KEEP_ENGINE = 3;

    private static final int INITIAL_BODIES = 256;
    private static final int INITIAL_OUTLINE_FLOATS = 256;

    /** The per-pair handles {@link #excluded} hands the law's kin predicate (identity, not list order). */
    private static final int H_SOURCE = 0;
    private static final int H_BODY = 1;
    private static final int H_SOURCE_PARENT = 2;
    private static final int H_BODY_PARENT = 3;
    private static final int H_BODY_SOURCE = 4;
    private static final int H_BODY_SOURCE_PARENT = 5;
    private static final int H_NEWBORN = 6;

    /** The law's class code per API collision class, by ordinal; built on the first sweep. */
    private static int[] classCodes;

    /**
     * The key the body list was filled for; a null engine =
     * no usable list. Three parts, and a change in ANY refills: the engine's identity, the
     * registry's serve stamp ({@link AdoptServeRegistry#serveTick}), and the engine's own
     * elapsed-time clock as read at the fill (raw float bits, so a clock that reads NaN still
     * compares equal to itself).
     *
     * <p>WHY both clocks: the stamp is a convention a driver can forget (it then reads one value
     * for good); the engine's clock cannot be forgotten, but it is a float that stops advancing
     * once one engine has run for days. Each alone has a silent stale mode, in which a later
     * tick's birth walks an older tick's list and a broad-phase miss on stale centres skips the
     * live re-read; together neither does. Never the tick a declaration was posted on: a birth the
     * engine delivers late carries an older post's tick.
     *
     */
    private static CombatEngineAPI listEngine;
    private static long listTick;
    private static int listClockBits;
    private static int bodyCount;
    /** Leading slots of {@link #bodyRef} that may still hold a reference (cleared past the list at each fill). */
    private static int bodyHigh;
    private static CombatEntityAPI[] bodyRef = new CombatEntityAPI[INITIAL_BODIES];
    private static float[] bodyX = new float[INITIAL_BODIES];
    private static float[] bodyY = new float[INITIAL_BODIES];
    private static float[] bodyBroad = new float[INITIAL_BODIES];
    private static int[] bodyClass = new int[INITIAL_BODIES];
    private static int[] bodyOwner = new int[INITIAL_BODIES];

    /** One candidate's outline: the original segments flattened, then posed in place. */
    private static float[] outline = new float[INITIAL_OUTLINE_FLOATS];
    private static final float[] chordPoints = new float[2 * ShotSweepLaw.CHORD_POINTS_MAX];
    private static final Vector2f arcPoint = new Vector2f();
    /** The far point of the bearing's re-test from the spawn point (reused: a birth allocates none). */
    private static final Vector2f farPoint = new Vector2f();
    /** How far down the declared bearing that far point lies, su: the fence's own distance. */
    private static final double BEARING_FAR_SU = 1000.0;

    private AdoptHopSweep() {
    }

    /**
     * Sweeps one adopted newborn's hop and records it. Never throws.
     *
     * @param newborn the projectile the engine just spawned, still at its spawn point S
     * @param weapon the firing mount (may be null: the track residual then does not read, and the
     *     birth counts far)
     * @param engine the engine whose bodies are swept (null = unswept)
     * @param adoptedRay {@code {muzzleX, muzzleY, bearingDeg, speed}} as declared: engine
     *     coordinates in su, degrees (either sign), su a second; client input, so each is tested
     *     HERE before any other use: the muzzle and the speed finite, the bearing inside
     *     {@link AdoptServeRegistry#declaredBearingInBound} (which also refuses a bearing that is
     *     not finite)
     * @return {@link #NO_WRITE}, {@link #REPOSE}, {@link #WITHHOLD} or {@link #KEEP_ENGINE}
     */
    public static int sweep(DamagingProjectileAPI newborn, WeaponAPI weapon, CombatEngineAPI engine,
            float[] adoptedRay) {
        if (adoptedRay == null || adoptedRay.length < 4 || !Float.isFinite(adoptedRay[0])
                || !Float.isFinite(adoptedRay[1]) || !AdoptServeRegistry.declaredBearingInBound(adoptedRay[2])
                || !Float.isFinite(adoptedRay[3])) {
            AdoptServeRegistry.recordHop(ShotSweepLaw.UNSWEPT, 0, -1L, 0L, Float.NaN, Float.NaN, 0f, 0, 0);
            return NO_WRITE;
        }
        float mx = adoptedRay[0];
        float my = adoptedRay[1];
        float sx = Float.NaN;
        float sy = Float.NaN;
        int verdict = ShotSweepLaw.UNSWEPT;
        int bodies = 0;
        float hop = Float.NaN;
        float residual = Float.NaN; // NaN = none taken: the hop did not measure
        int matchAge = 0;
        int windowAge = 0;
        long tick = 0L;
        long started = 0L;
        long nanos = -1L;
        boolean timing = false;
        try {
            Vector2f spawn = newborn.getLocation();
            if (spawn != null && Float.isFinite(spawn.x) && Float.isFinite(spawn.y)) {
                sx = spawn.x;
                sy = spawn.y;
                hop = (float) Math.hypot(mx - sx, my - sy);
                tick = AdoptServeRegistry.serveTick();
                residual = trackResidual(weapon, sx, sy, mx, my, adoptedRay[2], tick);
                matchAge = trackScratch[AdoptServeRegistry.HOP_TRACK_MATCH_AGE];
                windowAge = trackScratch[AdoptServeRegistry.HOP_TRACK_WINDOW_AGE];
                started = System.nanoTime();
                timing = true;
                verdict = walk(newborn, engine, sx, sy, mx, my, tick);
                nanos = System.nanoTime() - started;
                timing = false;
                bodies = bodyCount;
            }
        } catch (Throwable failure) {
            // Counted below as unswept (the verdict), and the list is dropped: a fill may have died half-way.
            verdict = ShotSweepLaw.UNSWEPT;
            listEngine = null;
            bodies = bodyCount;
            if (timing) {
                nanos = System.nanoTime() - started;
            }
        }
        // The track bound. The record call answers whether
        // this birth counted far (its residual passed the slack, or did not read), and a far birth
        // leaves one bounded row on that same answer. Under the gate setting a far hop is withheld
        // here, in this dispatch, exactly as a blocked sweep is; in shadow it is only counted.
        float slack = AdoptServeRegistry.hopTrackSlackSu();
        if (AdoptServeRegistry.recordHop(verdict, bodies, nanos, tick, hop, residual, slack, matchAge, windowAge)) {
            recordFar(newborn, weapon, adoptedRay[2], sx, sy, mx, my, hop, residual, slack, verdict, tick);
        }
        if (verdict == ShotSweepLaw.CLEAR
                && !ShotSweepLaw.trackWithholds(residual, slack, AdoptServeRegistry.hopTrackGateOn())) {
            return REPOSE;
        }
        // Every withhold cause lands here (a blocking body, a refused input, a throw above, a spawn
        // point that did not read, a far hop under the track gate): the withheld writes are earned
        // only by the bearing holding from S.
        if (bearingHoldsFrom(weapon, sx, sy, adoptedRay[2])) {
            return WITHHOLD;
        }
        AdoptServeRegistry.recordFacingKept();
        return KEEP_ENGINE;
    }

    /**
     * Does the declared bearing hold when flown from the
     * engine's spawn point S: the far point S + 1000 su along it, put to the weapon's own arc
     * test, reads finite and within the fence's tolerance. This is the fence's read (the same far
     * distance, the trigonometry in double, the same tolerance) moved from the declared muzzle to
     * S. The tolerance is a compile-time constant, so it is inlined here and the fire dispatch
     * loads no class for it.
     *
     * <p>False for a null weapon, an S that is not finite, an answer that is not finite and any
     * throw: the caller then writes nothing, the safe side (the engine's own birth stands), and
     * counts it. Never throws. Its try is its own, apart from the sweep's: a throw of this read
     * must not rewrite a completed sweep verdict to unswept, nor drop a good body list.
     *
     * @param sx the spawn point's x, su (NaN when it did not read)
     * @param sy the spawn point's y, su (NaN when it did not read)
     * @param bearingDeg the declared bearing, degrees, already inside the registry's bound
     */
    private static boolean bearingHoldsFrom(WeaponAPI weapon, float sx, float sy, float bearingDeg) {
        if (weapon == null || !Float.isFinite(sx) || !Float.isFinite(sy)) {
            return false;
        }
        try {
            double bearingRad = Math.toRadians(bearingDeg);
            farPoint.set(sx + (float) (BEARING_FAR_SU * Math.cos(bearingRad)),
                    sy + (float) (BEARING_FAR_SU * Math.sin(bearingRad)));
            float arcDist = weapon.distanceFromArc(farPoint);
            return Float.isFinite(arcDist) && arcDist <= PilotApplyState.ADOPT_ARC_TOL_DEG;
        } catch (Throwable failure) {
            // Counted by the caller: false is the facing-kept count.
            return false;
        }
    }

    /**
     * Is the newborn a ray: a non-missile the engine spawned as a beam-bodied shot (a segment
     * from a tail to a head, flown along its facing). One answer for this gate's ray pass and for
     * the emitter's tail re-lay and speed rule.
     */
    public static boolean isRay(DamagingProjectileAPI newborn) {
        if (newborn == null || newborn instanceof MissileAPI) {
            return false;
        }
        ProjectileSpawnType type = newborn.getSpawnType();
        return type == ProjectileSpawnType.BEAM || type == ProjectileSpawnType.BALLISTIC_AS_BEAM;
    }

    /** The implied ship centre, reused by every birth on the serve thread. */
    private static final float[] centreScratch = new float[2];
    /** The residual read's ages and echo ({@code AdoptServeRegistry.HOP_TRACK_*}), reused likewise. */
    private static final int[] trackScratch = new int[AdoptServeRegistry.HOP_TRACK_OUT_FIELDS];

    /**
     * The track residual r for this birth. The law turns S,
     * the mount's live location and angle, the declared bearing and muzzle and the ship's live
     * centre into the ship centre the declaration implies; the registry measures that against the
     * firing ship's recorded centre track over the window the declaration earned, and leaves the
     * ages in {@link #trackScratch} (zeroed first).
     *
     * <p>The law's refusal ({@link ShotSweepLaw#TRACK_UNSWEPT}) when a read is missing, a number
     * is refused or anything throws: the birth then counts far and, under the gate, is withheld.
     * Never throws. Its try is its own, apart from the sweep's, so a throw of this read never
     * costs the birth its sweep.
     *
     * @param sx the spawn point S, engine su (finite: the hop measured)
     * @param mx the declared muzzle M, engine su (finite: tested at the sweep's top)
     * @param bearingDeg the declared bearing, degrees, already inside its bound
     * @param tick the serve tick the birth belongs to (signed, as stamped)
     */
    private static float trackResidual(WeaponAPI weapon, float sx, float sy, float mx, float my,
            float bearingDeg, long tick) {
        try {
            Arrays.fill(trackScratch, 0);
            ShipAPI ship = weapon == null ? null : weapon.getShip();
            Vector2f mount = weapon == null ? null : weapon.getLocation();
            Vector2f centre = ship == null ? null : ship.getLocation();
            if (mount == null || centre == null || !ShotSweepLaw.impliedCentre(sx, sy, mount.x, mount.y,
                    weapon.getCurrAngle(), bearingDeg, mx, my, centre.x, centre.y, centreScratch)) {
                return ShotSweepLaw.TRACK_UNSWEPT;
            }
            return AdoptServeRegistry.hopTrackResidual(ship, centreScratch[0], centreScratch[1], centre.x,
                    centre.y, tick, trackScratch);
        } catch (Throwable failure) {
            // Counted: the refusal reads as far, so this birth is in the far count.
            return ShotSweepLaw.TRACK_UNSWEPT;
        }
    }

    /** The far row's fill, reused by every far birth on the serve thread (the capture allocates nothing). */
    private static final float[] farScratch = new float[AdoptServeRegistry.FAR_FIELDS];

    /**
     * One far birth's row for
     * {@link AdoptServeRegistry#recordFarHop}, so a hop past the track bound carries what explains
     * it and the bound can be re-shaped against recorded rows. It holds the hop, the slack it
     * passed and the residual with its ages (the matched point's, the declared tick's, the seat's
     * echo maximum, as {@link #trackResidual} left them; NaN for all three when the residual did not
     * read, and for a declaration posted with no tick), the ship's motion (b = |S - mount|, the
     * bearing against the mount's angle, the ship's speed and signed turn rate, a = |S - ship
     * centre|), the hop split along the ship's velocity and across it (both 0 below
     * 1 su/s), the firing ship's system state and effect level, its phase flag and time multiplier,
     * the ray flag and the sweep verdict. Runs only for a far hop, after the hop is recorded; a
     * read that is missing writes NaN in its field. Never throws: on a throw nothing is recorded,
     * and the sweep's verdict, return and body list are untouched (the far count still holds the
     * birth, so below the row cap far minus kept rows = captures that threw).
     *
     * @param bearingDeg the declared bearing, degrees, already inside its bound
     * @param sx the spawn point S, engine su (finite: the hop measured)
     * @param mx the declared muzzle M, engine su (finite: tested at the sweep's top)
     * @param hop |M - S|, su
     * @param residual the track residual r, su, past {@code slack}, or the law's refusal
     * @param slack the track slack in force, su, at least 0
     * @param verdict the sweep verdict ({@link ShotSweepLaw#CLEAR} ... {@link ShotSweepLaw#UNSWEPT})
     * @param tick the serve tick the birth belongs to (signed, as stamped)
     */
    private static void recordFar(DamagingProjectileAPI newborn, WeaponAPI weapon, float bearingDeg,
            float sx, float sy, float mx, float my, float hop, float residual, float slack, int verdict,
            long tick) {
        try {
            float[] f = farScratch;
            Arrays.fill(f, Float.NaN);
            f[AdoptServeRegistry.FAR_HOP] = hop;
            f[AdoptServeRegistry.FAR_REACH] = slack;
            f[AdoptServeRegistry.FAR_R] = residual;
            if (residual <= Float.MAX_VALUE) {
                f[AdoptServeRegistry.FAR_MATCH_AGE] = trackScratch[AdoptServeRegistry.HOP_TRACK_MATCH_AGE];
                int declaredAge = trackScratch[AdoptServeRegistry.HOP_TRACK_DECLARED_AGE];
                if (declaredAge != AdoptServeRegistry.HOP_TRACK_NO_AGE) {
                    f[AdoptServeRegistry.FAR_DECLARED_AGE] = declaredAge;
                }
                f[AdoptServeRegistry.FAR_ECHO_MAX] = trackScratch[AdoptServeRegistry.HOP_TRACK_ECHO_MAX];
            }
            ShipAPI ship = weapon == null ? null : weapon.getShip();
            Vector2f mount = weapon == null ? null : weapon.getLocation();
            if (mount != null) {
                f[AdoptServeRegistry.FAR_B] = (float) Math.hypot(sx - mount.x, sy - mount.y);
            }
            if (weapon != null) {
                f[AdoptServeRegistry.FAR_DELTA] = bearingDeg - weapon.getCurrAngle();
            }
            if (ship != null) {
                Vector2f vel = ship.getVelocity();
                if (vel != null) {
                    float v = (float) Math.hypot(vel.x, vel.y);
                    f[AdoptServeRegistry.FAR_V] = v;
                    if (v >= 1f) {
                        float ux = vel.x / v;
                        float uy = vel.y / v;
                        float dx = mx - sx;
                        float dy = my - sy;
                        f[AdoptServeRegistry.FAR_ALONG] = dx * ux + dy * uy;
                        f[AdoptServeRegistry.FAR_ACROSS] = dy * ux - dx * uy;
                    } else {
                        f[AdoptServeRegistry.FAR_ALONG] = 0f;
                        f[AdoptServeRegistry.FAR_ACROSS] = 0f;
                    }
                }
                f[AdoptServeRegistry.FAR_W] = ship.getAngularVelocity();
                Vector2f centre = ship.getLocation();
                if (centre != null) {
                    f[AdoptServeRegistry.FAR_A] = (float) Math.hypot(sx - centre.x, sy - centre.y);
                }
                ShipSystemAPI system = ship.getSystem();
                if (system == null) {
                    f[AdoptServeRegistry.FAR_SYS] = 0f;
                    f[AdoptServeRegistry.FAR_LEVEL] = 0f;
                } else {
                    f[AdoptServeRegistry.FAR_SYS] = systemCode(system.getState());
                    f[AdoptServeRegistry.FAR_LEVEL] = system.getEffectLevel();
                }
                f[AdoptServeRegistry.FAR_PHASED] = ship.isPhased() ? 1f : 0f;
                MutableShipStatsAPI stats = ship.getMutableStats();
                MutableStat timeMult = stats == null ? null : stats.getTimeMult();
                if (timeMult != null) {
                    f[AdoptServeRegistry.FAR_TMULT] = timeMult.getModifiedValue();
                }
            }
            f[AdoptServeRegistry.FAR_RAY] = isRay(newborn) ? 1f : 0f;
            f[AdoptServeRegistry.FAR_VERDICT] = verdict;
            AdoptServeRegistry.recordFarHop(tick, f);
        } catch (Throwable failure) {
            // Nothing recorded: the far count already holds this birth (counted there), the row is evidence only.
        }
    }

    /**
     * The system state as the far row codes it: 1 IDLE, 2 IN, 3 ACTIVE, 4 OUT, 5 COOLDOWN, 9 any
     * other or unread (0 = no system is the caller's). Compared by reference: no enum switch, no name.
     */
    private static float systemCode(ShipSystemAPI.SystemState state) {
        if (state == ShipSystemAPI.SystemState.IDLE) {
            return 1f;
        }
        if (state == ShipSystemAPI.SystemState.IN) {
            return 2f;
        }
        if (state == ShipSystemAPI.SystemState.ACTIVE) {
            return 3f;
        }
        if (state == ShipSystemAPI.SystemState.OUT) {
            return 4f;
        }
        if (state == ShipSystemAPI.SystemState.COOLDOWN) {
            return 5f;
        }
        return 9f;
    }

    /**
     * The walk over the tick's body list: the law's verdict of the first blocking body, else CLEAR.
     *
     * <p>The list's three-part key is tested here (one read
     * of the engine's clock per birth), and a ray is swept with a radius of 0.
     * WHY 0 for a ray: the engine reports a ray's collision radius as its whole length plus a
     * margin, while its own ray pass tests the ray's bare segment, so the reported radius would
     * withhold a hop that passes well clear of a body. Not the tail's length either: the hop moves
     * the HEAD from S to M. A body behind the head's line could not be hit from S either, and a
     * body the moved ray's segment overlaps is the engine's own next pass to find. This gate
     * guards one thing only: a body BETWEEN S and M.
     *
     */
    private static int walk(DamagingProjectileAPI newborn, CombatEngineAPI engine, float sx, float sy,
            float mx, float my, long tick) {
        if (engine == null) {
            return ShotSweepLaw.UNSWEPT;
        }
        int clockBits = Float.floatToRawIntBits(engine.getTotalElapsedTime(true));
        if (engine != listEngine || tick != listTick || clockBits != listClockBits) {
            fill(engine, tick, clockBits);
        }
        int newbornClass = classCode(newborn.getCollisionClass());
        int newbornSide = newborn.getOwner();
        boolean ray = isRay(newborn);
        float rN = ray ? 0f : newborn.getCollisionRadius();
        ShipAPI source = newborn.getSource();
        for (int i = 0; i < bodyCount; i++) {
            CombatEntityAPI body = bodyRef[i];
            int bodyClassCode = bodyClass[i];
            // The newborn itself may already be listed; a phased ship carries the NONE class.
            if (body == newborn || bodyClassCode == ShotSweepLaw.CLASS_NONE) {
                continue;
            }
            boolean friendly = ShotSweepLaw.friendly(newbornSide, bodyOwner[i]);
            // Asked without the exclusion first: SKIP is SKIP whatever the exclusion says, so the
            // live reads below are paid only for a body the table keeps or cannot class.
            if (ShotSweepLaw.pairGate(newbornClass, bodyClassCode, friendly, false) == ShotSweepLaw.GATE_SKIP) {
                continue;
            }
            if (body.isExpired()) {
                continue;
            }
            int gate = ShotSweepLaw.pairGate(newbornClass, bodyClassCode, friendly, excluded(ray, source, body));
            if (gate == ShotSweepLaw.GATE_SKIP) {
                continue;
            }
            if (gate != ShotSweepLaw.GATE_CANDIDATE) {
                return ShotSweepLaw.UNSWEPT;
            }
            int broad = ShotSweepLaw.verdict(sx, sy, mx, my, rN, false, bodyX[i], bodyY[i], bodyBroad[i], null, 0);
            if (broad == ShotSweepLaw.CLEAR) {
                continue;
            }
            if (broad == ShotSweepLaw.UNSWEPT) {
                return ShotSweepLaw.UNSWEPT;
            }
            int live = judgeLive(body, sx, sy, mx, my, rN);
            if (live != ShotSweepLaw.CLEAR) {
                return live;
            }
        }
        return ShotSweepLaw.CLEAR;
    }

    /**
     * The exclusion the law's pair gate takes, for the newborn's pass: a bolt or a missile =
     * kin(its source, the body) or kin(the body's source, the newborn); a ray = kin(the body, the
     * ray's source) or the body was launched by the ray's own source. The kin rule itself is the
     * law's; this method only reads the station parent and slot LIVE and names each object by a
     * per-pair handle, equal exactly when two references are the same object.
     */
    private static boolean excluded(boolean ray, ShipAPI source, CombatEntityAPI body) {
        ShipAPI bodyShip = body instanceof ShipAPI ? (ShipAPI) body : null;
        ShipAPI sourceParent = source == null ? null : source.getParentStation();
        ShipAPI bodyParent = bodyShip == null ? null : bodyShip.getParentStation();
        int hSource = handle(source, source, body, sourceParent, H_SOURCE);
        int hBody = handle(body, source, body, sourceParent, H_BODY);
        int hSourceParent = handle(sourceParent, source, body, sourceParent, H_SOURCE_PARENT);
        int hBodyParent = handle(bodyParent, source, body, sourceParent, H_BODY_PARENT);
        boolean sourceSlot = source != null && source.getStationSlot() != null;
        boolean bodySlot = bodyShip != null && bodyShip.getStationSlot() != null;
        ShipAPI bodySource = body instanceof DamagingProjectileAPI
                ? ((DamagingProjectileAPI) body).getSource() : null;
        int hBodySource = handle(bodySource, source, body, sourceParent, H_BODY_SOURCE);
        if (ray) {
            return ShotSweepLaw.kin(hBody, hBodyParent, bodySlot, bodyShip != null,
                            hSource, hSourceParent, sourceSlot, source != null)
                    || ShotSweepLaw.raySameSource(hSource, hBodySource);
        }
        if (ShotSweepLaw.kin(hSource, hSourceParent, sourceSlot, source != null,
                hBody, hBodyParent, bodySlot, bodyShip != null)) {
            return true;
        }
        if (bodySource == null) {
            return false;
        }
        int hBodySourceParent = handle(bodySource.getParentStation(), source, body, sourceParent,
                H_BODY_SOURCE_PARENT);
        return ShotSweepLaw.kin(hBodySource, hBodySourceParent, bodySource.getStationSlot() != null, true,
                H_NEWBORN, -1, false, false);
    }

    /**
     * A per-pair handle by identity: -1 for no object, the handle of the source, the body or the
     * source's parent when {@code o} IS that object, else {@code fresh}.
     */
    private static int handle(Object o, Object source, Object body, Object sourceParent, int fresh) {
        if (o == null) {
            return -1;
        }
        if (o == source) {
            return H_SOURCE;
        }
        if (o == body) {
            return H_BODY;
        }
        if (o == sourceParent) {
            return H_SOURCE_PARENT;
        }
        return fresh;
    }

    /**
     * One candidate past the broad phase, re-read live. A raised shield first: every point the
     * law names is put to the engine's own arc test through one reused vector, and any yes is
     * SHIELD. Else the body's own collision circle (a miss = CLEAR), then its outline when it has
     * one, read fresh and posed by the law at the live location and facing; a body with no
     * outline keeps the circle's answer.
     */
    private static int judgeLive(CombatEntityAPI body, float sx, float sy, float mx, float my, float rN) {
        Vector2f centre = body.getLocation();
        if (centre == null) {
            return ShotSweepLaw.UNSWEPT;
        }
        float cx = centre.x;
        float cy = centre.y;
        float radius = body.getCollisionRadius();
        boolean arcHit = false;
        ShieldAPI shield = body.getShield();
        if (shield != null && shield.isOn()) {
            Vector2f shieldCentre = shield.getLocation();
            if (shieldCentre == null) {
                return ShotSweepLaw.UNSWEPT;
            }
            int points = ShotSweepLaw.shieldChordPoints(sx, sy, mx, my, rN, shieldCentre.x, shieldCentre.y,
                    shield.getRadius(), shield.getFacing(), chordPoints);
            if (points == ShotSweepLaw.COUNT_UNSWEPT) {
                return ShotSweepLaw.UNSWEPT;
            }
            for (int p = 0; p < points && !arcHit; p++) {
                arcPoint.set(chordPoints[2 * p], chordPoints[2 * p + 1]);
                arcHit = shield.isWithinArc(arcPoint);
            }
        }
        int circle = ShotSweepLaw.verdict(sx, sy, mx, my, rN, arcHit, cx, cy, radius, null, 0);
        if (arcHit || circle == ShotSweepLaw.CLEAR || circle == ShotSweepLaw.UNSWEPT) {
            return circle;
        }
        BoundsAPI bounds = body.getExactBounds();
        List<BoundsAPI.SegmentAPI> original = bounds == null ? null : bounds.getOrigSegments();
        int segments = original == null ? 0 : original.size();
        if (segments == 0) {
            return circle;
        }
        flatten(original, segments);
        if (ShotSweepLaw.poseOutline(outline, segments, cx, cy, body.getFacing(), outline)
                == ShotSweepLaw.COUNT_UNSWEPT) {
            return ShotSweepLaw.UNSWEPT;
        }
        return ShotSweepLaw.verdict(sx, sy, mx, my, rN, false, cx, cy, radius, outline, segments);
    }

    /** Flattens the original outline ({@code x1, y1, x2, y2} a segment) into the reused array. */
    private static void flatten(List<BoundsAPI.SegmentAPI> original, int segments) {
        if (outline.length < segments * 4) {
            int capacity = outline.length;
            while (capacity < segments * 4) {
                capacity *= 2;
            }
            outline = new float[capacity];
        }
        if (original instanceof RandomAccess) {
            for (int i = 0; i < segments; i++) {
                put(i, original.get(i));
            }
            return;
        }
        int i = 0;
        for (BoundsAPI.SegmentAPI segment : original) {
            if (i == segments) {
                break;
            }
            put(i++, segment);
        }
        if (i < segments) {
            // A list shorter than its own size: leave the rest refused, never stale floats.
            Arrays.fill(outline, i * 4, segments * 4, Float.NaN);
        }
    }

    private static void put(int index, BoundsAPI.SegmentAPI segment) {
        Vector2f p1 = segment.getP1();
        Vector2f p2 = segment.getP2();
        int at = index * 4;
        outline[at] = p1.x;
        outline[at + 1] = p1.y;
        outline[at + 2] = p2.x;
        outline[at + 3] = p2.y;
    }

    /**
     * Fills the body list for one key (the engine, the serve stamp, the engine's clock bits as the
     * caller just read them); the list is usable only once this returns.
     */
    private static void fill(CombatEngineAPI engine, long tick, int clockBits) {
        listEngine = null;
        bodyCount = 0;
        float elapsed = engine.getElapsedInLastFrame();
        // A frame time that is negative or not a number poisons every listed radius: the law then
        // refuses each candidate, which withholds (never a shrunken circle).
        float frame = elapsed >= 0f ? elapsed : Float.NaN;
        add(engine.getShips(), frame);
        add(engine.getMissiles(), frame);
        add(engine.getAsteroids(), frame);
        if (bodyCount < bodyHigh) {
            Arrays.fill(bodyRef, bodyCount, bodyHigh, null);
        }
        bodyHigh = bodyCount;
        listEngine = engine;
        listTick = tick;
        listClockBits = clockBits;
    }

    private static void add(List<? extends CombatEntityAPI> bodies, float frame) {
        if (bodies == null) {
            return;
        }
        if (bodies instanceof RandomAccess) {
            for (int i = 0, n = bodies.size(); i < n; i++) {
                add(bodies.get(i), frame);
            }
            return;
        }
        for (CombatEntityAPI body : bodies) {
            add(body, frame);
        }
    }

    /**
     * Lists one body: its centre, class and side as of now, and the broad circle = its collision
     * radius, widened to a carried shield's reach (the shield's centre offset plus its radius,
     * raised or not: it can come up inside the tick), plus one frame of its own motion. A missing
     * or non-finite read leaves a NaN the law refuses, so such a body withholds instead of hiding.
     */
    private static void add(CombatEntityAPI body, float frame) {
        if (body == null) {
            return;
        }
        if (bodyCount == bodyRef.length) {
            grow();
        }
        Vector2f centre = body.getLocation();
        float x = centre == null ? Float.NaN : centre.x;
        float y = centre == null ? Float.NaN : centre.y;
        float broad = body.getCollisionRadius();
        ShieldAPI shield = body.getShield();
        if (shield != null) {
            Vector2f shieldCentre = shield.getLocation();
            float shieldReach = shieldCentre == null ? Float.NaN
                    : (float) Math.hypot(shieldCentre.x - x, shieldCentre.y - y) + shield.getRadius();
            if (!(shieldReach <= broad)) {
                broad = shieldReach;
            }
        }
        Vector2f velocity = body.getVelocity();
        broad += velocity == null ? Float.NaN : (float) Math.hypot(velocity.x, velocity.y) * frame;
        int at = bodyCount++;
        if (bodyCount > bodyHigh) {
            bodyHigh = bodyCount;
        }
        bodyRef[at] = body;
        bodyX[at] = x;
        bodyY[at] = y;
        bodyBroad[at] = broad;
        bodyClass[at] = classCode(body.getCollisionClass());
        bodyOwner[at] = body.getOwner();
    }

    private static void grow() {
        int capacity = bodyRef.length * 2;
        bodyRef = Arrays.copyOf(bodyRef, capacity);
        bodyX = Arrays.copyOf(bodyX, capacity);
        bodyY = Arrays.copyOf(bodyY, capacity);
        bodyBroad = Arrays.copyOf(bodyBroad, capacity);
        bodyClass = Arrays.copyOf(bodyClass, capacity);
        bodyOwner = Arrays.copyOf(bodyOwner, capacity);
    }

    /** The law's code of an API collision class (null = the law's unknown, which fails closed). */
    private static int classCode(CollisionClass collisionClass) {
        if (collisionClass == null) {
            return ShotSweepLaw.CLASS_UNKNOWN;
        }
        int[] codes = classCodes;
        if (codes == null) {
            CollisionClass[] all = CollisionClass.values();
            codes = new int[all.length];
            for (CollisionClass each : all) {
                codes[each.ordinal()] = ShotSweepLaw.classCode(each.name());
            }
            classCodes = codes;
        }
        return codes[collisionClass.ordinal()];
    }
}
