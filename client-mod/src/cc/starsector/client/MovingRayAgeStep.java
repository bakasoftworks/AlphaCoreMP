package cc.starsector.client;

import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.combat.entities.MovingRay;
import java.util.function.Function;

/**
 * A late ray's age step over the engine's OWN ray: the one class that names the
 * engine's ray type, so {@link OwnStreamRoundLaw} keeps naming none.
 *
 * <p>WHY the ray's own {@code advance} and no kit write: a ray's place is two ends plus a range clock the engine keeps
 * to itself. The ray's own step seeds that clock with the ray's length when it is still zero and adds {@code dt x}
 * the spec speed to it, pulls the from end along the ray once the body is past the engine's own length cap, moves the
 * from end by {@code dt x} the spawn's inherited velocity on EVERY advance (under that cap too), moves the head unless
 * the ray already dealt, starts the fade once the clock reaches the range, and ages elapsed. A kit write of one end
 * leaves the clock and the other end behind, so here the kit writes neither end and no clock.
 *
 * <p>THE REACH is a compiled reference to the engine class (a cast): no reflective lookup, no by-name lookup and no
 * handle. A body that is not the engine's ray, or a JVM that holds no engine classes, is NO REACH: the ray stays
 * unaged, the caller counts it, it is announced once ({@link #NO_REACH_SEAM}), and no other age path stands in.
 *
 * <p>VALUE DOMAINS: labels are a signed {@code long} ({@code <= 0} = none) and one call never takes more than
 * {@link OwnAutofireStreamLaw#AGE_CAP_LABELS} steps; {@code tps} is the served tick rate ({@code <= 0} = no age); the
 * range is the round's own weapon range as the kit reads it, su (NaN, non-positive or infinite = no age).
 */
final class MovingRayAgeStep implements OwnStreamRoundLaw.RayStep {

    /** The announce seam of a late ray with no reach, or whose age threw: said once a boot. */
    static final String NO_REACH_SEAM = "ray-age-no-reach";

    /**
     * ROW SEAM — the selftest rows ONLY; {@code null} in production (no product code writes it): maps a body to the
     * step {@link #age} drives, in place of the engine cast in {@link #of}. WHY: the game-free rows run with no engine
     * classes, so no body there is the engine's ray and the two age sites could show a row nothing but "no reach";
     * through this a row hands them a counting step and reads its calls. A plain {@link Function}: no reflection in
     * the mod jar. A row sets it and clears it in a {@code finally}. Delete trigger: the age sites' rows run on the
     * engine's own ray.
     */
    static volatile Function<DamagingProjectileAPI, OwnStreamRoundLaw.RayStep> stepForRows;

    /**
     * The announce details this class built this boot, {@code 0..1}: THE
     * ONCE-GUARD, read BEFORE a detail is built, so a late ray that misses after the first builds no text at all (the
     * announce sink would drop it anyway). Frame thread only, as {@link #age} is. The rows read it
     * ({@link #announceDetailsBuilt}) and zero it ({@link #resetAnnounceForRows}).
     */
    private static int announceDetails;

    /** Late-ray ages that threw, both age sites, {@code >= 0}; frame thread only. */
    private static long ageThrows;

    /** The late-ray ages that threw this boot, at either age site ({@code >= 0}). */
    static long ageThrowCount() {
        return ageThrows;
    }

    /** The announce details built this boot: {@code 0} or {@code 1} while the once-guard holds. */
    static int announceDetailsBuilt() {
        return announceDetails;
    }

    /** ROW SEAM — the selftest rows ONLY (no product code calls it): re-opens the once-guard, so a row can watch one
     *  detail built and the next miss build none, whatever row spent the guard first. */
    static void resetAnnounceForRows() {
        announceDetails = 0;
    }

    /** The one body twice: as the public API type for the fade and head reads, as the engine's ray for its step. */
    private final DamagingProjectileAPI body;
    private final MovingRay ray;

    private MovingRayAgeStep(DamagingProjectileAPI body, MovingRay ray) {
        this.body = body;
        this.ray = ray;
    }

    /**
     * The step over {@code p}, or null = NO REACH (the body is not the engine's ray). With the row seam set: the
     * seam's answer, whole. In a JVM that holds no engine classes the type test itself throws; {@link #age} reads
     * that throw as no reach.
     */
    static OwnStreamRoundLaw.RayStep of(DamagingProjectileAPI p) {
        Function<DamagingProjectileAPI, OwnStreamRoundLaw.RayStep> rows = stepForRows;
        if (rows != null) {
            return rows.apply(p);
        }
        return p instanceof MovingRay ? new MovingRayAgeStep(p, (MovingRay) p) : null;
    }

    /**
     * Ages the late ray {@code p}: the range read off its own weapon, the reach ({@link #of}) and the law
     * ({@link OwnStreamRoundLaw#ageRay}), under one catch. Nothing escapes: no reach and any throw are announced once
     * ({@link #NO_REACH_SEAM}, a class name and a count only; the detail is built only for that one announce), a throw
     * part-way keeps the steps already taken, and every throw is counted ({@link #ageThrowCount}).
     *
     * @param labels the labels of age to apply; {@code <= 0} = none
     * @param tps    the served tick rate
     * @return the steps the ray took, {@code 0..AGE_CAP_LABELS}: the labels the caller books; 0 = unaged, which the
     *         caller counts
     */
    static long age(DamagingProjectileAPI p, long labels, int tps) {
        if (p == null || labels <= 0L) {
            return 0L;
        }
        Throwable[] threw = new Throwable[1];
        boolean reached = false;
        long steps = 0L;
        try {
            WeaponAPI gun = p.getWeapon();
            float rangeU = gun == null ? Float.NaN : gun.getRange();
            OwnStreamRoundLaw.RayStep step = of(p);
            reached = step != null;
            steps = OwnStreamRoundLaw.ageRay(step, labels, tps, rangeU, threw);
        } catch (Throwable t) {
            threw[0] = t;
        }
        // Every throw counted; the once-guard read BEFORE any detail is built
        if (threw[0] != null) {
            ageThrows++;
        }
        if ((threw[0] != null || !reached) && announceDetails == 0) {
            announceDetails++;
            if (threw[0] != null) {
                FallbackAnnounce.announceOnce(NO_REACH_SEAM, "a late ray's age threw "
                        + threw[0].getClass().getSimpleName() + " after " + steps + " step(s): the ray keeps the steps"
                        + " it took");
            } else {
                FallbackAnnounce.announceOnce(NO_REACH_SEAM, "a late ray's body is not the engine's ray ("
                        + p.getClass().getSimpleName() + "): left unaged");
            }
        }
        return steps;
    }

    @Override
    public boolean fading() {
        return body.isFading() || body.didDamage();
    }

    @Override
    public float headX() {
        return body.getLocation().x;
    }

    @Override
    public float headY() {
        return body.getLocation().y;
    }

    @Override
    public void advance(float dtSec) {
        ray.advance(dtSec);
    }
}
