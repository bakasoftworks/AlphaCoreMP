package cc.starsector.client;

/**
 * Every number and predicate of the own-autofire stream, pure and game-free: no engine type, no
 * clock, no state. The stream is the server-delivered switch under which a seat's own autofire guns stop firing on the
 * kit's own guess and fire on the server's cue instead: the kit's real gun when it can (a native shot), else a drawn
 * copy. This class holds what both halves agree on: WHICH guns the stream may own ({@link #scope}), WHEN a held gun is
 * owned ({@link #autoOwned}), the bounds a hostile host meets (the age cap, the refire floor, the tag cap, the peek
 * walk), the tolerance a native shot's barrel may disagree by ({@link #bendCapDeg}) and the order a native shot is
 * refused in ({@link #preRead}). {@link OwnAutofireStreamLane} does every engine read and hands the values in, so each
 * row of this law runs without a game.
 *
 * <p>VALUE DOMAINS: a tick is a signed {@code long} off the wire and is never trusted to be small or non-negative
 * ({@link #NO_TICK} = none); every subtraction of two ticks here is overflow-safe. Angles are degrees; a non-finite
 * angle or distance never passes a test (fail closed).
 */
final class OwnAutofireStreamLaw {

    private OwnAutofireStreamLaw() {
    }

    /** "No tick": a floor that never accepted, a pin never written, a flip never seen. */
    static final long NO_TICK = Long.MIN_VALUE;

    // ---- the bounds -----------------------------------------------------------------------------------------------

    /** A server round older than this many snapshot labels is stale: never armed for a native shot, never drawn. */
    static final int AGE_CAP_LABELS = 12;
    /** The ballistic catch-up cap in seconds of flight a late drawn round may be advanced by ({@link #catchUpCapLabels}). */
    static final float CATCH_UP_CAP_SEC = 0.1f;
    /** The most queue entries one frame's peek looks at, whatever their kind. */
    static final int PEEK_WALK_MAX = 256;
    /** The most live round tags; at the cap nothing is armed and nothing is minted. */
    static final int MAX_TAGS = 65_536;
    /** The per-round row's own log budget, chars a second, and its bucket depth (one second of budget). */
    static final int ROUND_ROW_BUDGET_CHARS_PER_SEC = 131_072;
    static final int ROUND_ROW_BUCKET_DEPTH_CHARS = 131_072;
    /** A held gun whose own autofire says fire for this long with no server round on it is reported held silent. */
    static final float HELD_SILENT_SEC = 1f;
    /** How long an edge row stays open collecting the server rounds after it, in frame-time seconds. */
    static final float EDGE_AFTER_SEC = 1f;
    /** The most edge rows open at once; one more prints the oldest early. */
    static final int EDGE_OPEN_MAX = 32;

    // ---- the native bend ------------------------------------------------------------------------------------------

    /** The scale on the whole bend cap: 1 = exactly the two angles the engine itself lets a barrel disagree by. */
    static final float NATIVE_BEND_SCALE = 1f;
    /** The vanilla autofire's enter-fire tolerance is {@code toDegrees(0.75 x R / d)}: this is the 0.75. */
    static final float BEND_RADIUS_COEFF = 0.75f;
    /** Half of the gun's current spread and half of its extra AI arc count toward the cap: this is the 1/2. */
    static final float BEND_HALF = 0.5f;

    // ---- the refusal tokens of a native shot ----------------------------------------------------------------------

    static final String WHY_DISABLED = "disabled";
    static final String WHY_AMMO = "ammo";
    static final String WHY_REFUSED = "refused";
    static final String WHY_AIM = "aim";
    /** Not a pre-read: the answer itself faulted before any side effect. */
    static final String WHY_THREW = "threw";
    /** The kit-clock gate ({@link #cooldownRefuses}): more of the gun's own interval is still left to run than a
     *  cue's reset may cut. */
    static final String WHY_COOLDOWN = "cooldown";

