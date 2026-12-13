package cc.starsector.server.fire;

import cc.starsector.server.runtime.FireBirthSink;
import cc.starsector.server.runtime.LaunchFacingLaw;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.OnFireEffectPlugin;
import com.fs.starfarer.api.combat.WeaponAPI;
import java.lang.reflect.Method;
import java.util.List;
import org.lwjgl.util.vector.Vector2f;

/**
 * The confessing gun: the PRODUCT {@code OnFireEffectPlugin} the boot-time
 * {@code OnFireAttachSweep} installs by NAME onto projectile specs — the engine's own fire push
 * (it dispatches headless [observed]) confessing every
 * discharge birth into the static {@link FireBirthSink} for the shadow agreement fold against
 * the poll-and-guess detector. The engine resolves the name through ScriptStore at weapon
 * construction ({@code Class.forName} on the janino loader
 * whose parent delegation reaches the app classpath, so these statics ARE the sink's) and builds
 * one instance per weapon: hence the public no-arg ctor and the per-instance delegate below.
 *
 * <p>{@code mountIndex} is reproduced emitter-side as
 * {@code weapon.getShip().getAllWeapons().indexOf(weapon)} — the SAME raw positional ordinal the
 * mount-view walk assigns ({@code EngineCombatBinding} local {@code mountIndex++} over the
 * identical list; identity equals), −1 on any null.
 *
 * <p>Wrap lane: a wrapper built from a spec whose vanilla plugin the sweep recorded lazily
 * resolves ONE fresh original instance for itself ({@link FireBirthSink#newDelegateOrNull} —
 * fresh-per-wrapper preserves the engine's per-weapon instance semantics) and chain-calls it
 * after recording. The engine dispatch has no guard, so this class NEVER throws: the whole body
 * is caught to {@link FireBirthSink#cbError()}, the chained call separately to
 * {@link FireBirthSink#delegError()} (a delegate's own throw is its failure, not ours — and it
 * must not crash the serve).
 *
 * <p>Birth kinematics: the projectile's velocity is its FINAL flight velocity
 * before the engine dispatches onFire (the factory composes shooter-vel + û(facing)·moveSpeed
 * and the ctor sets it strictly before the onFire dispatch [observed]) — so
 * {@code flightBearingDeg} read here is the exact per-shot line including spread jitter, the
 * value the detector's v3 fresh-spawn read approximates one tick later.
 *
 * <p>Composed fallback: {@code BALLISTIC_AS_BEAM} births are {@code MovingRay}s
 * whose ENTITY velocity is never set — the ray advances via its extender, which the engine
 * seeds with the shooter's velocity (the projectile factory's ray branch → {@code MovingRay}
 * ctor → extender ctor takes {@code ship.getVelocity()}), so the engine's own flight line for
 * this class IS {@code shooterVel + projectileSpeed·û(mount ray)}. When the velocity read is
 * degenerate this composes that line (mirror of
 * {@code GameplayEdgeEventDetector.composeFlightBearingDeg}; tick-exact — the dispatch is
 * synchronous inside the fire call) instead of serving {@code NaN},
 * which the client rebase answered with a raw-ray fallback that dropped the velocity term
 * (~19° at fast strafe — the nospread regression). {@code NaN} only when
 * composition fails too; never a faked bearing. Missile births normally take
 * the direct-velocity branch (the factory-set velocity IS the launch line);
 * if a missile birth ever falls to the composed branch, its
 * {@code getProjectileSpeed()} term is the spec's MAX-not-launch speed — the threaded weaponId
 * lets the sink print its one-shot per-weapon degrade receipt.
 *
 * <p>Facing composition (the symptom "the victim's client hits, the shooter's
 * misses"): the mount-ray composition above carries NO per-shot spread draw, so a
 * ray-class weapon's bolts reached every victim collimated (three constant bearings behind 324
 * discharges) while the shooter's own engine scattered them. The zero-velocity ray's
 * {@code getFacing()} IS the jittered spawn angle on the birth tick (the factory lays the
 * from→to segment along it; the extender flies that segment's direction plus the shooter
 * velocity), so the degenerate-velocity branch now composes with the FACING first
 * ({@link FireBirthSink.BearingTier#FACING}) and falls to the mount ray only when the facing is
 * unreadable — zero added latency, never a next-tick position read. A
 * MISSILE's birth facing ALSO rides {@code aimFacingDeg} ({@link LaunchFacingLaw}); every other
 * discharge keeps the mount angle there.
 */
