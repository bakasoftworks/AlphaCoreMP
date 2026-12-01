package cc.starsector.client;

/**
 * The AUTHORITY-GATED OWN-VELOCITY REBASE-AND-HOLD law (design adjudicated
 * between options: this law, option (a), CHOSEN; collision-impulse replication REFUTED-as-fix, accept-and-tighten
 * REJECTED). Pure and game-free (no engine imports, no logging) so the offline harness
 * ({@code client-mod/verify-ownvel}) drives
 * exactly the law the plugin ships — the {@link VelocityGlideLaw}/{@link BurstWindowLaw}
 * extraction pattern. State lives HERE (the lane-side new-lane-law shape);
 * {@code PredictReconcileCombatPlugin} keeps the knob statics, the pose feed, the meters and
 * the velocity writes.
 *
 * <p><b>What it fixes.</b> Per-side NATIVE-COLLISION
 * outcome divergence: each engine resolves ship-ship/hulk contact against ITS OWN foe poses,
 * so in dense melee the twin own-ships take different impulses (episode A: one-tick −129.5 u/s
 * ram on one side only; episode B: sustained overlap contact pinning the server twin 208→37.7
 * u/s while the client held 232–295 under IDENTICAL controls + jets state). The velocity gap
 * re-grows the position residual until the 300-su hatch snap (felt teleport #1) and the
 * burst-end haul-back (felt teleport #2).
 *
 * <p><b>The hole this closes.</b> Inside a burst window every own-velocity backstop
 * disarms at once: burstExempt suppresses STEP-16, controls-held + gap&gt;40 closes
 * {@link VelocityGlideLaw}, the item-④ escape streak freezes, and the position glide drops to
 * the weak tether — a collision-driven gap grows unopposed. This law's gate reads the
 * LOCAL-vs-AUTH <i>gap</i> (not the auth track's own step and not the control mask), so it
 * threads the jets-fighting cure and this hole at once.
 *
 * <p><b>Gate calibration (all measured).</b> Engage requires the fresh-frame gap
 * {@code g = |v_local − v_auth|} above {@link #gate} on consecutive fresh frames worth
 * {@link #ENGAGE_SIXTIETHS} sixtieths of a second of sim time, each frame counted at most one
 * sixtieth (3 frames at 60 Hz, whatever the cadence). The gate is {@code max(GATE_FLOOR, dTicks ×
 * AUTH_STEP_PER_TICK × (60 / tps) × GATE_STALENESS_SCALE)}: {@code AUTH_STEP_PER_TICK} 12.5 = the
 * p99 thruster+jets authority per sixtieth of a second, measured at 60 Hz (window median 1.71),
 *so the authority term is 750 u/s² × staleness at any tick rate; {@code dTicks} = the fresh-frame
 * inter-snapshot delta — the staleness the client can MEASURE (cadence + loss/jitter gaps;
 * legit lead ≈ staleness × per-tick authority, so a starved feed raises the gate exactly when
 * legit lead can grow). The one-way transit term is not client-measurable today; the 80 u/s
 * floor carries it — the legit burst-class max latch measured 68 u/s @56 ms ping (an accepted
 * feel) vs the defect ≥95 u/s at its onset's FIRST sample. If a
 * higher-ping test ever shows legit engagement, {@link #GATE_STALENESS_SCALE} is the lever.
 *
 * <p><b>Action (the capped-slew write policy).</b> While engaged
 * — INCLUDING the engage frame — each fresh frame the caller writes toward {@code v_auth} by
 * {@link #slewStep}: {@code Δv = min(gap, max(SLEW_STEP_FLOOR_U × min(1, 60 × dt), SLEW_RATE_PER_S2 × dt))}
 * (the floor is per sixtieth of a second, so a fresh frame every tick pulls 3600 u/s² at any tick rate).
 * This RETIRED the one-shot {@code v_local ← v_auth} rebase and the 56.9/s exponential hold
 * (both authored the felt micro-snaps): every write sits under the 68 u/s accepted
 * felt bound by construction, the worst measured engage (233 u/s) spreads over ~4
 * writes ≈ 200 ms (the design intent), and in-hold
 * tracking is EXACT at fresh frames once the gap is inside one step. Release when the gap
 * stays under {@code gate × }{@link #RELEASE_GATE_FRAC} for {@link #releaseHoldTicks} sim
 * ticks = 1.0 s at any tick rate (hysteresis — a contact era re-widening the gap re-arms the hold
 * instead of flapping).
 *
 * <p><b>Fly-in ARM latch (with a traveldrive
 * hold belt; its v2 is the pose-adopted fly-in hold).</b> The
 * law catches divergence-FROM-convergence, so from construction and after every {@link #reset} a
 * life must witness {@code gap ≤ gate} on CONSECUTIVE fresh frames worth {@link #ARM_SIXTIETHS}
 * sixtieths of a second (counted like engage: 3 frames at 60 Hz)
 * before engage COUNTING starts — kills the fly-in engage class (traveldrive +600 u/s)
 * and waits out post-adopt divergence eras. The first single-frame witness armed TRIVIALLY
 * at the spawn instant (ARMED simTick=1 gap=0); the bare 3-frame streak
 * then armed on the early burn ramp anyway (ARM simTick=9 — at fresh-per-tick
 * cadence a streak is 50 ms, FALSIFIED LIVE), so streak depth is the wrong axis: the
 * fallback belt holds the latch on the engine's fly-in signal instead — while the
 * caller's {@link #flyInHold} read is true, a frame neither counts toward the streak nor arms,
 * and the streak RESETS (a pre-burn partial streak cannot survive the burn). The belt read
 * the LOCAL drive alone ({@code getTravelDrive().isOn()}) and was BLIND to pose-adopted own
 * fly-ins (two recorded runs: the adopt seams kill or never light the local drive
 * — {@code turnOffTravelDriveAtAdopt} at initial adopt, a parked hull STEP-16-rebased onto the
 * server's launch at respawn — so the hull glides at 600-class with the drive reading OFF and
 * the belt INERT); {@link #flyInHold} therefore ORs the AUTH-side regime read: auth speed above
 * {@link #FLYIN_HOLD_AUTH_OVERMAX_FRAC} × the hull's own max-speed stat is a drive-raised glide
 * the local hull cannot lawfully track, whichever seam fielded it. Pre-arm eras keep
 * the whole pre-law backstop lattice (STEP-16/glide/escape/hatch all run while disengaged); a
 * never-converging life leaves the law off with the hatch as last resort (pre-law status quo).
 *
 * <p><b>Own position glide rate-cap (ENGAGED frames only).</b> While
 * engaged the caller's position glide is rate-capped via {@link #cappedGlideAlpha} so the
 * correction motion stays inside the vanilla ship-motion envelope ({@link #POS_SLEW_CAP_SU_S}:
 * 100 su ≈ 0.4 s; binds only past ~6 su at the full rate); disengaged frames glide at the
 * pre-law full exponential rate, so a small shield-ram correction snaps back. An interim fix had
 * extended the cap to ALL frames against the burst-END haul-back (residual banked at the
 * 0.5/s weak tether, hauled back in 2–4 render frames at window expiry) — in play that
 * all-frames cap read as the "smeary slow reconcile" of tiny rams, so
 * it is withdrawn; the 300-su hatch stays armed.
 *
 * <p><b>Scope pins.</b> Angular velocity + facing are OUT of v1 (own facing rides
 * the remoteAim lane server-side; the owner named POSITION teleports). Lawful under
 * the sync-gap doctrine's continuous-quantity carve-out (velocity masks no discrete event lane; the
 * carve-out's named example is dt-scaled ramming damage). Zero wire change: authoritative
 * {@code velX/velY} already ride the own AWSS pose.
 */
