package cc.starsector.client;

/**
 * THE DISPLACER LANDING LAW (the wire-bound landing's X). A pure port of the engine's
 * displacer landing rule, run by the kit on WIRE rows to derive where the SERVER's engine lands the own
 * ship. WHY: the engine fixes a displacer's landing at the tick the press is consumed (place + range along
 * the velocity, then the free-spot rings); kit and server run that one rule a round trip apart on the same
 * ship, so the kit's own press-frame landing is 35-378 su off on a 300 ms link. The kit therefore
 * BINDS its landing from the wire ({@link OwnJumpBindLane}) and this class is how it derives the point.
 *
 * <p>A SECOND COPY OF ENGINE ARITHMETIC. Its meter = the own-jump row's law figure (|X - the SYSTEM_JUMP
 * marker's dest| on every jump; a port that drifts shows there first). RE-PROVEN AT EVERY GAME VERSION
 * against the engine's displacer system (its arm, its free-spot search) and its lookup-table atan2.
 *
 *
 *
 * <p>Pure statics over floats: no engine type, no allocation, no state; callable from a headless row.
 * SIGNATURES FROZEN: {@link OwnJumpBindLane} is built against them.
 *
 * <p>THE PORT, float for float (the engine runs every step in float; a double port drifts by tenths of a su):
 * the speed gate is the velocity's float length {@code > 5f}; the velocity's angle is the engine's 1024 x 1024
 * lookup-table atan2, computed here entry by entry instead of holding the 4 MB table (bit-identical: the table
 * holds {@code (float) atan2(iy / 1024f, ix / 1024f)} at {@code iy * 1024 + ix}); degrees to radians and back use
 * the engine's own float constants; the ring offsets are {@code (float) cos / sin} of {@code a * 30f} degrees times
 * {@code ownRadius * k}. The map test is INCLUSIVE ({@code |x| <= halfW}, {@code |y| <= halfH}); a body blocks
 * iff {@code dist < radius + ownRadius} (STRICT: touching is free). Candidates run in the engine's order: the
 * raw point, then rings k = 1..10, angles 0..330 step 30 within a ring; the first free one wins.
 *
 * <p>FAIL-CLOSED: a non-finite input, a body pack its count overruns, an {@code out} shorter than
 * {@link #OUT_LEN} or an arm end that overflows the float range returns {@link #SLOT_ALL_BLOCKED} (the caller
 * stands down) and never throws; every loop is bounded by {@link #RINGS} x {@link #ANGLES} x the body count.
 *
 */
final class DisplacerLandingLaw {

    private DisplacerLandingLaw() {}

    /** {@code out} slots: the landing (X), the arm's raw end, and the decision margin in su (the smallest
     *  clearance or overlap, over every test the search made up to its pick, by which the slot would flip). */
    static final int OUT_X = 0, OUT_Y = 1, OUT_ARM_X = 2, OUT_ARM_Y = 3, OUT_MARGIN = 4, OUT_LEN = 5;
    /** {@code bodies} = packed (x, y, radius) triples at the server's values for the accept tick. */
    static final int BODY_STRIDE = 3;
    /** Slot of the arm's raw end; a ring candidate = {@code (k - 1) * ANGLES + a + 1}, k = 1..RINGS, a = 0..ANGLES-1. */
    static final int SLOT_RAW = 0;
    /** Every candidate blocked: the engine then picks at random, so the caller STANDS DOWN (never a pick). */
    static final int SLOT_ALL_BLOCKED = -1;
    static final int RINGS = 10, ANGLES = 12;

    /** The engine's speed gate: at or under it (su/s, the velocity's float length) the arm follows the facing. */
    static final float SPEED_GATE = 5f;
    /** The ring step in degrees (the engine's {@code 30f}: {@link #ANGLES} steps make the turn). */
    static final float ANGLE_STEP_DEG = 30f;
    /** The engine's own float angle constants (degrees to radians, radians to degrees). */
    private static final float DEG2RAD = (float) (Math.PI / 180.0);
    private static final float RAD2DEG = 57.295784f;
    /** The engine's lookup table: 1024 x 1024 entries, the larger component scaled onto 0..1023. */
    private static final int TABLE_SIDE = 1024;
    private static final int TABLE_LEN = TABLE_SIDE * TABLE_SIDE;
    private static final float TABLE_STEP = 1.0f / (TABLE_SIDE - 1);
    private static final float NEG_PI = (float) -Math.PI;
    /** The ring unit offsets, {@code (float) cos / sin} of {@code a * 30f} degrees as the engine forms them. */
    private static final float[] UNIT_X = new float[ANGLES];
    private static final float[] UNIT_Y = new float[ANGLES];

