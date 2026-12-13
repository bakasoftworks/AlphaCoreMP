package cc.starsector.server.runtime;

import java.util.Arrays;

/**
 * The pure judge of one adopted shot's hop.
 *
 * <p>WHY: an adopted newborn is moved from the point the engine spawned it at (S) to the muzzle
 * the firing client declared (M), and the engine never tests the line between the two. A declared
 * muzzle could therefore start a shot past a screening hull or inside a raised shield. For one
 * hop S to M against one body this law answers what the engine's own collision pass would have
 * been asked had the shot flown that line: can the pair collide at all (the class table, the
 * side relation, station kin), which points of the hop must be put to the engine's shield-arc
 * test, does the hop cross the body's hull outline or end inside it, and how far the ship centre
 * a declared muzzle implies lies from the firing ship's recorded track (the track bound, which
 * withholds only under its gate). The older scalar reach bound stays as a static no serve path
 * asks.
 *
 * <p>Shape: game-jar-free and thread-free. Plain floats, ints, booleans and caller-supplied
 * {@code float[]} only; pure statics over constant data; no allocation on any call. Angles are
 * degrees, 0 = +x, counter-clockwise; distances are su; a side is the engine's int (0 / 1 the
 * sides, 100 a hulk); a body handle is an int the caller assigns per walk, at least 0, with
 * -1 = none.
 *
 * <p>FAIL CLOSED: every float input must lie within {@link #MAX_ABS_SU} (a radius also at least
 * 0), which refuses NaN and both infinities and keeps every float intermediate (squares,
 * determinants, the circle quadratic's discriminant) far from overflow. Every comparison against
 * NaN is false, so an unchecked NaN would read "no crossing"; a refused input instead answers
 * {@link #UNSWEPT}, {@link #COUNT_UNSWEPT}, {@link #REACH_UNSWEPT} or {@link #TRACK_UNSWEPT},
 * never a clear verdict, a usable point count or a passing residual. An unknown class name answers {@link #GATE_UNSWEPT}.
 *
 * <p>NOT PORTED: the engine's ghost flag, its pierce flag and its inside-bounds-collision switch
 * are not on the public API. Each omission only makes this law withhold where the engine would
 * not have hit: the cost is the shot's declared origin, never a hole. An expired body is the
 * caller's read; a phased ship carries the NONE class, which has no table row.
 *
 * <p>Provenance: the engine's collision pass, its pair key, its outline class and its segment
 * utility, each port cited where it sits.
 *
 * Pinned by the game-free {@code ShotSweepLawRows} leg.
 */
public final class ShotSweepLaw {

    /** Verdict: the hop neither touches the body nor ends inside it. */
    public static final int CLEAR = 0;
    /** Verdict: a point of the hop lies under the body's raised shield arc (the caller's engine answer). */
    public static final int SHIELD = 1;
    /** Verdict: the hop crosses the hull outline (or, for a body without one, its collision circle's rim). */
    public static final int HULL = 2;
    /** Verdict: the hop crosses nothing but its end M lies inside the hull. */
    public static final int INSIDE = 3;
    /** Verdict: an input was refused, so the hop was not judged. The caller withholds and counts it. */
    public static final int UNSWEPT = 4;

    /** Gate: the engine would never pair the two, so the body is not judged. */
    public static final int GATE_SKIP = 0;
    /** Gate: the engine's pass would test the pair, so the body is judged. */
    public static final int GATE_CANDIDATE = 1;
    /** Gate: a class code this law does not know. The caller treats the hop as {@link #UNSWEPT}. */
    public static final int GATE_UNSWEPT = 2;

    /** The fail-closed count of {@link #poseOutline} and {@link #shieldChordPoints}: never a usable count. */
    public static final int COUNT_UNSWEPT = -1;

    /** The most points {@link #shieldChordPoints} writes; its output array holds two floats a point. */
    public static final int CHORD_POINTS_MAX = 3;

    /**
     * The fail-closed value of {@link #reachBound}: below every hop length, so a hop measured
     * against it always reads as beyond the bound ("far"), whichever way the comparison is written.
     */
    public static final float REACH_UNSWEPT = -1.0f;

    /**
     * The slack of the reach bound, su. It has no measured receipt yet: a histogram of real hops
     * is what re-sets it.
     */
    public static final float REACH_SLACK_SU = 25.0f;

    /** The time window of the reach bound's motion term, seconds. */
    public static final float REACH_WINDOW_S = 0.1f;

    /**
     * The track bound. A declared muzzle implies where the
     * firing ship's centre stood when its client fired ({@link #impliedCentre}); the residual r is
     * how far that implied centre lies from the ship's recorded centre track over an honoured
     * window of serve ticks ({@link #trackResidual}); a hop is far when r passes a slack
     * ({@link #trackFar}), and a far hop is withheld only under the gate ({@link #trackWithholds}).
     *
     * <p>This constant is the fail-closed value of a residual: what {@link #trackResidual} answers
     * for a refused input, and what a caller passes for a residual it could not read. It lies
     * above every slack, so it reads as far whichever way the comparison is written.
     */
    public static final float TRACK_UNSWEPT = Float.POSITIVE_INFINITY;

    /**
     * The longest step between two consecutive track points that still reads as travel, su. The
     * track holds one row a serve tick, so this is 40 su a tick. A longer step is a jump (a
     * teleport), whose chord no ship flew. A step across missing ticks is held to the same length,
     * the strict side.
     */
    public static final float TRACK_JUMP_SU = 40.0f;

    /** The track slack's default, su. */
    public static final float TRACK_SLACK_DEFAULT_SU = 30.0f;
    /** The largest track slack a setting may ask for, su. */
    public static final float TRACK_SLACK_MAX_SU = 300.0f;
    /** The default of the window's hard age cap, serve ticks. */
    public static final int TRACK_AGE_CAP_DEFAULT_TICKS = 30;
    /** The default of the arrival jitter allowance, serve ticks. */
    public static final int TRACK_JITTER_DEFAULT_TICKS = 2;