public final class OwnVelReconcileLaw {

    /**
     * Gate floor (u/s): above the measured legit burst-class max latch (68 u/s @56 ms ping, an
     * accepted feel), under the defect's onset first sample (≥95 u/s).
     */
    public static final float GATE_FLOOR = 80f;
    /** Per-tick thruster+jets authority (u/s per sim tick): the measured window p99 = 12.52. */
    public static final float AUTH_STEP_PER_TICK = 12.5f;
    /** Staleness multiplier on the authority-scaled term (legit lead ≈ staleness × authority; ×2 = margin). */
    public static final float GATE_STALENESS_SCALE = 2f;
    /**
     * Sixtieths of a second of consecutive over-gate FRESH-frame
     * sim time required to engage, each frame counted at most one sixtieth: 3 frames at 60 Hz
     * whatever the cadence (≈ 150 ms at cadence 3), 6 frames = 50 ms at 120 Hz fresh every tick.
     */
    public static final int ENGAGE_SIXTIETHS = 3;
    /** Release fraction: disengage arming starts when the gap falls under {@code gate × this}. */
    public static final float RELEASE_GATE_FRAC = 0.25f;
    /** Sixtieths per second: the unit ENGAGE / ARM count in and the slew floor is defined over. */
    private static final int SIXTIETHS_PER_S = 60;
    /**
     * Per-write velocity-slew floor (u/s): the perceptual quantity is the per-write velocity
     * discontinuity — 60 sits under the 68 u/s accepted felt bound, so every
     * write is sub-felt-class by construction. Named lever if still felt: 60 → 40.
     * The floor is per sixtieth of a second: {@link #slewStep} scales it by {@code min(1, 60 × dt)}.
     */
    public static final float SLEW_STEP_FLOOR_U = 60f;
    /**
     * Velocity-slew rate (u/s per second): meets the floor at a 0.05 s fresh-frame gap
     * (1200 × 0.05 s = 60: cadence 3 at 60 Hz, cadence 6 at 120 Hz); the dt term takes over only
     * on a feed starved past that, where the staleness-scaled {@link #gate} has risen with it and
     * a strong pull is right.
     */
    public static final float SLEW_RATE_PER_S2 = 1200f;
    /**
     * Own position-glide cap (su/s, ENGAGED own-glide frames; the interim all-frames
     * extension withdrawn): correction motion stays inside the vanilla ship-motion
     * envelope — under the ~300 u/s jets class the eye already tracks; dt-scaled so fps-safe
     * (fps 540 ⇒ 0.44 su/frame).
     */
    public static final float POS_SLEW_CAP_SU_S = 240f;
    /**
     * Sixtieths of a second of consecutive converged FRESH-frame
     * sim time required to ARM, counted like {@link #ENGAGE_SIXTIETHS} (3 frames at 60 Hz):
     * the single-frame witness
     * armed at the spawn instant (gap=0 at simTick=1 PRE-burn) and let the
     * fly-in engage anyway; the streak outlasts that instant but NOT the burn ramp at
     * fresh-per-tick cadence — the {@code travelDriveOn} hold belt in
     * {@link #advance(float, float, float, float, long, boolean, int)} is what refuses the burn era
     * itself (class doc).
     */
    public static final int ARM_SIXTIETHS = 3;
    /**
     * Belt v2: the un-armed latch also holds while the AUTH speed exceeds this multiple of
     * the hull's own max-speed stat — the pose-adopted fly-in discriminator (class doc). Both
     * banked defect lives sat at ≥4× (auth 637 / grendel-class max ~60 ≈ 10×; auth 620 /
     * hyperion 150 ≈ 4.1×) while the lawful over-max envelope (0-flux boost + jets-class
     * systems) stays ≤ ~2×; 2.5 splits the bands with margin both ways. Named lever if a
     * legit-hold class ever presents: 2.5 → 3.
     */
    public static final float FLYIN_HOLD_AUTH_OVERMAX_FRAC = 2.5f;

