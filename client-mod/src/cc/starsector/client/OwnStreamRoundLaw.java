package cc.starsector.client;

import cc.starsector.client.OwnAutofireStreamLane.CueState;
import org.lwjgl.util.vector.Vector2f;

/**
 * The round half's laws and tokens, pure: no engine type but a vector, no clock, no
 * state. VALUE DOMAINS: a tick or label is a signed {@code long} off the wire, never trusted small; an age is
 * {@code 0..Long.MAX_VALUE} labels; distances are world su; a non-finite input never moves a round.
 *
 * <p>WHY a file of its own: {@link OwnAutofireStreamLane} is long and
 * is read in slices, while these laws are pure and read whole on their own.
 */
final class OwnStreamRoundLaw {

    private OwnStreamRoundLaw() {
    }

    /** The most native rounds that may wait for their event at once (the peek's own walk bound). */
    static final int BORN_MAX = OwnAutofireStreamLaw.PEEK_WALK_MAX;
    /** The most answered-true cues the peek's memory keeps at once (one walk's worth); at it nothing is armed. */
    static final int ANSWERED_MAX = OwnAutofireStreamLaw.PEEK_WALK_MAX;

    static final String ROW_PREFIX = "predict own-stream round ";
    static final String CENSUS_PREFIX = "predict own-stream round census dropped=";
    static final String NONE = "-";

    static final String SRC_LOCAL = "local";
    static final String SRC_NATIVE = "native";
    static final String SRC_PREFLIP = "preflip";
    static final String SRC_SPAWN = "spawn";

    static final String SKIP_STALE = "stale";
    static final String SKIP_SCOPE = "scope";
    static final String SKIP_UNWRAPPED = "unwrapped";
    static final String SKIP_FLOOR = "floor";
    static final String SKIP_TAG = "tag";
    static final String SKIP_ORPHAN = "orphan";
    /** A fault consumed a taken event before any round of it existed; the presenter's token for its own throw
     *  reads the same. */
    static final String SKIP_THREW = "threw";

    static final String WHY_MODE = "mode";
    static final String WHY_PIN = "pin";
    static final String WHY_SECOND = "second";
    static final String WHY_LATE = "late";
    static final String WHY_UNASKED = "unasked";
    static final String WHY_ENGINE_REFUSED = "engineRefused";
    static final String WHY_TAG = "tag";
    static final String WHY_STALE = "stale";
    /** The arm walk left the event for the flip-window pair and the pair did not form at the drain. */
    static final String WHY_PREFLIP = "preflip";
    /** The answered-cue memory was full at the peek: nothing was armed. */
    static final String WHY_KEPT_FULL = "keptFull";

    static final String FLUX_NATIVE = "native";
    static final String FLUX_NATIVE_DUP = "native-dup";
    static final String FLUX_ADDED = "added";
    static final String FLUX_SKIPPED = "skipped";
    static final String FLUX_REFUSED = "refused";

    static final byte PEEK_NONE = 0;
    static final byte PEEK_ARMED = 1;
    static final byte PEEK_SECOND = 2;
    static final byte PEEK_PIN = 3;
    static final byte PEEK_TAG = 4;
    static final byte PEEK_STALE = 5;
    static final byte PEEK_FLOOR = 6;
    static final byte PEEK_PREFLIP = 7;
    static final byte PEEK_KEPT_FULL = 8;

    /**
     * The flip window's bound, the ONE value both the drain's pair and
     * the arm walk's question pass to the pairing ledger: a pending local recorded BELOW it is a round the kit
     * fired on its own before the switch came on. It is the flip's label plus one, so a local AT the flip's
     * label is inside. WHY inclusive: the flip's label is the published snapshot's at the peek, a local's is
     * the applied snapshot's at its record, and applied never leads published; a round fired before the flip
     * reads the flip's own label whenever no snapshot was published in between.
     *
     * @param onTick the label at the last flip to on, any signed long;
     *               {@link OwnAutofireStreamLaw#NO_TICK} = none
     * @return {@code Long.MIN_VALUE} for no flip (no local qualifies), {@code Long.MAX_VALUE} for itself (every
     *         local qualifies; no overflow), else {@code onTick + 1}
     */
    static long preflipBelow(long onTick) {
        if (onTick == OwnAutofireStreamLaw.NO_TICK) {
            return Long.MIN_VALUE;
        }
        return onTick == Long.MAX_VALUE ? Long.MAX_VALUE : onTick + 1L;
    }