    // ---- the edge tokens ------------------------------------------------------------------------------------------

    static final String EDGE_TOGGLE = "toggle";
    static final String EDGE_SELECT = "select";
    static final String EDGE_RESELECT = "reselect";
    static final String EDGE_VENT = "vent";
    static final String EDGE_HOLD_FIRE = "holdFire";
    static final String EDGE_OVERLOAD = "overload";
    static final String EDGE_PHASE_OUT = "phaseOut";
    static final String EDGE_SYSTEM_END = "systemEnd";
    static final String EDGE_WEAPON_DISABLE = "weaponDisable";
    static final String EDGE_RESPAWN = "respawn";
    static final String EDGE_ROUND_WRAP = "roundWrap";
    static final String EDGE_KNOB_FLIP = "knobFlip";
    static final String EDGE_ADMIT = "admit";
    static final String EDGE_HELD_SILENT = "held_silent";

    // ---- scope: which guns the stream may own ---------------------------------------------------------------------

    static final int FAIL_KIND = 1;
    static final int FAIL_CHARGE = 1 << 1;
    static final int FAIL_BURST = 1 << 2;
    static final int FAIL_EMP = 1 << 3;
    static final int FAIL_BARREL = 1 << 4;
    static final int FAIL_SPAWN = 1 << 5;
    static final int FAIL_COLLISION = 1 << 6;
    static final int FAIL_EVERY_FRAME = 1 << 7;
    static final int FAIL_ON_HIT = 1 << 8;
    static final int FAIL_ON_FIRE = 1 << 9;
    static final int FAIL_FUSE = 1 << 10;
    static final int FAIL_READ = 1 << 11;
    private static final String[] FAIL_TOKENS = {
        "kind", "charge", "burst", "emp", "barrel", "spawn", "collision", "everyFrame", "onHit", "onFire", "fuse",
        "read"};

    /**
     * One weapon's scope verdict with every clause's value, immutable. In scope = {@link #failMask} 0. A weapon that
     * is not a projectile gun carries {@link #FAIL_KIND} alone (its other clauses were never read); a weapon whose
     * reads faulted carries {@link #FAIL_READ} alone.
     */
    static final class Scope {
        /** A beam, a missile launcher or any other weapon with no projectile spec: out of scope, clauses unread. */
        static final Scope NOT_A_GUN = new Scope(false, Float.NaN, 0, Float.NaN, null, null, null, false, false,
                false, false, FAIL_KIND);
        /** The weapon's reads faulted: out of scope, fail closed. */
        static final Scope UNREAD = new Scope(false, Float.NaN, 0, Float.NaN, null, null, null, false, false, false,
                false, FAIL_READ);

        final boolean projectileGun;
        final float chargeTime;
        final int burstSize;
        final float empPerShot;
        final String barrelMode;
        final String spawnType;
        final String collisionClass;
        final boolean everyFrame;
        final boolean onHit;
        final boolean onFire;
        final boolean fuse;
        /** The OR of the {@code FAIL_*} bits of every clause that refused; 0 = in scope. */
        final int failMask;

        private Scope(boolean projectileGun, float chargeTime, int burstSize, float empPerShot, String barrelMode,
                String spawnType, String collisionClass, boolean everyFrame, boolean onHit, boolean onFire,
                boolean fuse, int failMask) {
            this.projectileGun = projectileGun;
            this.chargeTime = chargeTime;
            this.burstSize = burstSize;
            this.empPerShot = empPerShot;
            this.barrelMode = barrelMode;
            this.spawnType = spawnType;
            this.collisionClass = collisionClass;
            this.everyFrame = everyFrame;
            this.onHit = onHit;
            this.onFire = onFire;
            this.fuse = fuse;
            this.failMask = failMask;
        }

        boolean inScope() {
            return failMask == 0;
        }