    /**
     * The oldest serve tick whose track row a declaration may be matched against,
     * {@code max(tick - ageCap, arrival - (min(echoMax, ageCap) + jitter))}: the seat's view of the
     * serve was at most its echo maximum old when the declaration arrived, give or take the
     * jitter. The echo is client input, so the cap bounds the window whatever the echo says.
     *
     * @param tick the serve tick of the force-fire (signed, as the driver counts it)
     * @param arrivalTick the serve tick the declaration arrived on; negative = not known, read
     *     as {@code tick}
     * @param echoMaxTicks the seat's largest recent echo age, ticks; negative reads as 0
     * @param jitterTicks the arrival jitter allowance, ticks; negative reads as 0
     * @param ageCapTicks the hard age cap, ticks; negative reads as 0
     * @return the oldest honoured tick; above {@code tick - 1} = an empty window (the live point only)
     */
    public static long oldestHonouredTick(long tick, long arrivalTick, int echoMaxTicks, int jitterTicks,
            int ageCapTicks) {
        int cap = Math.max(0, ageCapTicks);
        long echoed = (long) Math.min(Math.max(0, echoMaxTicks), cap) + Math.max(0, jitterTicks);
        long arrival = arrivalTick < 0L ? tick : arrivalTick;
        return Math.max(ticksBefore(tick, cap), ticksBefore(arrival, echoed));
    }

    /** {@code tick - back} for a {@code back} of at least 0, held at the lowest long instead of wrapping. */
    private static long ticksBefore(long tick, long back) {
        long earlier = tick - back;
        return earlier > tick ? Long.MIN_VALUE : earlier;
    }