    /**
     * The round sweep's age test: the event is past the age cap at the last peek label
     * (the peek's own gate, {@link OwnAutofireStreamLaw#peekStale}), so the peek never arms it again and the
     * draw refuses it. False when the last peek read no label.
     *
     * @param lastPeekTick the last peek's snapshot label (signed), or {@link OwnAutofireStreamLaw#NO_TICK}
     * @param evTick       the event's tick (signed)
     */
    static boolean sweepAged(long lastPeekTick, long evTick) {
        return lastPeekTick != OwnAutofireStreamLaw.NO_TICK
                && OwnAutofireStreamLaw.peekStale(lastPeekTick, evTick);
    }

    /** Whether a fault in the drain owes the {@code skip=threw} row: the event was
     *  taken and no round of it existed yet. */
    static boolean threwRowOwed(boolean taken, boolean roundExists) {
        return taken && !roundExists;
    }

    /** The age cap of a round's kind, labels: the stream's age cap for a ray, the catch-up cap for a
     *  ballistic round. */
    static long ageCapLabels(boolean ray, int tps) {
        return ray ? OwnAutofireStreamLaw.AGE_CAP_LABELS : OwnAutofireStreamLaw.catchUpCapLabels(tps);
    }

    /** The labels of age one write applies: {@code min(age, the cap of the kind)}, a negative age = 0. */
    static long ageApplied(long ageLabels, boolean ray, int tps) {
        return Math.min(Math.max(0L, ageLabels), ageCapLabels(ray, tps));
    }

    /** Whether the write places the round AT its cap, short of its true age. */
    static boolean ageClamped(long ageLabels, boolean ray, int tps) {
        return ageLabels > ageCapLabels(ray, tps);
    }

    /** The tag's draw label: the event's tick plus the labels applied ({@code >= 0}); a sum that would wrap
     *  reads as the latest label there is. */
    static long drawLabel(long evTick, long appliedLabels) {
        long label = evTick + Math.max(0L, appliedLabels);
        return label < evTick ? Long.MAX_VALUE : label;
    }

    /**
     * The labels a round has flown on its own since its spawn:
     * {@code round(elapsedSec x tps)}, {@code >= 0}. 0 for an elapsed time that is NaN, negative or infinite
     * and for a non-positive rate.
     */
    static long flownLabels(float elapsedSec, int tps) {
        if (!(elapsedSec >= 0f) || Float.isInfinite(elapsedSec) || tps <= 0) {
            return 0L;
        }
        return Math.round((double) elapsedSec * tps);
    }

    /**
     * The labels one write MOVES a round by: {@link #ageApplied} less the labels it
     * already flew on its own (a negative count reads 0), never below 0. So own flight plus the write stays
     * within the cap of the kind, and a round that flew past it is not moved back.
     */
    static long ageWritten(long ageLabels, boolean ray, int tps, long flownLabels) {
        return Math.max(0L, ageApplied(ageLabels, ray, tps) - Math.max(0L, flownLabels));
    }

    /**
     * The tag's draw label of a round that flew {@code flownLabels} on its own and was
     * then moved by {@code writtenLabels} (a negative count of either reads 0): the label its place matches.
     * A sum that would wrap reads as the latest label there is.
     */
    static long drawLabelFlown(long evTick, long flownLabels, long writtenLabels) {
        long placed = Math.max(0L, flownLabels) + Math.max(0L, writtenLabels);
        return drawLabel(evTick, placed < 0L ? Long.MAX_VALUE : placed);
    }

    /**
     * One late ray as {@link #ageRay} drives it: the engine's own fade read, the
     * head's place and the ray's own engine step. WHY an interface: these laws name no engine type; the one class
     * that reaches the engine's ray is {@link MovingRayAgeStep}.
     */
    interface RayStep {
        /** Whether the ray takes no further step: its fade has begun, or it already dealt its damage. */
        boolean fading();

        /** The head's world x, su. */
        float headX();

        /** The head's world y, su. */
        float headY();

        /** The ray's own engine step over {@code dtSec} seconds ({@code > 0}, finite). */
        void advance(float dtSec);
    }