        /** The refusing clauses as fixed tokens joined by {@code +}, or {@code -} when in scope. */
        String failTokens() {
            if (failMask == 0) {
                return "-";
            }
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < FAIL_TOKENS.length; i++) {
                if ((failMask & (1 << i)) != 0) {
                    if (b.length() > 0) {
                        b.append('+');
                    }
                    b.append(FAIL_TOKENS[i]);
                }
            }
            return b.toString();
        }
    }

    /**
     * The scope test of a PROJECTILE gun, every clause judged (none short-circuits, so the stamp row shows each).
     * In scope = no chargeup ({@code chargeTime <= 0}), a burst of exactly 1, no EMP ({@code empPerShot <= 0}), a
     * named barrel mode that is not {@code LINKED} (one round a shot), a spawn class of {@code BALLISTIC} or
     * {@code BALLISTIC_AS_BEAM} (never {@code PLASMA}), a named collision class that is not
     * {@code HITS_SHIPS_AND_ASTEROIDS}, and no everyFrame / onHit / onFire plugin and no fuse. WHY each: the stream
     * replays ONE round per server cue and puts back nothing but the round, so a gun whose shot is a charge, a
     * burst, a volley, a plugin's side effect or an EMP write is left on today's path. A NaN number fails its
     * clause; a null or blank name fails its clause (an unreadable gun is never owned).
     *
     * @param barrelMode     the barrel mode's enum name, or null
     * @param spawnType      the projectile spawn type's enum name, or null
     * @param collisionClass the projectile collision class's enum name, or null
     */
    static Scope scope(float chargeTime, int burstSize, float empPerShot, String barrelMode, String spawnType,
            String collisionClass, boolean everyFrame, boolean onHit, boolean onFire, boolean fuse) {
        int fail = 0;
        if (!(chargeTime <= 0f)) {
            fail |= FAIL_CHARGE;
        }
        if (burstSize != 1) {
            fail |= FAIL_BURST;
        }
        if (!(empPerShot <= 0f)) {
            fail |= FAIL_EMP;
        }
        if (blank(barrelMode) || "LINKED".equalsIgnoreCase(barrelMode.trim())) {
            fail |= FAIL_BARREL;
        }
        if (!"BALLISTIC".equals(spawnType) && !"BALLISTIC_AS_BEAM".equals(spawnType)) {
            fail |= FAIL_SPAWN;
        }
        if (blank(collisionClass) || "HITS_SHIPS_AND_ASTEROIDS".equals(collisionClass)) {
            fail |= FAIL_COLLISION;
        }
        if (everyFrame) {
            fail |= FAIL_EVERY_FRAME;
        }
        if (onHit) {
            fail |= FAIL_ON_HIT;
        }
        if (onFire) {
            fail |= FAIL_ON_FIRE;
        }
        if (fuse) {
            fail |= FAIL_FUSE;
        }
        return new Scope(true, chargeTime, burstSize, empPerShot, barrelMode, spawnType, collisionClass, everyFrame,
                onHit, onFire, fuse, fail);
    }

    /**
     * Whether a projectile spec carries an ORIGINAL onFire plugin. The kit names its own emitter on every
     * projectile spec, so the spec's class name alone says nothing: an original is one the kit wrapped
     * ({@code wrapsOriginal}, a table read) or one the kit left in place (a name that is neither blank nor the
     * kit's emitter).
     */
    static boolean hasOnFire(boolean wrapsOriginal, String onFireClassName, String emitterClassName) {
        return wrapsOriginal || (!blank(onFireClassName) && !onFireClassName.equals(emitterClassName));
    }

    static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    // ---- the one ownership predicate ------------------------------------------------------------------------------

    /**
     * A gun is the stream's this frame iff its group is autofiring and is not the selected group: selection takes
     * hand control while the toggle still reads true, so a selected group is never held. The same test the fire
     * declaration skips an autofire shot by, and the complement of "this shot is trigger-fired input".
     */
    static boolean autoOwned(boolean autofiring, boolean selected) {
        return autofiring && !selected;
    }

    // ---- the refire floor -----------------------------------------------------------------------------------------

    /**
     * The fewest ticks between two accepted server rounds of one mount: {@code max(1, floor(interval / 2 / timeMult
     * x tps))}, interval = the gun's refire delay over its rate-of-fire multiplier. WHY half: a real gun cannot
     * fire twice inside its own interval, and half of it leaves room for tick quantisation on both sides. A
     * non-positive or non-finite delay, or a non-positive tick rate, gives the minimum 1; a non-positive or
     * non-finite multiplier counts as 1.
     *
     * @return the floor in ticks, {@code 1..Integer.MAX_VALUE}
     */
    static int floorTicks(float cooldownSec, float rofMult, float timeMult, int tps) {
        if (!(cooldownSec > 0f) || Float.isInfinite(cooldownSec) || tps <= 0) {
            return 1;
        }
        double rof = rofMult > 0f && !Float.isInfinite(rofMult) ? rofMult : 1d;
        double time = timeMult > 0f && !Float.isInfinite(timeMult) ? timeMult : 1d;
        double ticks = Math.floor(cooldownSec / rof / 2d / time * tps);
        if (!(ticks >= 1d)) {
            return 1;
        }
        return ticks >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) ticks;
    }

    /**
     * The floor's verdict on a round never judged before: refused = at or below the last accepted tick (a second
     * round of one tick, or an older one), or fewer than {@code floorTicks} above it. The accepted tick therefore
     * only ever rises, so no tick a host sends can lower the floor. {@code lastAcceptedTick} {@link #NO_TICK} =
     * nothing accepted yet: accepted.
     */
    static boolean floorRefuses(long evTick, long lastAcceptedTick, int floorTicks) {
        if (lastAcceptedTick == NO_TICK) {
            return false;
        }
        if (evTick <= lastAcceptedTick) {
            return true;
        }
        long gap = evTick - lastAcceptedTick;
        return gap >= 0 && gap < floorTicks; // a wrapped gap is a huge one: past any floor
    }

    /**
     * The share of a gun's own refire interval a cue's reset may cut, at most: the same half the refire floor
     * ({@link #floorTicks}) keeps between two accepted rounds, counted there in the host's ticks and here on the
     * kit's own engine clock.
     */
    static final float COOLDOWN_GATE_FRACTION = 0.5f;

    /**
     * The kit-clock gate of a native shot, asked after the pre-reads
     * ({@link #preRead}) and before the engine's reset. Refused = more than {@link #COOLDOWN_GATE_FRACTION} of the
     * gun's own refire interval is still left to run. WHY: the refire floor counts the HOST's tick labels, so a
     * host that spaces its labels could otherwise have the reset fire the real gun once a frame. This test reads
     * only the kit's own gun: whatever labels arrive, a reset comes no sooner than the rest of the interval after
     * the gun's last shot, so the gun fires at most {@code 1 / (1 - COOLDOWN_GATE_FRACTION)} times its own rate
     * (twice, at one half).
     *
     * <p>The inputs are the engine's own three reads of one gun. For a projectile gun the engine scales the time
     * left by the same base refire delay {@code getCooldown()} returns, so their ratio is the share of the cooldown
     * not yet run; the gun's rate-of-fire multiplier and the ship's time multiplier speed that clock up and leave
     * the ratio alone. The engine reads no time left in the advance a gun fires in (its cooldown clock starts at
     * the next one) while {@code isFiring()} already reads true there.
     * <ul>
     * <li>not firing and no time left (0, negative or NaN): the gun is idle, never refused;</li>
     * <li>firing and no time left: the gun fired in its last advance and its cooldown has not started, or the read
     * is unusable: the whole interval is ahead, refused;</li>
     * <li>time left and no usable interval (NaN, zero, negative or infinite): no share can be formed, refused
     * (fail closed: the gun still fires at its own rate);</li>
     * <li>else refused iff the time left is more than the fraction of the interval (an infinite time left is).</li>
     * </ul>
     *
     * @param firing               the engine's {@code isFiring()}: the gun is anywhere but idle
     * @param cooldownRemainingSec the engine's {@code getCooldownRemaining()}, seconds on the base delay's scale
     * @param cooldownSec          the engine's {@code getCooldown()}, the gun's base refire delay in seconds
     */
    static boolean cooldownRefuses(boolean firing, float cooldownRemainingSec, float cooldownSec) {
        if (!(cooldownRemainingSec > 0f)) {
            return firing;
        }
        if (!(cooldownSec > 0f) || Float.isInfinite(cooldownSec)) {
            return true;
        }
        return cooldownRemainingSec > COOLDOWN_GATE_FRACTION * cooldownSec;
    }

    // ---- age --------------------------------------------------------------------------------------------------------

    /**
     * A round's age in snapshot labels: {@code snapTick - evTick}, a negative clamped to 0 (a round ahead of the
     * applied snapshot is not old) and a wrapped difference read as the oldest age there is.
     *
     * @return {@code 0..Long.MAX_VALUE}
     */
    static long ageLabels(long snapTick, long evTick) {
        if (evTick >= snapTick) {
            return 0L;
        }
        long age = snapTick - evTick;
        return age < 0 ? Long.MAX_VALUE : age;
    }

    /** Past the age cap: not drawn. */
    static boolean stale(long ageLabels) {
        return ageLabels > AGE_CAP_LABELS;
    }

    /** The peek's age gate: a cue already past the age cap at the peek is never armed (the draw side refuses it). */
    static boolean peekStale(long snapTick, long evTick) {
        return stale(ageLabels(snapTick, evTick));
    }

    /** The ballistic catch-up cap in labels: {@code floor(0.1 s x tps)}, 0 for a non-positive rate. */
    static int catchUpCapLabels(int tps) {
        return tps <= 0 ? 0 : (int) Math.floor((double) CATCH_UP_CAP_SEC * tps);
    }

    // ---- the flux pin -----------------------------------------------------------------------------------------------

    /**
     * Whether the last own-flux pin already holds this round's cost: the pin is an absolute write of the server's
     * flux at {@code lastPinTick}, so a round at or below that tick is inside it and the engine's own deduct would
     * count it twice.
     */
    static boolean pinCovers(long lastPinTick, long evTick) {
        return lastPinTick != NO_TICK && lastPinTick >= evTick;
    }

    // ---- tags -------------------------------------------------------------------------------------------------------

    static boolean tagRoom(int liveTags) {
        return liveTags < MAX_TAGS;
    }

    // ---- held silent ------------------------------------------------------------------------------------------------

    /**
     * The gun's refire interval in wall seconds: its refire delay over its rate-of-fire multiplier and the ship's
     * time multiplier ({@link #floorTicks}'s three reads, the same sanitising). A non-positive or non-finite
     * delay = 0.
     */
    static float intervalSec(float cooldownSec, float rofMult, float timeMult) {
        if (!(cooldownSec > 0f) || Float.isInfinite(cooldownSec)) {
            return 0f;
        }
        double rof = rofMult > 0f && !Float.isInfinite(rofMult) ? rofMult : 1d;
        double time = timeMult > 0f && !Float.isInfinite(timeMult) ? timeMult : 1d;
        return (float) (cooldownSec / rof / time);
    }

    /**
     * The silence a held mount must show before it is reported: {@link #HELD_SILENT_SEC} plus the gun's own
     * refire interval (a non-finite or non-positive one adds nothing). WHY the interval:
     * the vanilla verdict says fire through a cooldown and a server round restarts the
     * clock, so on the flat second a healthy gun slower than 1 s was reported once a cycle. One whole interval of
     * grace makes the report mean "a round is overdue", on the native and the spawn path alike.
     */
    static float heldSilentLimitSec(float intervalSec) {
        return HELD_SILENT_SEC + (intervalSec > 0f && !Float.isInfinite(intervalSec) ? intervalSec : 0f);
    }

    static boolean heldSilent(float silentSec, float limitSec) {
        return silentSec >= limitSec;
    }

    // ---- the native bend --------------------------------------------------------------------------------------------

    /**
     * The unsigned shortest arc between the kit's barrel and the server's, degrees {@code 0..180}; NaN when either
     * angle is not finite (the server's mount angle may be NaN on the wire).
     */
    static float bendDeg(float currAngleDeg, float aimFacingDeg) {
        if (!finite(currAngleDeg) || !finite(aimFacingDeg)) {
            return Float.NaN;
        }
        float d = (currAngleDeg - aimFacingDeg) % 360f;
        if (d > 180f) {
            d -= 360f;
        } else if (d < -180f) {
            d += 360f;
        }
        return Math.abs(d);
    }

    /**
     * The most a native shot's barrel may disagree with the server's, degrees: {@code scale x (spread / 2 +
     * toDegrees(0.75 x R / d) + extraArc / 2)} = the gun's own scatter half-angle plus the vanilla autofire's own
     * enter-fire tolerance, the two angles by which the engine itself lets a barrel be off. {@code targetRadius} 0
     * = no target (that term is 0); {@code distance} is floored at 1; a negative spread, radius or arc counts as 0.
     *
     * @return the cap {@code >= 0}, or NaN when any input is not finite
     */
    static float bendCapDeg(float currSpreadDeg, float targetRadius, float distance, float extraArcForAiDeg) {
        if (!finite(currSpreadDeg) || !finite(targetRadius) || !finite(distance) || !finite(extraArcForAiDeg)) {
            return Float.NaN;
        }
        float spread = Math.max(0f, currSpreadDeg);
        float radius = Math.max(0f, targetRadius);
        float d = Math.max(1f, distance);
        float extra = Math.max(0f, extraArcForAiDeg);
        return NATIVE_BEND_SCALE * (spread * BEND_HALF
                + (float) Math.toDegrees(BEND_RADIUS_COEFF * radius / d) + extra * BEND_HALF);
    }

    /** Native iff the bend is within a finite cap; a NaN bend or a non-finite cap is never native. */
    static boolean nativeBend(float bendDeg, float bendCapDeg) {
        return finite(bendCapDeg) && bendDeg <= bendCapDeg;
    }

    // ---- the pre-reads ----------------------------------------------------------------------------------------------

    /**
     * The order a native shot is refused in, all of it BEFORE any side effect: a disabled gun; an empty magazine
     * (a true answer there would play the dry-fire click); hold fire (either flag), phased, overloaded or venting,
     * or less flux available than the shot costs; a barrel outside the bend cap. WHY before: the engine's own
     * refusals sit after the answer, where the gun's reset would already have run.
     *
     * @return the refusal token ({@link #WHY_DISABLED}, {@link #WHY_AMMO}, {@link #WHY_REFUSED}, {@link #WHY_AIM}),
     *         or null = fire natively
     */
    static String preRead(boolean disabled, boolean usesAmmo, int ammo, boolean holdFire, boolean holdFireOneFrame,
            boolean phased, boolean overloadedOrVenting, float fluxAvailable, float fluxCost, float bendDeg,
            float bendCapDeg) {
        if (disabled) {
            return WHY_DISABLED;
        }
        if (usesAmmo && ammo <= 0) {
            return WHY_AMMO;
        }
        if (holdFire || holdFireOneFrame || phased || overloadedOrVenting || !(fluxAvailable >= fluxCost)) {
            return WHY_REFUSED;
        }
        if (!nativeBend(bendDeg, bendCapDeg)) {
            return WHY_AIM;
        }
        return null;
    }

    private static boolean finite(float v) {
        return !Float.isNaN(v) && !Float.isInfinite(v);
    }
}