    /** {@code tick - at} as an age in ticks: 0 for an {@code at} not before {@code tick}, held at the int maximum. */
    private static int tickAge(long tick, long at) {
        if (at >= tick) {
            return 0;
        }
        long age = tick - at;
        return age < 0L || age > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) age;
    }

    /**
     * The firing ship's centre as a declaration implies it, {@code X = C + (M - Q)} with
     * {@code Q = W + R(bearing - mountAngle)(S - W)}. Q is where the muzzle sits once the mount is
     * turned onto the declared bearing (the spawn point S swung about the mount W by the angle
     * between the two), so M - Q is how far the client's ship stood from the live one. Translation
     * only: the live facing stands in for the facing the client saw, so no row facing is needed.
     *
     * @param spawnX the engine's spawn point S, su
     * @param mountX the mount's live location W, su
     * @param mountAngleDeg the mount's live angle, degrees
     * @param bearingDeg the declared bearing, degrees
     * @param muzzleX the declared muzzle M, su
     * @param centreX the firing ship's live centre C, su
     * @param out receives X as {@code {x, y}}; at least 2 long
     * @return false, with {@code out} untouched, when an input is refused or {@code out} is too short
     */
    public static boolean impliedCentre(float spawnX, float spawnY, float mountX, float mountY,
            float mountAngleDeg, float bearingDeg, float muzzleX, float muzzleY, float centreX, float centreY,
            float[] out) {
        if (out == null || out.length < 2 || !ok(spawnX) || !ok(spawnY) || !ok(mountX) || !ok(mountY)
                || !ok(mountAngleDeg) || !ok(bearingDeg) || !ok(muzzleX) || !ok(muzzleY) || !ok(centreX)
                || !ok(centreY)) {
            return false;
        }
        double turn = Math.toRadians((double) bearingDeg - (double) mountAngleDeg);
        double cos = Math.cos(turn);
        double sin = Math.sin(turn);
        double armX = (double) spawnX - mountX;
        double armY = (double) spawnY - mountY;
        out[0] = (float) (centreX + (muzzleX - (mountX + cos * armX - sin * armY)));
        out[1] = (float) (centreY + (muzzleY - (mountY + sin * armX + cos * armY)));
        return true;
    }

    /**
     * The residual r, su: the distance from the implied centre X to the firing ship's recorded
     * track over the honoured window, the live centre being the track's last point. The track is a
     * ring of rows {@code {tick, x, y}}, walked from its newest row back; consecutive honoured
     * points are joined by chords, and the nearest point of that polyline is the match.
     *
     * <p>A row is honoured by its OWN tick, whatever its index. A row not older than the point
     * before it is passed over (a slot of an earlier lap, or a row at or past {@code tick}); the
     * walk ends at the first row below {@code oldestTick} or with a refused coordinate. A step
     * longer than {@link #TRACK_JUMP_SU} is a jump at its LATER point's tick: its chord is never
     * honoured, its two ends count as points. Rows older than a jump are honoured only when the
     * jump is at or after {@code arrivalTick - jitterTicks} (the declaration was made before the
     * ship jumped); an earlier jump ends the walk at its landing point, where the window then
     * starts.
     *
     * @param x the implied centre X, su
     * @param liveX the firing ship's live centre, su: the track's point at {@code tick}
     * @param tick the serve tick of the birth (signed)
     * @param rowTick the ring's ticks; null (or any of the three null) = no track, the live point only
     * @param rowX the ring's centres, su, index-aligned with {@code rowTick}
     * @param newest the index of the ring's newest row
     * @param rows how many rows the ring holds, walked back from {@code newest}, the index wrapping
     * @param oldestTick the oldest honoured tick: the window's start before any jump
     * @param arrivalTick the serve tick the declaration arrived on; negative reads as {@code tick}
     * @param jitterTicks the arrival jitter allowance, ticks; negative reads as 0
     * @param ages null, or at least 2 long: receives at 0 the matched point's age ({@code tick}
     *     minus its row's tick; 0 = the live point; for a match inside a chord the chord's OLDER
     *     end, the row the window had to reach) and at 1 the window's age ({@code tick} minus the
     *     tick the window starts at, at least 0); both 0 when the answer is refused
     * @return r, at least 0, or {@link #TRACK_UNSWEPT} when X or the live centre is refused
     */
    public static float trackResidual(float x, float y, float liveX, float liveY, long tick, int[] rowTick,
            float[] rowX, float[] rowY, int newest, int rows, long oldestTick, long arrivalTick, int jitterTicks,
            int[] ages) {
        boolean wantAges = ages != null && ages.length >= 2;
        if (wantAges) {
            ages[0] = 0;
            ages[1] = 0;
        }
        if (!ok(x) || !ok(y) || !ok(liveX) || !ok(liveY)) {
            return TRACK_UNSWEPT;
        }
        double laterX = liveX;
        double laterY = liveY;
        long laterTick = tick;
        double best = ((double) x - laterX) * ((double) x - laterX) + ((double) y - laterY) * ((double) y - laterY);
        long matchTick = tick;
        long windowTick = oldestTick;
        int size = rowTick == null || rowX == null || rowY == null ? 0
                : Math.min(rowTick.length, Math.min(rowX.length, rowY.length));
        if (rows > 0 && newest >= 0 && newest < size) {
            long jumpHonouredFrom = ticksBefore(arrivalTick < 0L ? tick : arrivalTick, Math.max(0, jitterTicks));
            int index = newest;
            for (int left = Math.min(rows, size); left > 0; left--, index = index == 0 ? size - 1 : index - 1) {
                long olderTick = rowTick[index];
                if (olderTick >= laterTick) {
                    continue;
                }
                if (olderTick < oldestTick) {
                    break;
                }
                if (!ok(rowX[index]) || !ok(rowY[index])) {
                    windowTick = Math.max(windowTick, laterTick);
                    break;
                }
                double olderX = rowX[index];
                double olderY = rowY[index];
                double stepX = olderX - laterX;
                double stepY = olderY - laterY;
                double step2 = stepX * stepX + stepY * stepY;
                // How far along the step, from its later end, the nearest point lies: a jump has
                // no chord, so it is measured at its older end only.
                double along = 1.0;
                if (step2 <= (double) TRACK_JUMP_SU * TRACK_JUMP_SU) {
                    along = step2 == 0.0 ? 0.0 : Math.min(1.0, ((x - laterX) * stepX + (y - laterY) * stepY) / step2);
                } else if (laterTick < jumpHonouredFrom) {
                    windowTick = Math.max(windowTick, laterTick);
                    break;
                }
                // At or behind the later end the nearest point is that end, which is already measured.
                if (along > 0.0) {
                    double offX = laterX + along * stepX - x;
                    double offY = laterY + along * stepY - y;
                    double dist2 = offX * offX + offY * offY;
                    if (dist2 < best) {
                        best = dist2;
                        matchTick = olderTick;
                    }
                }
                laterX = olderX;
                laterY = olderY;
                laterTick = olderTick;
            }
        }
        if (wantAges) {
            ages[0] = tickAge(tick, matchTick);
            ages[1] = tickAge(tick, windowTick);
        }
        return (float) Math.sqrt(best);
    }

    /**
     * Is a residual far: true unless it is a number in [0, slack]. NaN, either infinity
     * ({@link #TRACK_UNSWEPT} included), a negative residual, and a slack that is not a number in
     * [0, {@link #MAX_ABS_SU}] all read as far, never as a pass.
     */
    public static boolean trackFar(float residualSu, float slackSu) {
        return !(residualSu >= 0.0f && residualSu <= slackSu && slackSu <= MAX_ABS_SU);
    }

    /**
     * The mode verdict: does the track bound withhold this hop's location write. In shadow
     * ({@code gateOn} false) never: a far hop is only counted. Under the gate exactly when
     * {@link #trackFar} says far, so a residual that did not read withholds too.
     */
    public static boolean trackWithholds(float residualSu, float slackSu, boolean gateOn) {
        return gateOn && trackFar(residualSu, slackSu);
    }

    /**
     * A slack setting as used, su: a value that is not finite takes the default, any other is
     * held to [0, {@link #TRACK_SLACK_MAX_SU}].
     */
    public static float clampTrackSlack(float su) {
        if (!(Math.abs(su) <= Float.MAX_VALUE)) {
            return TRACK_SLACK_DEFAULT_SU;
        }
        return su <= 0.0f ? 0.0f : Math.min(su, TRACK_SLACK_MAX_SU);
    }

    /**
     * An age cap setting as used, ticks: held to [0, {@code ringDepth - 2}], so a window never
     * asks for more rows than a ring of that depth holds.
     */
    public static int clampTrackAgeCap(int ticks, int ringDepth) {
        return Math.max(0, Math.min(ticks, ringDepth - 2));
    }

    /** A jitter setting as used, ticks: held to [0, the age cap in force]. */
    public static int clampTrackJitter(int ticks, int ageCapTicks) {
        return Math.max(0, Math.min(ticks, Math.max(0, ageCapTicks)));
    }

    /**
     * The largest magnitude any float input may carry (coordinates, radii, speeds, angles). A
     * battle map spans tens of thousands of su; at this bound a squared difference is 4e14 and the
     * circle quadratic's discriminant stays below 1e31, far inside the float range.
     */
    public static final float MAX_ABS_SU = 1.0e7f;

    /** The class code of a name this law does not know. */
    public static final int CLASS_UNKNOWN = -1;
    public static final int CLASS_NONE = 0;
    public static final int CLASS_RAY = 1;
    public static final int CLASS_RAY_FIGHTER = 2;
    public static final int CLASS_FIGHTER = 3;
    public static final int CLASS_SHIP = 4;
    public static final int CLASS_PROJECTILE_NO_FF = 5;
    public static final int CLASS_PROJECTILE_FF = 6;
    public static final int CLASS_MISSILE_NO_FF = 7;
    public static final int CLASS_MISSILE_FF = 8;
    public static final int CLASS_HITS_SHIPS_AND_ASTEROIDS = 9;
    public static final int CLASS_HITS_SHIPS_ONLY_FF = 10;
    public static final int CLASS_HITS_SHIPS_ONLY_NO_FF = 11;
    public static final int CLASS_PROJECTILE_FIGHTER = 12;
    public static final int CLASS_ASTEROID = 13;
    public static final int CLASS_PLANET = 14;
    public static final int CLASS_GAS_CLOUD = 15;
    public static final int CLASS_STAR = 16;
    /** The number of class codes: every known code lies in [0, CLASS_COUNT). */
    public static final int CLASS_COUNT = 17;
    /** The number of rows of the engine's pair table. */
    public static final int TABLE_ROWS = 46;

    private static final int ENEMY_ONLY = 1;
    private static final int ANY_RELATION = 2;

    /** {@link #meet}'s answer for two segments on one line that overlap as the engine reads it. */
    private static final float COLLINEAR = -1.0f;

    /**
     * The engine's pair table as data, three ints a row (class, class, relation), one row for each
     * engine line in the engine's own order. A row is stored for the UNORDERED pair. An
     * any-relation row matches a friendly and an enemy lookup; an enemy-only row matches only an
     * enemy lookup. NONE, PLANET and GAS_CLOUD have no row.
     *
     */
    private static final int[] TABLE = {
        CLASS_HITS_SHIPS_AND_ASTEROIDS, CLASS_SHIP, ANY_RELATION,
        CLASS_HITS_SHIPS_AND_ASTEROIDS, CLASS_ASTEROID, ANY_RELATION,
        CLASS_HITS_SHIPS_ONLY_FF, CLASS_SHIP, ANY_RELATION,
        CLASS_HITS_SHIPS_ONLY_NO_FF, CLASS_SHIP, ENEMY_ONLY,
        CLASS_STAR, CLASS_MISSILE_FF, ANY_RELATION,
        CLASS_STAR, CLASS_MISSILE_NO_FF, ANY_RELATION,
        CLASS_STAR, CLASS_ASTEROID, ANY_RELATION,
        CLASS_STAR, CLASS_SHIP, ANY_RELATION,
        CLASS_STAR, CLASS_FIGHTER, ANY_RELATION,
        CLASS_SHIP, CLASS_SHIP, ANY_RELATION,
        CLASS_RAY, CLASS_FIGHTER, ENEMY_ONLY,
        CLASS_RAY, CLASS_SHIP, ANY_RELATION,
        CLASS_RAY_FIGHTER, CLASS_FIGHTER, ENEMY_ONLY,
        CLASS_RAY_FIGHTER, CLASS_SHIP, ENEMY_ONLY,
        CLASS_RAY, CLASS_MISSILE_FF, ENEMY_ONLY,
        CLASS_RAY_FIGHTER, CLASS_MISSILE_FF, ENEMY_ONLY,
        CLASS_RAY, CLASS_MISSILE_NO_FF, ENEMY_ONLY,
        CLASS_RAY_FIGHTER, CLASS_MISSILE_NO_FF, ENEMY_ONLY,
        CLASS_PROJECTILE_NO_FF, CLASS_SHIP, ENEMY_ONLY,
        CLASS_PROJECTILE_NO_FF, CLASS_FIGHTER, ENEMY_ONLY,
        CLASS_PROJECTILE_FF, CLASS_SHIP, ANY_RELATION,
        CLASS_PROJECTILE_FF, CLASS_FIGHTER, ENEMY_ONLY,
        CLASS_PROJECTILE_FIGHTER, CLASS_SHIP, ENEMY_ONLY,
        CLASS_PROJECTILE_FIGHTER, CLASS_FIGHTER, ENEMY_ONLY,
        CLASS_PROJECTILE_NO_FF, CLASS_MISSILE_FF, ENEMY_ONLY,
        CLASS_PROJECTILE_FF, CLASS_MISSILE_FF, ENEMY_ONLY,
        CLASS_PROJECTILE_FIGHTER, CLASS_MISSILE_FF, ENEMY_ONLY,
        CLASS_PROJECTILE_NO_FF, CLASS_MISSILE_NO_FF, ENEMY_ONLY,
        CLASS_PROJECTILE_FF, CLASS_MISSILE_NO_FF, ENEMY_ONLY,
        CLASS_PROJECTILE_FIGHTER, CLASS_MISSILE_NO_FF, ENEMY_ONLY,
        CLASS_MISSILE_NO_FF, CLASS_SHIP, ENEMY_ONLY,
        CLASS_MISSILE_NO_FF, CLASS_FIGHTER, ENEMY_ONLY,
        CLASS_MISSILE_FF, CLASS_SHIP, ANY_RELATION,
        CLASS_MISSILE_FF, CLASS_FIGHTER, ENEMY_ONLY,
        CLASS_MISSILE_NO_FF, CLASS_MISSILE_NO_FF, ENEMY_ONLY,
        CLASS_MISSILE_FF, CLASS_MISSILE_FF, ENEMY_ONLY,
        CLASS_MISSILE_NO_FF, CLASS_MISSILE_FF, ENEMY_ONLY,
        CLASS_RAY, CLASS_ASTEROID, ANY_RELATION,
        CLASS_RAY_FIGHTER, CLASS_ASTEROID, ANY_RELATION,
        CLASS_PROJECTILE_NO_FF, CLASS_ASTEROID, ANY_RELATION,
        CLASS_PROJECTILE_FF, CLASS_ASTEROID, ANY_RELATION,
        CLASS_PROJECTILE_FIGHTER, CLASS_ASTEROID, ANY_RELATION,
        CLASS_MISSILE_FF, CLASS_ASTEROID, ANY_RELATION,
        CLASS_MISSILE_NO_FF, CLASS_ASTEROID, ANY_RELATION,
        CLASS_ASTEROID, CLASS_SHIP, ANY_RELATION,
        CLASS_ASTEROID, CLASS_ASTEROID, ANY_RELATION,
    };

    private static final byte[] PAIR = pairs();

    private ShotSweepLaw() {
    }

    private static byte[] pairs() {
        byte[] pair = new byte[CLASS_COUNT * CLASS_COUNT];
        for (int i = 0; i < TABLE.length; i += 3) {
            pair[TABLE[i] * CLASS_COUNT + TABLE[i + 1]] = (byte) TABLE[i + 2];
            pair[TABLE[i + 1] * CLASS_COUNT + TABLE[i]] = (byte) TABLE[i + 2];
        }
        return pair;
    }

    /**
     * The class code of a public-API collision-class constant NAME (the caller passes
     * {@code CollisionClass.name()}); {@link #CLASS_UNKNOWN} for null or a name this law does not
     * carry, which {@link #pairGate} turns into {@link #GATE_UNSWEPT}.
     */
    public static int classCode(String collisionClassName) {
        if (collisionClassName == null) {
            return CLASS_UNKNOWN;
        }
        switch (collisionClassName) {
            case "NONE":
                return CLASS_NONE;
            case "RAY":
                return CLASS_RAY;
            case "RAY_FIGHTER":
                return CLASS_RAY_FIGHTER;
            case "FIGHTER":
                return CLASS_FIGHTER;
            case "SHIP":
                return CLASS_SHIP;
            case "PROJECTILE_NO_FF":
                return CLASS_PROJECTILE_NO_FF;
            case "PROJECTILE_FF":
                return CLASS_PROJECTILE_FF;
            case "MISSILE_NO_FF":
                return CLASS_MISSILE_NO_FF;
            case "MISSILE_FF":
                return CLASS_MISSILE_FF;
            case "HITS_SHIPS_AND_ASTEROIDS":
                return CLASS_HITS_SHIPS_AND_ASTEROIDS;
            case "HITS_SHIPS_ONLY_FF":
                return CLASS_HITS_SHIPS_ONLY_FF;
            case "HITS_SHIPS_ONLY_NO_FF":
                return CLASS_HITS_SHIPS_ONLY_NO_FF;
            case "PROJECTILE_FIGHTER":
                return CLASS_PROJECTILE_FIGHTER;
            case "ASTEROID":
                return CLASS_ASTEROID;
            case "PLANET":
                return CLASS_PLANET;
            case "GAS_CLOUD":
                return CLASS_GAS_CLOUD;
            case "STAR":
                return CLASS_STAR;
            default:
                return CLASS_UNKNOWN;
        }
    }

    /**
     * The ONE read of the pair table: a row exists for the unordered pair AND (the row is
     * any-relation, or the pair is enemy). A code outside [0, {@link #CLASS_COUNT}) reads false
     * here; {@link #pairGate} is the fail-closed read.
     *
     */
    public static boolean collides(int newbornClass, int bodyClass, boolean friendly) {
        if (!known(newbornClass) || !known(bodyClass)) {
            return false;
        }
        int relation = PAIR[newbornClass * CLASS_COUNT + bodyClass];
        return relation == ANY_RELATION || relation == ENEMY_ONLY && !friendly;
    }

    /**
     * The engine's side relation: friendly = the two side ints are equal. A hulk (100) is
     * therefore enemy to both sides and friendly to another hulk.
     *
     */
    public static boolean friendly(int sideA, int sideB) {
        return sideA == sideB;
    }

    /**
     * The engine's kin predicate over plain per-body inputs: a missing body on either side (a
     * negative handle) is not kin; the same handle is kin; two SHIPS are kin when one is the
     * other's station parent and holds a station slot, or when both share a station parent and
     * both hold a slot. The slot clause matters: a DETACHED module keeps its parent but loses its
     * slot, and the engine hits it. A kin body is never a candidate, which is what excludes the
     * firing ship's own hull, its shield and its attached modules.
     *
     */
    public static boolean kin(int aHandle, int aParentStation, boolean aHasStationSlot, boolean aIsShip,
            int bHandle, int bParentStation, boolean bHasStationSlot, boolean bIsShip) {
        if (aHandle < 0 || bHandle < 0) {
            return false;
        }
        if (aHandle == bHandle) {
            return true;
        }
        if (aIsShip && bIsShip) {
            if (aParentStation == bHandle && aHasStationSlot || bParentStation == aHandle && bHasStationSlot) {
                return true;
            }
            if (aParentStation >= 0 && aParentStation == bParentStation && aHasStationSlot && bHasStationSlot) {
                return true;
            }
        }
        return false;
    }

    /**
     * The ray pass's same-source gate: a ray never takes a body whose OWN source is the ray's
     * source (a ship's beam passes that ship's missiles). A body with no source (-1) is never
     * excluded by this gate.
     *
     */
    public static boolean raySameSource(int raySourceHandle, int bodySourceHandle) {
        return bodySourceHandle >= 0 && raySourceHandle == bodySourceHandle;
    }

    /**
     * Is one body a candidate for one newborn, under the engine's own pair gates. {@code excluded}
     * is the caller's OR of the handle predicates the newborn's pass applies: a bolt or a missile
     * = {@code kin(newborn's source, body) || kin(body's source, newborn)}; a ray =
     * {@code kin(body, ray's source) || raySameSource(ray's source, body's source)}. An excluded
     * body is skipped whatever its class (the engine drops it whatever the table says); otherwise
     * an unknown class code on either side fails closed; otherwise the table decides.
     *
     *
     * @return {@link #GATE_SKIP}, {@link #GATE_CANDIDATE} or {@link #GATE_UNSWEPT}
     */
    public static int pairGate(int newbornClass, int bodyClass, boolean friendly, boolean excluded) {
        if (excluded) {
            return GATE_SKIP;
        }
        if (!known(newbornClass) || !known(bodyClass)) {
            return GATE_UNSWEPT;
        }
        return collides(newbornClass, bodyClass, friendly) ? GATE_CANDIDATE : GATE_SKIP;
    }

    /**
     * Poses a body's ORIGINAL outline (hull space; {@code x1, y1, x2, y2} a segment, flattened,
     * re-read by the caller on every walk) at the body's present location and facing, into the
     * caller's array, with the engine's own float arithmetic: the cosine and sine of the facing
     * taken in double and cast to float, each point rotated and THEN translated. The two arrays
     * may be the same array.
     *
     *
     * @return {@code segments}, or {@link #COUNT_UNSWEPT} when an array is missing or too short,
     *     the count is negative or a float input is refused; the output array is then filled
     *     with NaN, so a {@link #verdict} fed from it reads {@link #UNSWEPT}
     */
    public static int poseOutline(float[] origSegments, int segments, float locX, float locY, float facingDeg,
            float[] posedOut) {
        if (posedOut == null) {
            return COUNT_UNSWEPT;
        }
        boolean refused = origSegments == null || segments < 0 || segments > origSegments.length / 4
                || segments > posedOut.length / 4 || !ok(locX) || !ok(locY) || !ok(facingDeg);
        int n = refused ? 0 : segments * 4;
        for (int i = 0; i < n && !refused; i++) {
            refused = !ok(origSegments[i]);
        }
        if (refused) {
            Arrays.fill(posedOut, Float.NaN);
            return COUNT_UNSWEPT;
        }
        float cos = (float) Math.cos(Math.toRadians(facingDeg));
        float sin = (float) Math.sin(Math.toRadians(facingDeg));
        for (int i = 0; i < n; i += 4) {
            float x1 = origSegments[i];
            float y1 = origSegments[i + 1];
            float x2 = origSegments[i + 2];
            float y2 = origSegments[i + 3];
            posedOut[i] = x1 * cos - y1 * sin + locX;
            posedOut[i + 1] = x1 * sin + y1 * cos + locY;
            posedOut[i + 2] = x2 * cos - y2 * sin + locX;
            posedOut[i + 3] = x2 * sin + y2 * cos + locY;
        }
        return segments;
    }

    /**
     * The points of the hop S to M that the caller must put to the engine's shield-arc test, for
     * a raised shield's circle (its own centre, radius and facing). This law never asks the engine
     * and ports no arc: it only chooses the points so that no blocked hop can hide between them.
     * Written, two floats a point: the two ENDS of the part of the hop inside the circle (a rim
     * crossing where the hop crosses the rim, else S or M itself, so a hop that starts or ends
     * under the shield is seen), and that inside part's point on the shield's facing ray (the
     * half-line from the centre along the facing) when it meets it. The facing-ray point is what
     * catches a hop that passes across a narrow arc with both crossings outside it: a straight
     * line through a wedge under 180 degrees wide always crosses the wedge's bisector. The circle
     * is widened by the newborn's own collision radius {@code rN}.
     *
     *
     * @param pointsOut at least {@code 2 * CHORD_POINTS_MAX} floats
     * @return the number of points written (0 = the hop misses the circle), or
     *     {@link #COUNT_UNSWEPT} when a float input is refused or the array is missing or short
     */
    public static int shieldChordPoints(float sx, float sy, float mx, float my, float rN,
            float cx, float cy, float radius, float facingDeg, float[] pointsOut) {
        if (pointsOut == null || pointsOut.length < 2 * CHORD_POINTS_MAX) {
            return COUNT_UNSWEPT;
        }
        if (!ok(sx) || !ok(sy) || !ok(mx) || !ok(my) || !okRadius(rN)
                || !ok(cx) || !ok(cy) || !okRadius(radius) || !ok(facingDeg)) {
            return COUNT_UNSWEPT;
        }
        float r = radius + rN;
        if ((mx - sx) * (mx - sx) + (my - sy) * (my - sy) == 0.0f) {
            // A hop with no length (the quadratic has no roots to read): the one point S decides.
            if ((sx - cx) * (sx - cx) + (sy - cy) * (sy - cy) > r * r) {
                return 0;
            }
            pointsOut[0] = sx;
            pointsOut[1] = sy;
            return 1;
        }
        float enter = rimRoot(sx, sy, mx, my, cx, cy, r, false);
        float leave = rimRoot(sx, sy, mx, my, cx, cy, r, true);
        if (enter != enter || leave < 0.0f || enter > 1.0f) {
            return 0;
        }
        float lo = 0.0f;
        if (enter >= 0.0f) {
            lo = enter;
            pointsOut[0] = sx + enter * (mx - sx);
            pointsOut[1] = sy + enter * (my - sy);
        } else {
            pointsOut[0] = sx;
            pointsOut[1] = sy;
        }
        float hi = 1.0f;
        if (leave <= 1.0f) {
            hi = leave;
            pointsOut[2] = sx + leave * (mx - sx);
            pointsOut[3] = sy + leave * (my - sy);
        } else {
            pointsOut[2] = mx;
            pointsOut[3] = my;
        }
        float fx = (float) Math.cos(Math.toRadians(facingDeg));
        float fy = (float) Math.sin(Math.toRadians(facingDeg));
        float cross = (mx - sx) * fy - (my - sy) * fx;
        if (cross != 0.0f) {
            float t = (fx * (sy - cy) - fy * (sx - cx)) / cross;
            if (t >= lo && t <= hi) {
                float px = sx + t * (mx - sx);
                float py = sy + t * (my - sy);
                if ((px - cx) * fx + (py - cy) * fy >= 0.0f) {
                    pointsOut[4] = px;
                    pointsOut[5] = py;
                    return 3;
                }
            }
        }
        return 2;
    }

    /**
     * The verdict of one hop S to M against one candidate body, in the fixed order: a refused
     * input = {@link #UNSWEPT}; the caller's shield-arc answer ({@code shieldArcHit}: the engine
     * said yes for any point of {@link #shieldChordPoints}; false with the shield down) =
     * {@link #SHIELD}; then ALWAYS, and never replaced by the shield circle, the body's own
     * collision circle as the broad phase (a miss = {@link #CLEAR}); then a body with an outline:
     * the hop crosses a posed segment = {@link #HULL}, else M lies inside the outline =
     * {@link #INSIDE}; a body with NO outline ({@code segments} 0) takes the same two tests on its
     * collision circle (a rim crossing = HULL, else M inside the circle = INSIDE); else CLEAR.
     * So SHIELD outranks HULL outranks INSIDE.
     *
     *
     * <p>The newborn's own collision radius {@code rN} (a missile, a plasma ball; 0 for a ray; 0 = the exact
     * engine tests) widens every test but one: the circle grows by it, and a posed segment within
     * {@code rN} of the hop also reads HULL; the inside test on M is the engine's, unwidened.
     *
     * <p>A caller may ask with {@code segments} 0 first and read the body's outline only when
     * that answer is not CLEAR: the circle-only answer is CLEAR exactly when the broad phase
     * misses.
     *
     * @param posedOutline the output of {@link #poseOutline}; ignored (may be null) with
     *     {@code segments} 0
     * @return {@link #CLEAR}, {@link #SHIELD}, {@link #HULL}, {@link #INSIDE} or {@link #UNSWEPT}
     */
    public static int verdict(float sx, float sy, float mx, float my, float rN, boolean shieldArcHit,
            float cx, float cy, float collisionRadius, float[] posedOutline, int segments) {
        if (!ok(sx) || !ok(sy) || !ok(mx) || !ok(my) || !okRadius(rN)
                || !ok(cx) || !ok(cy) || !okRadius(collisionRadius) || segments < 0) {
            return UNSWEPT;
        }
        int n = 0;
        if (segments > 0) {
            if (posedOutline == null || segments > posedOutline.length / 4) {
                return UNSWEPT;
            }
            n = segments * 4;
            for (int i = 0; i < n; i++) {
                if (!ok(posedOutline[i])) {
                    return UNSWEPT;
                }
            }
        }
        if (shieldArcHit) {
            return SHIELD;
        }
        float r = collisionRadius + rN;
        if (!segmentTouchesCircle(sx, sy, mx, my, cx, cy, r)) {
            return CLEAR;
        }
        if (segments == 0) {
            float enter = rimRoot(sx, sy, mx, my, cx, cy, r, false);
            float leave = rimRoot(sx, sy, mx, my, cx, cy, r, true);
            if (enter >= 0.0f && enter <= 1.0f || leave >= 0.0f && leave <= 1.0f) {
                return HULL;
            }
            return (mx - cx) * (mx - cx) + (my - cy) * (my - cy) <= r * r ? INSIDE : CLEAR;
        }
        float reach2 = rN * rN;
        for (int i = 0; i < n; i += 4) {
            float x1 = posedOutline[i];
            float y1 = posedOutline[i + 1];
            float x2 = posedOutline[i + 2];
            float y2 = posedOutline[i + 3];
            float met = meet(sx, sy, mx, my, x1, y1, x2, y2);
            if (met == met) {
                return HULL;
            }
            if (rN > 0.0f && (dist2ToSegment(sx, sy, x1, y1, x2, y2) <= reach2
                    || dist2ToSegment(mx, my, x1, y1, x2, y2) <= reach2
                    || dist2ToSegment(x1, y1, sx, sy, mx, my) <= reach2
                    || dist2ToSegment(x2, y2, sx, sy, mx, my) <= reach2)) {
                return HULL;
            }
        }
        return pointInOutline(mx, my, posedOutline, n) ? INSIDE : CLEAR;
    }

    /**
     * The reach bound D, su: how far a fair declared muzzle can sit from the engine's spawn point,
     * {@code D = slack + 2 * b * |sin(delta / 2)| + (v + |w| * a) * window}. The chord term is the
     * muzzle's swing when the mount turns by delta = bearing - mount angle (read as an unsigned
     * chord, so any wrap of the difference reads the same); the motion term is the ship's own
     * travel and the muzzle's sweep about the ship's centre over the window. Counted only:
     * nothing is withheld on D.
     *
     * @param mountDist b = |S - mount|, su, at least 0
     * @param bearingDeg the shot's bearing, degrees
     * @param mountAngleDeg the mount's current angle, degrees
     * @param shipSpeed v = the firing ship's speed, su a second, at least 0
     * @param turnRateDegPerSec the ship's turn rate in DEGREES a second as the public API reports
     *     it, either sign; converted to radians here so the unit is pinned in one place
     * @param centreDist a = |S - ship centre|, su, at least 0
     * @return D, or {@link #REACH_UNSWEPT} when an input is refused
     */
    public static float reachBound(float mountDist, float bearingDeg, float mountAngleDeg, float shipSpeed,
            float turnRateDegPerSec, float centreDist) {
        if (!okRadius(mountDist) || !ok(bearingDeg) || !ok(mountAngleDeg) || !okRadius(shipSpeed)
                || !ok(turnRateDegPerSec) || !okRadius(centreDist)) {
            return REACH_UNSWEPT;
        }
        double halfDelta = Math.toRadians((double) bearingDeg - (double) mountAngleDeg) / 2.0;
        double chord = 2.0 * mountDist * Math.abs(Math.sin(halfDelta));
        double turn = Math.abs(Math.toRadians(turnRateDegPerSec));
        return (float) (REACH_SLACK_SU + chord + (shipSpeed + turn * centreDist) * REACH_WINDOW_S);
    }

    private static boolean known(int classCode) {
        return classCode >= 0 && classCode < CLASS_COUNT;
    }

    /** False for NaN, for both infinities and for a magnitude past {@link #MAX_ABS_SU}. */
    private static boolean ok(float v) {
        return Math.abs(v) <= MAX_ABS_SU;
    }

    private static boolean okRadius(float r) {
        return r >= 0.0f && r <= MAX_ABS_SU;
    }

    /**
     * One root of the engine's segment-against-circle quadratic, as the parameter along a-b
     * ({@code leave} false = the nearer root, the entry; true = the farther, the exit), in the
     * engine's float arithmetic; NaN when the segment has no length or its line misses the circle.
     *
     */
    private static float rimRoot(float ax, float ay, float bx, float by, float cx, float cy, float r,
            boolean leave) {
        float qa = (bx - ax) * (bx - ax) + (by - ay) * (by - ay);
        if (qa == 0.0f) {
            return Float.NaN;
        }
        float qb = 2.0f * ((bx - ax) * (ax - cx) + (by - ay) * (ay - cy));
        float qc = cx * cx + cy * cy + ax * ax + ay * ay - 2.0f * (cx * ax + cy * ay) - r * r;
        float disc = qb * qb - 4.0f * qa * qc;
        if (disc < 0.0f) {
            return Float.NaN;
        }
        if (leave) {
            return (-qb + (float) Math.sqrt(disc)) / (2.0f * qa);
        }
        return (-qb - (float) Math.sqrt(disc)) / (2.0f * qa);
    }

    /**
     * The engine's segment-against-circle test as a yes / no: the engine answers a point when the
     * nearest rim crossing lies on the segment, else the segment's END point when that lies within
     * the radius, else nothing. That is: the segment touches the disc.
     *
     */
    private static boolean segmentTouchesCircle(float ax, float ay, float bx, float by, float cx, float cy,
            float r) {
        float along = (cx - ax) * (bx - ax) + (cy - ay) * (by - ay);
        float len2 = (bx - ax) * (bx - ax) + (by - ay) * (by - ay);
        float px = ax;
        float py = ay;
        if (len2 != 0.0f) {
            float t = along / len2;
            px = ax + t * (bx - ax);
            py = ay + t * (by - ay);
        }
        if ((px - cx) * (px - cx) + (py - cy) * (py - cy) > r * r) {
            return false;
        }
        if (len2 == 0.0f) {
            return true;
        }
        float near = rimRoot(ax, ay, bx, by, cx, cy, r, false);
        float far = rimRoot(ax, ay, bx, by, cx, cy, r, true);
        if (near != near) {
            return false;
        }
        float t = far;
        if (near < t && near >= 0.0f || t < 0.0f) {
            t = near;
        }
        if (!(t < 0.0f) && !(t > 1.0f)) {
            return true;
        }
        return (bx - cx) * (bx - cx) + (by - cy) * (by - cy) <= r * r;
    }

    /**
     * The engine's segment-against-segment test (float determinants, both parameters inclusive
     * in [0, 1]). Answers the parameter along a-b of a proper crossing (in [0, 1]);
     * {@link #COLLINEAR} when both lie on one line and an end of c-d sits in a-b's bounding box
     * (the engine then answers that end); NaN when they do not meet.
     *
     */
    private static float meet(float ax, float ay, float bx, float by, float cx, float cy, float dx, float dy) {
        float den = (dy - cy) * (bx - ax) - (dx - cx) * (by - ay);
        float na = (dx - cx) * (ay - cy) - (dy - cy) * (ax - cx);
        float nb = (bx - ax) * (ay - cy) - (by - ay) * (ax - cx);
        if (den == 0.0f) {
            if (na != 0.0f || nb != 0.0f) {
                return Float.NaN;
            }
            float loX = ax < bx ? ax : bx;
            float hiX = ax < bx ? bx : ax;
            float loY = ay < by ? ay : by;
            float hiY = ay < by ? by : ay;
            boolean overlap = cx >= loX && cx <= hiX && cy >= loY && cy <= hiY
                    || dx >= loX && dx <= hiX && dy >= loY && dy <= hiY;
            return overlap ? COLLINEAR : Float.NaN;
        }
        float t = na / den;
        float u = nb / den;
        return t >= 0.0f && t <= 1.0f && u >= 0.0f && u <= 1.0f ? t : Float.NaN;
    }

    /**
     * The engine's point-in-outline test, exactly: a ray from the point 10000 su along +x is
     * counted against every posed segment; a crossing within 0.001 su of a segment's FIRST point
     * is not counted (a ray through a vertex would otherwise count both segments that share it),
     * and a collinear meeting is not counted; when the count is odd a second ray, its far end
     * raised 100 su in y, decides; odd = inside.
     *
     */
    private static boolean pointInOutline(float px, float py, float[] posed, int n) {
        float farX = px + 10000.0f;
        float farY = py;
        int count = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < n; i += 4) {
                float x1 = posed[i];
                float y1 = posed[i + 1];
                float t = meet(px, py, farX, farY, x1, y1, posed[i + 2], posed[i + 3]);
                if (t >= 0.0f) {
                    float hitX = px + t * (farX - px);
                    float hitY = py + t * (farY - py);
                    if (!(Math.abs(hitX - x1) < 0.001f) || !(Math.abs(hitY - y1) < 0.001f)) {
                        count++;
                    }
                }
            }
            if (pass != 0 || count % 2 != 1) {
                break;
            }
            count = 0;
            farY += 100.0f;
        }
        return count % 2 == 1;
    }

    /**
     * The squared distance from p to the segment a-b by the engine's closest-point arithmetic
     * (the parameter clamped to [0, 1]). A segment with no length reads its first point, where
     * the engine's divide would be NaN.
     *
     */
    private static float dist2ToSegment(float px, float py, float ax, float ay, float bx, float by) {
        float t = (px - ax) * (bx - ax) + (py - ay) * (by - ay);
        float len = (float) Math.sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay));
        len *= len;
        if (len == 0.0f) {
            t = 0.0f;
        } else {
            t /= len;
            if (t < 0.0f) {
                t = 0.0f;
            }
            if (t > 1.0f) {
                t = 1.0f;
            }
        }
        float qx = ax + t * (bx - ax);
        float qy = ay + t * (by - ay);
        return (px - qx) * (px - qx) + (py - qy) * (py - qy);
    }
}