    /**
     * Ages a late ray by its OWN engine step: {@code advance(1 / tps)} once a
     * label. This law writes no ray end and no clock: whatever a step moves, the engine moved.
     *
     * <p>THE COUNT is {@code min(labels, AGE_CAP_LABELS)}, cut short by two stops that are each tested BEFORE every
     * step: the engine's fade ({@link RayStep#fading}), and the head's travel since its first read reaching
     * {@code rangeU} (a head that reads NaN stops too). The cap is held here, whatever a caller passes, so one call
     * never takes more than {@link OwnAutofireStreamLaw#AGE_CAP_LABELS} steps. No wire speed or bearing enters the
     * count (each step's head travel on a presented or own-stream copy still carries the wire speed through the
     * spawn's inherited velocity).
     *
     * <p>FAIL CLOSED: 0 steps for a null step, no labels, no tick rate, or a range that is NaN, non-positive or
     * infinite, and for a missing holder (a throw could not be handed back). A {@link Throwable} out of the step
     * never escapes: it ends the loop, the steps already taken are returned, and it is handed back in
     * {@code threw[0]} for the caller to announce.
     *
     * @param labels the labels of age to apply, a signed {@code long}; {@code <= 0} = none
     * @param tps    the served tick rate; {@code <= 0} = no age
     * @param rangeU the round's own weapon range as the caller reads it, su
     * @param threw  a one-slot holder, required: cleared at entry, then set to the throwable that ended the loop
     * @return the steps taken, {@code 0..AGE_CAP_LABELS}: the labels the caller books
     */
    static long ageRay(RayStep step, long labels, int tps, float rangeU, Throwable[] threw) {
        if (threw == null || threw.length == 0) {
            return 0L;
        }
        threw[0] = null;
        if (step == null || labels <= 0L || tps <= 0 || !(rangeU > 0f) || Float.isInfinite(rangeU)) {
            return 0L;
        }
        long bound = Math.min(labels, (long) OwnAutofireStreamLaw.AGE_CAP_LABELS);
        float dt = 1f / (float) tps;
        long steps = 0L;
        try {
            float x0 = step.headX();
            float y0 = step.headY();
            while (steps < bound) {
                if (step.fading() || !(Math.hypot(step.headX() - x0, step.headY() - y0) < rangeU)) {
                    break;
                }
                step.advance(dt);
                steps++;
            }
        } catch (Throwable t) {
            threw[0] = t;
        }
        return steps;
    }

    /** {@code loc += vel x applied / tps}. False = nothing moved (a null vector, nothing applied, no rate). */
    static boolean advanceBallistic(Vector2f loc, Vector2f vel, long appliedLabels, int tps) {
        if (loc == null || vel == null || appliedLabels <= 0L || tps <= 0) {
            return false;
        }
        float sec = appliedLabels * (1f / (float) tps);
        loc.set(loc.x + vel.x * sec, loc.y + vel.y * sec);
        return true;
    }

    /** A round's distance to the wire muzzle, su; NaN when the wire muzzle may not steer a body. */
    static float muzzleGapU(float x, float y, float muzzleX, float muzzleY, boolean muzzleUsable) {
        return muzzleUsable ? (float) Math.hypot(x - muzzleX, y - muzzleY) : Float.NaN;
    }

    /** The cached wire autofire flag of one own mount: bit {@code mount} of the mask, or -1 for a mount the
     *  64-bit mask cannot hold. */
    static int afSnap(long serverAfMountMask, int mount) {
        return mount < 0 || mount >= 64 ? -1 : (int) (serverAfMountMask >>> mount & 1L);
    }

    /** An own autofire event older than the last flip to off, met with the switch off. */
    static boolean postflip(long evTick, long offTick) {
        return offTick != OwnAutofireStreamLaw.NO_TICK && evTick < offTick;
    }

    /** Whether a gun that answered true has left idle: it fired (or is firing). */
    static boolean leftIdle(boolean firing, float cooldownRemaining) {
        return firing || cooldownRemaining > 0f;
    }

    static String nativeFlux(boolean pinCovers) {
        return pinCovers ? FLUX_NATIVE_DUP : FLUX_NATIVE;
    }

    /** A flux cost the soft add may take: finite and not negative (a negative add would drain flux). */
    static boolean fluxCostUsable(float cost) {
        return cost >= 0f && !Float.isInfinite(cost);
    }

    /** The row token of an own autofire round on a mount the stream does not own while on. */
    static String unownedSkip(boolean inScope) {
        return inScope ? SKIP_UNWRAPPED : SKIP_SCOPE;
    }

    /** Frames a second from one frame's dt; 0 for a dt that is not positive and finite. */
    static int fps(float dtSec) {
        return dtSec > 0f && !Float.isInfinite(dtSec) ? Math.round(1f / dtSec) : 0;
    }

