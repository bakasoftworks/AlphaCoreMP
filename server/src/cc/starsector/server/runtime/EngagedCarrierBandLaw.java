package cc.starsector.server.runtime;

/**
 * THE ENGAGED-CARRIER ZERO-FLUX BAND: the ONE pure law both JVMs read.
 *
 * Bundled into the mod jar like {@link TerrainStatLaw} (B-legal by
 * construction: floats in, floats out; no I/O, no reflection, no engine types).
 *
 * <p><b>Engine law</b>, every step
 * for a ship with launch bays whose fighters are NOT pulled back and that is not overloaded or
 * venting: {@code B = ZERO_FLUX_LEVEL·0.01·max + dt·diss + min(100, 0.01·max)}; iff
 * {@code curr < B}: {@code curr < 0.95·B} ⇒ {@code increaseFlux(3·dt·diss)}, a POSITIVE add that
 * zeroes the elite boost timer (the boost is then off for at least 1 s), else
 * {@code setCurrFlux(B ± 3·rand)}, which resets nothing. Then the flux tracker dissipates
 * {@code dt·diss}. So after an in-band snap the next step reads {@code F ± 3}, F =
 * {@link #bandFloor} (B without its dt term), and ADDS iff that is under 0.95 of the NEXT step's
 * band: a pure step-size artefact (threshold = 19·diss / F steps a second; about 82 for an
 * all-skills Astral, so a stock 60 fps client and a 60 Hz serve both sit on the losing side).
 *
 * <p><b>Two appliers, one law.</b> The SERVER lifts BEFORE its engine step and knows that step:
 * {@link #needsPreSnap} + {@link #preSnapValue} on {@code engageBand(.., tickDt, ..)} (the
 * bridge's {@code EngagedCarrierBandSnap}). The CLIENT's plugin runs AFTER {@code Ship.advance}
 * and cannot know the next frame's step (the loop computes it later, in whole milliseconds), so
 * it evaluates the SAME predicate on the band of the LONGEST step the engine can hand a ship on
 * its NEXT advance, {@link #postStepMaxDt}: the engine's clamp times the step scale applied now
 * (the engine time mult times the {@code combatSpeedMult} scalar), capped at the rails' product
 * {@link #POST_STEP_MAX_DT}: {@link #postStepLiftDue} + {@link #postStepLiftValue}. A value
 * lifted there is at or above the add line of every shorter step, so the own carrier never takes
 * the artefact add at any frame rate, hitch or host sim speed: what the server does at its fixed
 * tick. Price, disclosed: an engaged carrier's local soft flux rides up to
 * {@code 0.975·diss·postStepMaxDt} above the floor: about 0.2 % of max flux on an Astral at a
 * step scale of 1, about 0.8 % at the rails (the first cut paid the rails' price on every frame:
 * its +127-147 flux made a local vent about 62 ms longer, and the UP vent bit then drove 3-4
 * server vent re-presses a vent). Inside the own-flux pin's 2 % dead band on
 * the roster's hulls. A hull whose floor already clears the longest step's
 * add line is never due: the law is inert where the artefact cannot occur.
 */
public final class EngagedCarrierBandLaw {
    /** Engine constant: below this fraction of the band the engine ADDS flux (resets the timer). */
    public static final float ADD_LINE_FRACTION = 0.95f;
    /** A lift lands here (fraction of B): inside {@code [0.95·B, B)} with ±2.5 % of B to spare. */
    public static final float PRE_SNAP_FRACTION = 0.975f;
    /** Lower bound slack under the floor: the engine's ±3 snap jitter + 1 unit float. */
    public static final float BAND_EXIT_MARGIN = 4f;
    /** Vanilla default of {@code Helmsmanship.ZERO_FLUX_LEVEL} (a public mutable static: the client applier reads it on each call, the server's once, at its Api bind). */
    public static final float DEFAULT_ZERO_FLUX_LEVEL = 1.0f;
    /**
     * The engine's clamp on a frame's raw step, seconds = {@code CombatEngine.MAX_STEP}.
     *
     */
    public static final float ENGINE_MAX_STEP = 1.0f / 30.0f;
    /** The clock servo's top rail on its measured target = {@code ClockServoLaw.SERVO_MAX_MULT} (client tree). */
    public static final float SERVO_MULT_RAIL = 2.0f;
    /**
     * The announced host sim speed's top rail = {@code AwsdSnapshotCodec.SIM_SPEED_PERMILLE_MAX}
     * / 1000. The servo commands {@code target * S} with S OUTSIDE its clamp.
     *
     */
    public static final float SIM_SPEED_RAIL = 2.0f;
    /**
     * The longest step a client engine hands a ship, seconds = the three rails' product, 4/30:
     * the frame's raw step is clamped at {@link #ENGINE_MAX_STEP}, then scaled by the engine
     * time mult, which the clock servo commands at up to {@link #SERVO_MULT_RAIL} times the
     * host's announced sim speed (at most {@link #SIM_SPEED_RAIL}); a ship's own time mult above
     * 1 adds passes, never a longer one. The first
     * cut (2/30) left the sim speed out: past 0.0745 s an astral_Flash re-took the
     * add. A lane that moves a rail re-derives this: the server rows pin the sim-speed rail and
     * the product, the client smoke row the servo rail. It is the CAP and the fallback of
     * {@link #postStepMaxDt}; a {@code combatSpeedMult} settings scalar the player edited (stock
     * 1; the engine multiplies it in after the time mult)
     * rides that method's step scale, under this cap.
     */
    public static final float POST_STEP_MAX_DT = ENGINE_MAX_STEP * SERVO_MULT_RAIL * SIM_SPEED_RAIL;