    /** Over-gate fresh-frame sim time toward {@link #ENGAGE_SIXTIETHS}, in 1/(60 × tps) s units (disengaged only). */
    private int engageStreak;
    /** True while the hold owns the own-velocity write (exactly-one-owner). */
    private boolean engaged;
    /** Sim ticks the gap has stayed under the release fraction (engaged only). */
    private long releaseTicks;
    /** Engage counting stays refused until this life witnesses convergence. */
    private boolean armed;
    /** Converged fresh-frame sim time toward {@link #ARM_SIXTIETHS}, in 1/(60 × tps) s units (un-armed only). */
    private int armStreak;

    /**
     * The engage/release gate (u/s) for a fresh frame that arrived {@code dTicks} sim ticks
     * after the previous one at {@code tps} sim ticks per second (class doc: the
     * measurable-staleness scaling; {@code dTicks} floors at 1).
     * the authority term rides {@code 60 / tps}, so it is the same 750 u/s² × staleness at any tick
     * rate; {@code 60f / 60} is exactly 1, so 60 Hz is bit-identical. {@code tps} must lie in the
     * server tick-rate range [10, 600]; this method does not check it.
     */
    public static float gate(long dTicks, int tps) {
        return Math.max(GATE_FLOOR, Math.max(1L, dTicks) * AUTH_STEP_PER_TICK
                * ((float) SIXTIETHS_PER_S / tps) * GATE_STALENESS_SCALE);
    }