    /**
     * Why a taken event is spawned instead of fired natively. {@code spawn} mode: {@link #WHY_MODE}. Else by
     * the last peek's verdict: armed and refused by a pre-read = the door's own token; armed, answered true
     * and the gun stayed idle = {@link #WHY_ENGINE_REFUSED}; armed and never asked = {@link #WHY_UNASKED};
     * not armed = the peek's reason ({@link #WHY_SECOND}, {@link #WHY_PIN}, {@link #WHY_TAG},
     * {@link #WHY_STALE}, {@link #WHY_PREFLIP}, {@link #WHY_KEPT_FULL}); never judged by the peek =
     * {@link #WHY_LATE}.
     *
     * @param state   the cue's state, or null = no cue
     * @param cueWhy  the cue's refusal token, or null
     */
    static String spawnWhy(boolean spawnMode, byte peekVerdict, CueState state, String cueWhy) {
        if (spawnMode) {
            return WHY_MODE;
        }
        switch (peekVerdict) {
            case PEEK_ARMED:
                if (state == CueState.REFUSED) {
                    return cueWhy == null ? OwnAutofireStreamLaw.WHY_REFUSED : cueWhy;
                }
                return state == CueState.ANSWERED_TRUE ? WHY_ENGINE_REFUSED : WHY_UNASKED;
            case PEEK_SECOND:
                return WHY_SECOND;
            case PEEK_PIN:
                return WHY_PIN;
            case PEEK_TAG:
                return WHY_TAG;
            case PEEK_STALE:
                return WHY_STALE;
            case PEEK_PREFLIP:
                return WHY_PREFLIP;
            case PEEK_KEPT_FULL:
                return WHY_KEPT_FULL;
            default:
                return WHY_LATE;
        }
    }

    /**
     * One round row into {@code b} (cleared first). {@code skip} non-null = a wire round NOT drawn and why;
     * else {@code src} = what drew it. Every value is a number or a fixed token: no player text.
     *
     * @param gapU    muzzle gap su, NaN = none
     * @param afSnap  the cached wire autofire flag, 0 / 1 / -1
     * @param forced  1 / 0, or negative = not a native shot
     * @param bendDeg the kit barrel against the server's mount angle, NaN = unread
     */
    static StringBuilder roundRow(StringBuilder b, String src, String skip, long evTick, long age, int mount,
            float gapU, int afSnap, String why, int forced, float bendDeg, float bendCap, int fps,
            boolean isLong, boolean ageClamp, String flux) {
        b.setLength(0);
        b.append(ROW_PREFIX);
        if (skip != null) {
            b.append("skip=").append(skip);
        } else {
            b.append("src=").append(src);
        }
        b.append(" evTick=").append(evTick).append(" age=").append(age).append(" mount=").append(mount)
                .append(" gap=");
        fixed2(b, gapU);
        b.append(" afSnap=").append(afSnap).append(" why=").append(why == null ? NONE : why).append(" forced=");
        if (forced < 0) {
            b.append(NONE);
        } else {
            b.append(forced);
        }
        b.append(" bendDeg=");
        fixed2(b, bendDeg);
        b.append(" bendCap=");
        fixed2(b, bendCap);
        b.append(" fps=").append(fps).append(" long=").append(isLong ? 1 : 0).append(" ageClamp=")
                .append(ageClamp ? 1 : 0).append(" flux=").append(flux == null ? NONE : flux);
        return b;
    }

    /** The switch-off row of an own autofire round on a mount in scope: what the round row carries that
     *  needs no stream. */
    static StringBuilder localRow(StringBuilder b, long evTick, long age, int mount, int afSnap) {
        b.setLength(0);
        b.append(ROW_PREFIX).append("src=").append(SRC_LOCAL).append(" evTick=").append(evTick)
                .append(" age=").append(age).append(" mount=").append(mount).append(" afSnap=").append(afSnap);
        return b;
    }

    /** Two decimals, no allocation; a value that is not finite prints {@link #NONE}. */
    private static void fixed2(StringBuilder b, float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) {
            b.append(NONE);
            return;
        }
        long c = Math.round((double) v * 100d);
        if (c < 0L) {
            b.append('-');
            c = -c;
        }
        b.append(c / 100L).append('.');
        long frac = c % 100L;
        if (frac < 10L) {
            b.append('0');
        }
        b.append(frac);
    }
}