    /**
     * The longest step the client engine can hand a ship on its NEXT advance, seconds: the
     * engine's clamp {@link #ENGINE_MAX_STEP} times {@code stepScale}, the scale the engine
     * applies to a frame's clamped raw step as it stands after the frame's own writers (the
     * engine time mult's modified value times the {@code combatSpeedMult} settings scalar).
     *Never above
     * {@link #POST_STEP_MAX_DT} (the price never passes the rails'); a NaN, infinite or
     * non-positive scale = the rails. Exact while nothing rewrites the time mult between the
     * read and the next step; a writer that does costs that frame the vanilla add a stock
     * client takes, never more.
     */
    public static float postStepMaxDt(float stepScale) {
        if (!(stepScale > 0.0f) || Float.isInfinite(stepScale)) {
            return POST_STEP_MAX_DT;
        }
        return Math.min(POST_STEP_MAX_DT, ENGINE_MAX_STEP * stepScale);
    }

    private EngagedCarrierBandLaw() {
    }

    /** B without its dt term: where an in-band carrier sits after a step's dissipation (± the 3-unit jitter). */
    public static float bandFloor(float maxFlux, float zeroFluxLevel) {
        return zeroFluxLevel * 0.01f * maxFlux + Math.min(100.0f, 0.01f * maxFlux);
    }

    /** The engine's band B for one step: the same float order as {@code Ship.advance}. */
    public static float engageBand(float maxFlux, float dissipation, float dt, float zeroFluxLevel) {
        float band = zeroFluxLevel * 0.01f * maxFlux;
        float step = dt * dissipation + Math.min(100.0f, 0.01f * maxFlux);
        return band + step;
    }

    /**
     * True iff the engine would ADD on a step whose band is {@code band} ({@code curr < 0.95·B})
     * although the ship was inside the band before that step's dissipation
     * ({@code curr ≥ B − dt·diss − margin}): the step-size artefact, and nothing else. A ship
     * ramping up from far below (a fresh engage, post-vent) fails the lower bound and keeps the
     * engine's own add ramp, vanilla's about 1 s boost dropout on engage included.
     */
    public static boolean needsPreSnap(float curr, float band, float dissipationStep) {
        return curr < ADD_LINE_FRACTION * band
                && curr >= band - dissipationStep - BAND_EXIT_MARGIN;
    }

    /** The lifted value: mid-band, so the engine's own snap branch ({@code setCurrFlux}) runs. */
    public static float preSnapValue(float band) {
        return PRE_SNAP_FRACTION * band;
    }

    /**
     * The CLIENT's predicate, read AFTER a step: {@link #needsPreSnap} on the band of
     * {@link #POST_STEP_MAX_DT}. False for a non-positive max or dissipation (NaN included).
     */
    public static boolean postStepLiftDue(float curr, float maxFlux, float dissipation, float zeroFluxLevel) {
        return postStepLiftDue(curr, maxFlux, dissipation, zeroFluxLevel, POST_STEP_MAX_DT);
    }

    /**
     * {@link #postStepLiftDue(float, float, float, float)} on the band of {@code maxDt}
     * ({@link #postStepMaxDt}); false for a non-positive {@code maxDt} too (NaN included).
     */
    public static boolean postStepLiftDue(float curr, float maxFlux, float dissipation, float zeroFluxLevel,
            float maxDt) {
        if (!(maxFlux > 0.0f) || !(dissipation > 0.0f) || !(maxDt > 0.0f)) {
            return false;
        }
        float longest = engageBand(maxFlux, dissipation, maxDt, zeroFluxLevel);
        return needsPreSnap(curr, longest, maxDt * dissipation);
    }

    /** The CLIENT's lifted value: {@link #preSnapValue} of the longest step's band. */
    public static float postStepLiftValue(float maxFlux, float dissipation, float zeroFluxLevel) {
        return postStepLiftValue(maxFlux, dissipation, zeroFluxLevel, POST_STEP_MAX_DT);
    }

    /** {@link #postStepLiftValue(float, float, float)} for the band of {@code maxDt} ({@link #postStepMaxDt}). */
    public static float postStepLiftValue(float maxFlux, float dissipation, float zeroFluxLevel, float maxDt) {
        return preSnapValue(engageBand(maxFlux, dissipation, maxDt, zeroFluxLevel));
    }
}