    /**
     * Sim ticks the gap must stay under the release fraction
     * before disengage: 1.0 s = {@code tps} ticks (60 at 60 Hz, 120 at 120 Hz); the stale-resume
     * clamp in {@link #advance(float, float, float, float, long, boolean, int)} is half of it.
     * {@code tps} must lie in the server tick-rate range [10, 600]; this method does not check it.
     */
    public static long releaseHoldTicks(int tps) {
        return tps;
    }

    /**
     * One fresh frame's ENGAGE / ARM credit in 1/(60 × tps) s
     * units: its sim time {@code dTicks / tps} s (= 60 × dTicks units) capped at one sixtieth
     * (= tps units), so at 60 Hz every fresh frame adds exactly 60 of the 180 an edge needs.
     * Domain: any {@code dTicks} (floored at 1, clamped to {@code tps} before the × 60, which
     * gives the same value and cannot overflow); {@code tps} &gt; 0 (the advance guard). A streak
     * stays under 4 × tps, exact in int for any tps up to {@code Integer.MAX_VALUE / 4}.
     */
    private static int freshSixtieths(long dTicks, int tps) {
        long d = Math.max(1L, Math.min(dTicks, tps));
        return (int) Math.min(tps, SIXTIETHS_PER_S * d);
    }

    /**
     * Belt v2 — the composite fly-in hold read, ONE source for the {@code advance} belt AND
     * the caller's settled/haul D-METER stratification (the pollution rider:
     * a pose-adopted glide must stratify out of "settled" exactly like a local burn). True while
     * the LOCAL drive burns ({@code driveOn} = the {@code getTravelDrive().isOn()} read) OR
     * the AUTH speed sits above {@link #FLYIN_HOLD_AUTH_OVERMAX_FRAC} × the hull's own max-speed
     * stat (the pose-adopted fly-in: the authority rides a drive-raised regime the local hull
     * cannot lawfully hold, whichever adopt/rebase seam fielded it — class doc). Fail-soft: a
     * non-finite/non-positive {@code maxSpeedU} (unreadable stat) or non-finite auth components
     * degrade to the drive read alone (= the original belt's behavior).
     */
    public static boolean flyInHold(float authVx, float authVy, float maxSpeedU, boolean driveOn) {
        if (driveOn) {
            return true;
        }
        if (!(maxSpeedU > 0f) || !Float.isFinite(maxSpeedU)
                || !Float.isFinite(authVx) || !Float.isFinite(authVy)) {
            return false;
        }
        float authSpeedSq = authVx * authVx + authVy * authVy;
        float bound = FLYIN_HOLD_AUTH_OVERMAX_FRAC * maxSpeedU;
        return authSpeedSq > bound * bound;
    }

    /**
     * Harness/legacy convenience: {@link #advance(float, float, float, float, long, boolean, int)}
     * with no fly-in hold — normal-flight rows drive this form; the shipping caller passes
     * the composed {@link #flyInHold} read.
     */
    public boolean advance(float localVx, float localVy, float authVx, float authVy, long dTicks,
            int tps) {
        return advance(localVx, localVy, authVx, authVy, dTicks, false, tps);
    }

