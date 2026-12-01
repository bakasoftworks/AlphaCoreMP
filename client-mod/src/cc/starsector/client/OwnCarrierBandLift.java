package cc.starsector.client;

import cc.starsector.server.runtime.EngagedCarrierBandLaw;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.impl.campaign.skills.Helmsmanship;

/**
 * THE OWN CARRIER'S ZERO-FLUX BAND LIFT, the client's
 * applier of {@link EngagedCarrierBandLaw}.
 *
 * <p><b>Why.</b> An engaged carrier (launch bays, fighters not pulled back) holds its flux in a
 * band the engine re-snaps on every advance. A snap read by a LONGER advance than the one that
 * left it can fall under that advance's add line, and the engine's add zeroes the elite zero-flux
 * boost timer: the boost is then off for at least a second. The server lifts its own ship before
 * each tick and never takes that add; a stock client frame rate does (under about 82 fps on an
 * all-skills Astral). This class gives the own ship the server's outcome: after the frame's
 * advance, a value the law finds due is lifted into the band of the LONGEST advance the engine
 * can hand a ship NEXT ({@link EngagedCarrierBandLaw#postStepMaxDt} of the step scale now applied), so the next advance, whatever
 * its length, takes the engine's own snap branch, which resets nothing.
 *
 * <p><b>Gate</b> = the engine's own band condition (launch bays, fighters not pulled back, not a
 * hulk, not overloaded or venting) AND the boost can be lost: the engine's boost verdict reads the
 * timer an add zeroes only when {@code AllowZeroFluxAtAnyLevel} is positive (an elite Helmsmanship
 * captain) and the flux level is not under {@code zeroFluxMinimumFluxLevel}.
 *A non-elite captain (its
 * boost needs zero flux, never inside the band) or a Safety Overrides hull (its minimum level
 * clears any band) is left untouched. {@code Helmsmanship.ZERO_FLUX_LEVEL} is a public mutable
 * static, read live on each call: the value the engine's band reads.
 *
 * <p>Public API only (no reflection, no method handle: loader B legal). The one write is
 * {@code FluxTrackerAPI.setCurrFlux}, which moves the current flux and resets no boost timer.
 * Price: the own carrier's soft flux rides at most {@code 0.975 * diss * postStepMaxDt} above
 * the band floor (about 0.2 % of max flux on an Astral at a step scale of 1, 0.8 % at the rails), inside the own-flux pin's dead band. Own
 * ship only; the combat plugin holds one instance per combat window, and {@link #lifts()} counts
 * the writes since it opened.
 */
final class OwnCarrierBandLift {
    private long lifts;
    private boolean disabled;

    /**
     * One frame for the own ship, called AFTER the engine's advance and after the frame's own-flux
     * writers: lifts a due value, else writes nothing. Null-safe. A throw (a stat or API change)
     * turns the lift off for the window and logs once.
     *
     * @return true iff this call wrote the flux
     */
    boolean advance(ShipAPI own) {
        return advance(own, Float.NaN);
    }

    /**
     * {@link #advance(ShipAPI)} with the bound sized from {@code stepScale}: the scale the engine
     * applies to the NEXT frame's clamped raw step ({@code ClockServoLane.nextStepScale()}, read
     * after the servo's apply); NaN = the rails, the one-argument form.
     */
    boolean advance(ShipAPI own, float stepScale) {
        if (own == null || disabled) {
            return false;
        }
        try {
            if (!own.hasLaunchBays() || own.isPullBackFighters() || own.isHulk()) {
                return false;
            }
            FluxTrackerAPI flux = own.getFluxTracker();
            MutableShipStatsAPI stats = own.getMutableStats();
            if (flux == null || stats == null || flux.isOverloadedOrVenting()) {
                return false;
            }
            if (!(stats.getAllowZeroFluxAtAnyLevel().getModifiedValue() > 0.0f)) {
                return false;
            }
            float max = flux.getMaxFlux();
            float curr = flux.getCurrFlux();
            if (!(max > 0.0f) || curr / max < stats.getZeroFluxMinimumFluxLevel().getModifiedValue()) {
                return false;
            }
            float diss = stats.getFluxDissipation().getModifiedValue();
            float level = Helmsmanship.ZERO_FLUX_LEVEL;
            float maxDt = EngagedCarrierBandLaw.postStepMaxDt(stepScale);
            if (!EngagedCarrierBandLaw.postStepLiftDue(curr, max, diss, level, maxDt)) {
                return false;
            }
            flux.setCurrFlux(EngagedCarrierBandLaw.postStepLiftValue(max, diss, level, maxDt));
            lifts++;
            return true;
        } catch (RuntimeException | LinkageError e) {
            disabled = true;
            PilotWatchLog.info("predict own-carrier band lift OFF for this window: "
                    + e.getClass().getSimpleName());
            return false;
        }
    }

    /** The lifts written since this instance (the combat window) opened; zero or more. */
    long lifts() {
        return lifts;
    }
}