    static {
        for (int a = 0; a < ANGLES; a++) {
            float rad = (a * ANGLE_STEP_DEG) * DEG2RAD;
            UNIT_X[a] = (float) Math.cos(rad);
            UNIT_Y[a] = (float) Math.sin(rad);
        }
    }

    /** The whole rule: {@link #arm} then {@link #freeSpot}. Returns the slot; fills every {@code out} slot.
     *  A non-finite scalar input = {@link #SLOT_ALL_BLOCKED} with every {@code out} slot NaN; a non-finite body
     *  value or an overrun body pack = {@link #SLOT_ALL_BLOCKED} with X and the margin NaN (the arm end kept).
     * */
    static int land(float px, float py, float vx, float vy, float facingDeg, float range, float ownRadius,
            float[] bodies, int bodyCount, float mapHalfW, float mapHalfH, float[] out) {
        if (out == null || out.length < OUT_LEN) {
            return SLOT_ALL_BLOCKED;
        }
        if (!(finite(px, py, vx, vy) && finite(facingDeg, range, ownRadius, mapHalfW) && Float.isFinite(mapHalfH))) {
            blank(out);
            return SLOT_ALL_BLOCKED;
        }
        arm(px, py, vx, vy, facingDeg, range, out);
        return freeSpot(out[OUT_ARM_X], out[OUT_ARM_Y], ownRadius, bodies, bodyCount, mapHalfW, mapHalfH, out);
    }

    /** The arm: {@code range} (the system's range WITH its stat bonus) along the velocity, or along the
     *  facing at or under the engine's speed gate. Writes OUT_ARM_X / OUT_ARM_Y (NaN on a non-finite input).
     *  The engine: the velocity's float length {@code > 5f} takes the lookup-table angle of the velocity, else the
     *  facing as held; the unit vector is {@code (float) cos / sin} of {@code deg * (PI / 180 as a float)}, scaled
     *  by {@code range}, added to the place. */
    static void arm(float px, float py, float vx, float vy, float facingDeg, float range, float[] out) {
        if (out == null || out.length < OUT_LEN) {
            return;
        }
        if (!(finite(px, py, vx, vy) && Float.isFinite(facingDeg) && Float.isFinite(range))) {
            out[OUT_ARM_X] = Float.NaN;
            out[OUT_ARM_Y] = Float.NaN;
            return;
        }
        float deg = facingDeg;
        if ((float) Math.sqrt(vx * vx + vy * vy) > SPEED_GATE) {
            deg = lookupAtan2(vy, vx) * RAD2DEG;
        }
        float rad = deg * DEG2RAD;
        float ux = (float) Math.cos(rad);
        float uy = (float) Math.sin(rad);
        out[OUT_ARM_X] = px + ux * range;
        out[OUT_ARM_Y] = py + uy * range;
    }

    /** The free-spot search around the arm's end (tx, ty). Returns the slot; writes OUT_X / OUT_Y / OUT_MARGIN.
     *  The raw end first, then rings k = 1..{@link #RINGS} at radius {@code ownRadius * k}, angles 0..330 step 30
     *  counter-clockwise from +x within a ring; the first free candidate wins. All blocked =
     *  {@link #SLOT_ALL_BLOCKED} with X NaN (the engine picks at random there: never a pick) and the margin kept.
     *  The margin = the smallest |signed test value| over every test the engine's search makes up to its pick:
     *  a body test's {@code dist - (radius + ownRadius)} (the engine stops at a candidate's first blocking body)
     *  and each candidate's map edge distance {@code min(halfW - |x|, halfH - |y|)}; a clearance and an overlap of
     *  one size give one margin, always {@code >= 0}. A non-finite input or a body pack its count overruns =
     *  {@link #SLOT_ALL_BLOCKED} with X and the margin NaN. */
    static int freeSpot(float tx, float ty, float ownRadius, float[] bodies, int bodyCount,
            float mapHalfW, float mapHalfH, float[] out) {
        if (out == null || out.length < OUT_LEN) {
            return SLOT_ALL_BLOCKED;
        }
        out[OUT_X] = Float.NaN;
        out[OUT_Y] = Float.NaN;
        out[OUT_MARGIN] = Float.NaN;
        if (!(finite(tx, ty, ownRadius, mapHalfW) && Float.isFinite(mapHalfH))) {
            return SLOT_ALL_BLOCKED;
        }
        if (bodyCount < 0 || (bodyCount > 0 && (bodies == null || bodyCount > bodies.length / BODY_STRIDE))) {
            return SLOT_ALL_BLOCKED;
        }
        int values = bodyCount * BODY_STRIDE;
        for (int i = 0; i < values; i++) {
            if (!Float.isFinite(bodies[i])) {
                return SLOT_ALL_BLOCKED;
            }
        }
        out[OUT_MARGIN] = Float.POSITIVE_INFINITY;
        if (free(tx, ty, ownRadius, bodies, bodyCount, mapHalfW, mapHalfH, out)) {
            out[OUT_X] = tx;
            out[OUT_Y] = ty;
            return SLOT_RAW;
        }
        for (int k = 1; k <= RINGS; k++) {
            float ringRadius = ownRadius * k;
            for (int a = 0; a < ANGLES; a++) {
                float cx = tx + UNIT_X[a] * ringRadius;
                float cy = ty + UNIT_Y[a] * ringRadius;
                if (free(cx, cy, ownRadius, bodies, bodyCount, mapHalfW, mapHalfH, out)) {
                    out[OUT_X] = cx;
                    out[OUT_Y] = cy;
                    return (k - 1) * ANGLES + a + 1;
                }
            }
        }
        return SLOT_ALL_BLOCKED;
    }