    /**
     * Advance one FRESH own-pose frame (class doc). {@code flyInHold} = the caller's composed
     * fly-in read ({@link #flyInHold}: local drive ON or auth-over-max — belt v2; the original
     * form passed the bare drive read): while true and un-armed,
     * the belt refuses the frame and resets the ARM streak (an armed life is
     * unaffected — the belt targets the fly-in ARM class only). Returns {@code true} exactly on
     * the ENGAGE edge — the caller takes the capped-slew write that frame, then holds while
     * {@link #engaged()} stays true. Non-finite inputs fail closed (full reset): a torn pose
     * must never latch a hold. {@code tps} = the server tick
     * rate (sim ticks per second, the [10, 600] range); ENGAGE / ARM count fresh-frame sim time in
     * sixtieths ({@link #ENGAGE_SIXTIETHS}), RELEASE holds {@link #releaseHoldTicks} (1.0 s). A
     * non-positive {@code tps} fails closed like a non-finite input.
     */
    public boolean advance(float localVx, float localVy, float authVx, float authVy, long dTicks,
            boolean flyInHold, int tps) {
        if (tps <= 0 || !Float.isFinite(localVx) || !Float.isFinite(localVy)
                || !Float.isFinite(authVx) || !Float.isFinite(authVy)) {
            reset();
            return false;
        }
        if (!armed && flyInHold) {
            // The fallback belt (a live run FALSIFIED the bare streak; its
            // v2 widened the read to pose-adopted glides): the fly-in era's frames never
            // witness convergence, and a pre-burn partial streak dies with the burn — arming
            // resumes from zero once the hold releases.
            armStreak = 0;
            return false;
        }
        float gapX = authVx - localVx;
        float gapY = authVy - localVy;
        float gap = (float) Math.sqrt(gapX * gapX + gapY * gapY);
        float gate = gate(dTicks, tps);
        int sixtieths = freshSixtieths(dTicks, tps);
        if (!armed) {
            // The fly-in ARM latch: a life must witness convergence on
            // ARM_SIXTIETHS sixtieths of CONSECUTIVE fresh frames before engage counting starts —
            // divergence-FROM-convergence only; the spawn-instant gap=0 frame no longer arms.
            if (gap <= gate) {
                armStreak += sixtieths;
                if (armStreak >= ARM_SIXTIETHS * tps) {
                    armed = true;
                }
            } else {
                armStreak = 0;
            }
            return false;
        }
        if (!engaged) {
            if (gap > gate) {
                engageStreak += sixtieths;
            } else {
                engageStreak = 0;
            }
            if (engageStreak >= ENGAGE_SIXTIETHS * tps) {
                engaged = true;
                engageStreak = 0;
                releaseTicks = 0L;
                return true;
            }
            return false;
        }
        if (gap < gate * RELEASE_GATE_FRAC) {
            // Stale-resume clamp (the VelocityGlideLaw#escapeTicks idiom): one frame advances
            // at most half the threshold, so a feed-gap tick jump cannot one-shot a release
            // on a condition that was unmeasured while the feed was down.
            long hold = releaseHoldTicks(tps);
            releaseTicks += Math.max(1L, Math.min(dTicks, hold / 2));
            if (releaseTicks >= hold) {
                engaged = false;
                releaseTicks = 0L;
            }
        } else {
            releaseTicks = 0L;
        }
        return false;
    }

    /** True while the hold owns the own-velocity write (the caller's standdown + tether-override read). */
    public boolean engaged() {
        return engaged;
    }

    /** True once this life has witnessed convergence — the caller's ARM-edge log read. */
    public boolean armed() {
        return armed;
    }

    /**
     * The engaged per-write velocity step (u/s) toward the authoritative velocity for a fresh
     * frame that arrived {@code dtSeconds} after the previous one: never exceeds the
     * gap (a write lands EXACTLY on {@code v_auth} once the gap is inside one step).
     * the {@link #SLEW_STEP_FLOOR_U} floor holds for a write a sixtieth of a second or more after the
     * last and scales down with dt below it (30 u/s at 1/120 s), so the pull is 3600 u/s² at any
     * tick rate. A non-positive/non-finite gap writes nothing (fail-closed). {@code dtSeconds}
     * must be finite and positive (the caller's dTicks ≥ 1 over the tick rate).
     */
    public static float slewStep(float gap, float dtSeconds) {
        if (!(gap > 0f)) {
            return 0f;
        }
        return Math.min(gap, Math.max(SLEW_STEP_FLOOR_U * Math.min(1f, dtSeconds * SIXTIETHS_PER_S),
                SLEW_RATE_PER_S2 * dtSeconds));
    }

    /**
     * The own position-glide alpha (ENGAGED own-glide frames): the caller's
     * tether alpha, rate-capped so the glide moves at most {@link #POS_SLEW_CAP_SU_S} su per
     * second against the residual it is closing. A non-positive/non-finite residual or dt leaves
     * the alpha uncapped (nothing measured to slew against — the caller's residual sample is
     * fail-soft).
     */
    public static float cappedGlideAlpha(float alpha, float residSu, float dtSeconds) {
        if (!(residSu > 0f) || !(dtSeconds > 0f)) {
            return alpha;
        }
        return Math.min(alpha, POS_SLEW_CAP_SU_S * dtSeconds / residSu);
    }

    /**
     * Full reset (round reset, own respawn, mount adopt — wherever the sibling step-rebase/glide
     * baselines re-arm): a discontinuous pose stream ends any engage episode with the life, and
     * the ARM latch re-latches — the new life must witness convergence again.
     */
    public void reset() {
        engaged = false;
        engageStreak = 0;
        releaseTicks = 0L;
        armed = false;
        armStreak = 0;
    }
}