public final class CcOnFireEmitter implements OnFireEffectPlugin {

    /** The engine-less probe:
     *  {@code getEngineLocations()} is public on the concrete Missile class but not on
     *  {@code MissileAPI}, so it resolves reflectively ONCE from the first missile seen (the
     *  client MissilePoseLane F6 idiom; this unit runs server-side — no classloader-B deny).
     *  Empty list = free-fall bomb (pose-lane-owned); any throw = not-bomb (fail toward NOT
     *  demoting — held is never wrongly forced). Engine dispatch is single-threaded (serve
     *  thread), so plain statics suffice. */
    private static Method engineLocations;
    private static boolean engineLocationsUnresolvable;

    private boolean delegateResolved;
    private OnFireEffectPlugin delegate;

    /** The widest per-shot draw any vanilla spread reaches is well under this; a
     *  birth facing further off the mount ray is a degenerate segment read, not a draw. */
    private static final float FACING_SANITY_BAND_DEG = 60f;

    /**
     * How close the facing read back after an adopt write must sit to the declared bearing to
     * count as that written bearing.
     * WHY: the sanity band above guards a facing nobody wrote (a zero-length segment reads 0
     * degrees). Where the adopt write ran, the newborn's facing IS the declared bearing the
     * engine then flies: bounded, and arc-tested by the fence from the declared muzzle and, when
     * the move was withheld, by the hop gate from the engine's spawn point. A ray gets no
     * velocity write, so without the bypass a declared bearing more than 60 degrees off the live
     * mount angle would put the MOUNT ray on the birth record. Where the gate let nothing be
     * written there is no written bearing, and the band judges the birth as an organic one.
     * The read-back match (not a bare "we wrote it" flag) keeps the band in force if the engine
     * did not take the write.
     */
    private static final float ADOPT_FACING_MATCH_DEG = 0.5f;

    /** Signed smallest angular difference a−b in degrees, in [-180, 180). */
    private static float angDiffDeg(float a, float b) {
        float d = (a - b) % 360f;
        if (d < -180f) {
            d += 360f;
        }
        if (d >= 180f) {
            d -= 360f;
        }
        return d;
    }

    private static boolean engineLess(MissileAPI missile) {
        try {
            if (engineLocations == null) {
                if (engineLocationsUnresolvable) {
                    return false;
                }
                engineLocations = missile.getClass().getMethod("getEngineLocations");
            }
            Object raw = engineLocations.invoke(missile);
            return raw instanceof List<?> slots && slots.isEmpty();
        } catch (Throwable t) {
            engineLocationsUnresolvable = engineLocations == null;
            return false;
        }
    }

    public CcOnFireEmitter() {
        FireBirthSink.instanceBuilt();
    }