    /** The engine's own angle helper (its lookup-table atan2, ported as a direct formula), degrees.
     *  In (-180, 180]; a NaN input reads 0 as the engine's does. */
    static float angleDeg(float fromX, float fromY, float toX, float toY) {
        return lookupAtan2(toY - fromY, toX - fromX) * RAD2DEG;
    }

    /** The engine's lookup-table atan2 in radians, step for step: the quadrant fold to non-negative components,
     *  the larger one scaled onto 0..1023 ({@code 1f / (max * (1f / 1023f))}), both truncated to ints, the entry at
     *  {@code iy * 1024 + ix} (0 outside the table, as the engine's bound check), then the fold's offset and sign.
     *  The entry is computed where the engine reads it from its table. */
    static float lookupAtan2(float y, float x) {
        float offset;
        float sign;
        if (x < 0f) {
            if (y < 0f) {
                x = -x;
                y = -y;
                sign = 1f;
            } else {
                x = -x;
                sign = -1f;
            }
            offset = NEG_PI;
        } else {
            if (y < 0f) {
                y = -y;
                sign = -1f;
            } else {
                sign = 1f;
            }
            offset = 0f;
        }
        float scale = 1.0f / ((x < y ? y : x) * TABLE_STEP);
        int ix = (int) (x * scale);
        int iy = (int) (y * scale);
        int index = iy * TABLE_SIDE + ix;
        if (index < 0 || index >= TABLE_LEN) {
            return 0f;
        }
        return (tableEntry(index) + offset) * sign;
    }

    /** One entry of the engine's table: {@code (float) atan2(row / 1024f, col / 1024f)} at {@code row * 1024 + col}
     *  (an ix past 1023 lands on the next row's entry, as the engine's flat index does). */
    private static float tableEntry(int index) {
        int row = index / TABLE_SIDE;
        int col = index % TABLE_SIDE;
        return (float) Math.atan2((float) row / TABLE_SIDE, (float) col / TABLE_SIDE);
    }

    /** One candidate's verdict, the engine's order: the map test (inclusive), then each body (strict), stopping at
     *  the first blocker; every test made lowers {@code out[OUT_MARGIN]} to its |value|. Inputs are finite here. */
    private static boolean free(float x, float y, float ownRadius, float[] bodies, int bodyCount,
            float mapHalfW, float mapHalfH, float[] out) {
        note(out, Math.min(mapHalfW - Math.abs(x), mapHalfH - Math.abs(y)));
        if (x < -mapHalfW || x > mapHalfW || y < -mapHalfH || y > mapHalfH) {
            return false;
        }
        for (int i = 0; i < bodyCount; i++) {
            int o = i * BODY_STRIDE;
            float dx = x - bodies[o];
            float dy = y - bodies[o + 1];
            float dist = (float) Math.sqrt(dx * dx + dy * dy);
            float need = bodies[o + 2] + ownRadius;
            note(out, dist - need);
            if (dist < need) {
                return false;
            }
        }
        return true;
    }

    private static void note(float[] out, float signed) {
        float m = Math.abs(signed);
        if (m < out[OUT_MARGIN]) {
            out[OUT_MARGIN] = m;
        }
    }

    private static void blank(float[] out) {
        for (int i = 0; i < OUT_LEN; i++) {
            out[i] = Float.NaN;
        }
    }

    private static boolean finite(float a, float b, float c, float d) {
        return Float.isFinite(a) && Float.isFinite(b) && Float.isFinite(c) && Float.isFinite(d);
    }
}