    @Override
    public void onFire(DamagingProjectileAPI projectile, WeaponAPI weapon, CombatEngineAPI engine) {
        try {
            Object ship = weapon == null ? null : weapon.getShip();
            int mountIndex = -1;
            if (ship != null) {
                List<WeaponAPI> allWeapons = weapon.getShip().getAllWeapons();
                if (allWeapons != null) {
                    mountIndex = allWeapons.indexOf(weapon);
                }
            }
            // adopt-serve re-pose: if the serve loop force-fired this mount to
            // serve a client-declared ray (AdoptServeRegistry posted same-tick, ship IDENTITY +
            // mount key), pose the newborn onto that ray BEFORE every capture below —
            // typed in-place sets (the client idiom), so the birth record and GPEE
            // muzzle-truth are captured from the pose as written here, for free. No entry =
            // organic birth, untouched.
            float[] adoptedRay = cc.starsector.server.runtime.AdoptServeRegistry.consume(
                    ship, mountIndex);
            float adoptWrittenDeg = Float.NaN; // the bearing adoptPose wrote; NaN = no adopt write
            if (adoptedRay != null && projectile != null) {
                // The hop from the engine's spawn point to the
                // declared muzzle is swept BEFORE any write. A clear hop writes everything. A crossing
                // withholds the location write only (the bearing, a ray's tail and the speed are still
                // written), and only when the bearing also holds from the spawn point. The gate's two
                // other answers write NOTHING, so the newborn stays the engine's own birth: a
                // declaration that is not finite or whose bearing is out of bound, and a withheld hop
                // whose bearing fails from the spawn point. adoptWrittenDeg then stays NaN and the
                // sanity band below judges the birth record as for an organic birth. The sweep catches
                // its own throws, so it never reaches the outer catch below, which would also drop the
                // birth record.
                int hop = AdoptHopSweep.sweep(projectile, weapon, engine, adoptedRay);
                if (hop == AdoptHopSweep.REPOSE || hop == AdoptHopSweep.WITHHOLD) {
                    adoptPose(projectile, weapon, adoptedRay, hop == AdoptHopSweep.REPOSE);
                    adoptWrittenDeg = adoptedRay[2];
                }
            }
            // A MISSILE's aimFacingDeg = its birth facing
            // (vanilla's launch angle, barrel offset included; read AFTER the adopt re-pose above,
            // which IS the born facing) through the one LaunchFacingLaw the poll path shares;
            // every other discharge keeps the mount angle. A missile whose facing is unreadable
            // falls back to the mount, COUNTED (onfire_aim_fallback on the round line).
            float mountDeg = weapon == null ? Float.NaN : weapon.getCurrAngle();
            boolean isMissile = projectile instanceof MissileAPI;
            float projFacing = projectile == null ? Float.NaN : projectile.getFacing();
            float aimFacingDeg = LaunchFacingLaw.pick(isMissile, projFacing, mountDeg);
            if (LaunchFacingLaw.fallback(isMissile, projFacing)) {
                FireBirthSink.aimFallback(weapon == null ? null : weapon.getId());
            } else if (isMissile) {
                FireBirthSink.aimFacing();
            }
            float flightBearingDeg = Float.NaN;
            // GPEE v6: |v0| rides the SAME branch its bearing came from —
            // measured hypot on the direct read, composed magnitude on the fallback; NaN
            // only when both fail (honest absence, never a faked value).
            float birthSpeed = Float.NaN;
            // Which branch the bearing rode — threaded into the birth
            // record so the watch log can split direct (jittered) vs composed (mount-ray)
            // per mount/weapon; the run-level birthComposed() counter stays as is.
            FireBirthSink.BearingTier tier = FireBirthSink.BearingTier.DIRECT;
            Vector2f velocity = projectile == null ? null : projectile.getVelocity();
            if (velocity != null && Float.isFinite(velocity.x) && Float.isFinite(velocity.y)
                    && (velocity.x != 0f || velocity.y != 0f)) {
                float bearing = (float) Math.toDegrees(Math.atan2(velocity.y, velocity.x));
                flightBearingDeg = bearing < 0f ? bearing + 360f : bearing;
                birthSpeed = (float) Math.hypot(velocity.x, velocity.y);
            } else if (weapon != null && weapon.getShip() != null) {
                Vector2f shipVel = weapon.getShip().getVelocity();
                float speed = weapon.getProjectileSpeed();
                // The per-shot JITTERED angle, read on the BIRTH tick (zero
                // added latency). A zero-velocity ray's getFacing() is the from→to
                // segment the factory laid down along the jittered spawn angle (to = from +
                // û(angle)·width/2; getFacing = atan2(to − from)),
                // and its extender then flies exactly
                // û(facing)·moveSpeed + shipVel — so the composition
                // below with the FACING is this bolt's own engine flight line, spread included;
                // the mount ray stays the fallback only (measured: 57 distinct
                // track bearings behind 3 carried constants). Sanity band: a facing
                // more than FACING_SANITY_BAND_DEG off the mount ray is a degenerate read (a
                // zero-length segment reads 0°), never a spread draw — fall back, never fake.
                float facingDeg = projFacing;
                boolean adoptedFacing = Float.isFinite(adoptWrittenDeg) && Float.isFinite(facingDeg)
                        && Math.abs(angDiffDeg(facingDeg, adoptWrittenDeg)) <= ADOPT_FACING_MATCH_DEG;
                boolean facingUsable = Float.isFinite(facingDeg) && Float.isFinite(mountDeg)
                        && (adoptedFacing
                        || Math.abs(angDiffDeg(facingDeg, mountDeg)) <= FACING_SANITY_BAND_DEG);
                float rayDeg = facingUsable ? facingDeg : mountDeg;
                if (shipVel != null && Float.isFinite(shipVel.x) && Float.isFinite(shipVel.y)
                        && Float.isFinite(rayDeg) && Float.isFinite(speed) && speed > 0f) {
                    double rayRad = Math.toRadians(rayDeg);
                    double vx = shipVel.x + speed * Math.cos(rayRad);
                    double vy = shipVel.y + speed * Math.sin(rayRad);
                    if (vx != 0.0 || vy != 0.0) {
                        float bearing = (float) Math.toDegrees(Math.atan2(vy, vx));
                        flightBearingDeg = bearing < 0f ? bearing + 360f : bearing;
                        birthSpeed = (float) Math.hypot(vx, vy);
                        if (facingUsable) {
                            tier = FireBirthSink.BearingTier.FACING;
                            FireBirthSink.birthFacing(weapon.getId());
                        } else {
                            tier = FireBirthSink.BearingTier.COMPOSED;
                            FireBirthSink.birthComposed(weapon.getId());
                        }
                    }
                }
            }
            // GPEE v8: the birth POSITION beside the birth
            // velocity — projectile.getLocation() is the engine's true spawn point, set
            // before the onFire dispatch like the velocity [observed]. Pair
            // law: both finite or both NaN — never a half-captured point.
            float muzzleX = Float.NaN;
            float muzzleY = Float.NaN;
            Vector2f location = projectile == null ? null : projectile.getLocation();
            if (location != null && Float.isFinite(location.x) && Float.isFinite(location.y)) {
                muzzleX = location.x;
                muzzleY = location.y;
            }
            FireBirthSink.record(ship, mountIndex, weapon == null ? null : weapon.getId(),
                    aimFacingDeg, flightBearingDeg, birthSpeed, muzzleX, muzzleY, tier);
            // Pose-lane-OWNED ordnance — guided or
            // flare by FACTORY AI (read at birth, before any AI replace could flip it; the
            // MissilePoseLane classification law) or engine-less free-fall bomb — confessed so
            // the serve loop demotes routed class-S mounts to held (declared serve gains
            // ~nothing for ordnance the pose lanes fly).
            if (projectile instanceof MissileAPI missile
                    && (missile.isGuided() || missile.isFlare() || engineLess(missile))) {
                FireBirthSink.recordPoseOwned(ship, mountIndex);
            }
            if (!delegateResolved) {
                delegateResolved = true;
                Object projSpec = weapon == null || weapon.getSpec() == null
                        ? null : weapon.getSpec().getProjectileSpec();
                Object resolved = projSpec == null ? null : FireBirthSink.newDelegateOrNull(projSpec);
                if (resolved instanceof OnFireEffectPlugin plugin) {
                    delegate = plugin;
                }
            }
            if (delegate != null) {
                try {
                    delegate.onFire(projectile, weapon, engine);
                } catch (Throwable delegateFailure) {
                    FireBirthSink.delegError();
                }
            }
        } catch (Throwable t) {
            FireBirthSink.cbError();
        }
    }

    /**
     * The adopted newborn's writes, every read ahead of every
     * write: the location (only when the hop swept clear), the facing, a ray's tail, the speed.
     * Called only for a hop the gate answered clear, or withheld with the bearing holding from the
     * engine's spawn point; on the gate's two other answers none of this runs and the newborn
     * stays the engine's own birth.
     *
     * <p>The adopted ray is the SHIP-frame launch ray: facing = the fired bearing (vanilla: facing
     * never inherits ship velocity), velocity = the server ship's velocity now + a launch speed
     * along that bearing.
     *
     * <p>WHY the tail: a ray's body is the segment from its tail to its location, so moving the
     * location alone would stretch that body across the whole hop, and turning the facing alone
     * would leave the body on the old line. The tail is re-laid at the length the engine spawned
     * it with, straight behind the head along the declared bearing, on both paths (the head is
     * the declared muzzle when re-posed, the engine's spawn point when withheld).
     *
     * <p>WHY the speed rule: the declared speed is client input and a bolt's reach scales with its
     * speed (its life is a time), so the declared speed is never written. A bolt flies the speed
     * the engine spawned it with in the firing ship's frame, or the gun's own projectile speed
     * when that read is zero or not finite; a missile keeps its own launch speed and is left as
     * the engine set it when that reads zero or not finite; a ray gets no velocity write at all.
     * A written speed more than 1 su/s off the declared one is counted
     * ({@code adopt_speed_clamped}).
     *
     * @param ray {@code {muzzleX, muzzleY, bearingDeg, speed}}: the hop gate already tested the
     *     muzzle and the speed finite and the bearing inside the registry's bound
     * @param repose true = the hop swept clear and the location is written; false = withheld,
     *     the bearing re-tested by the gate from the engine's spawn point
     */
    private static void adoptPose(DamagingProjectileAPI projectile, WeaponAPI weapon, float[] ray,
            boolean repose) {
        boolean isRay = AdoptHopSweep.isRay(projectile);
        Vector2f head = projectile.getLocation();
        Vector2f tail = isRay ? projectile.getTailEnd() : null;
        float tailLength = head == null || tail == null ? Float.NaN
                : (float) Math.hypot(tail.x - head.x, tail.y - head.y);
        float shipVx = 0f;
        float shipVy = 0f;
        Vector2f shipVel = weapon == null || weapon.getShip() == null ? null : weapon.getShip().getVelocity();
        if (shipVel != null && Float.isFinite(shipVel.x) && Float.isFinite(shipVel.y)) {
            shipVx = shipVel.x;
            shipVy = shipVel.y;
        }
        Vector2f velocity = projectile.getVelocity();
        float spawnSpeed = velocity == null ? Float.NaN
                : (float) Math.hypot(velocity.x - shipVx, velocity.y - shipVy);
        if (repose && head != null) {
            head.set(ray[0], ray[1]);
        }
        projectile.setFacing(ray[2]);
        double bearingRad = Math.toRadians(ray[2]);
        if (Float.isFinite(tailLength) && Float.isFinite(head.x) && Float.isFinite(head.y)) {
            tail.set(head.x - (float) (tailLength * Math.cos(bearingRad)),
                    head.y - (float) (tailLength * Math.sin(bearingRad)));
        }
        if (isRay || velocity == null) {
            return;
        }
        float speed = spawnSpeed;
        if (!Float.isFinite(spawnSpeed) || spawnSpeed == 0f) {
            if (projectile instanceof MissileAPI || weapon == null) {
                return;
            }
            speed = weapon.getProjectileSpeed();
            if (!Float.isFinite(speed)) {
                return;
            }
        }
        velocity.set(shipVx + (float) (speed * Math.cos(bearingRad)),
                shipVy + (float) (speed * Math.sin(bearingRad)));
        if (Math.abs(ray[3] - speed) > 1f) {
            cc.starsector.server.runtime.AdoptServeRegistry.recordSpeedClamped();
        }
    }
}
