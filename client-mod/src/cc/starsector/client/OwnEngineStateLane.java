package cc.starsector.client;

import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipEngineControllerAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;

import cc.starsector.client.net.ServerEntityPose;

import static cc.starsector.client.PredictKnobConfig.OWN_ENGINE_APPLY;
import static cc.starsector.client.PredictKnobConfig.OWN_ENGINE_METER;

/**
 * The own ship's engine-state and system-state family, one instance held by
 * {@link PredictReconcileCombatPlugin}: the own-engine meter and apply (the local controller's 3-state
 * code against the carried authoritative one, its disagree windows, the per-engine apply through
 * {@link FoeStateLaneCoordinator#applyEngineState}), the flameout START mirror
 * ({@link OwnFlameoutMirrorLaw}; its one engine call, {@code forceFlameout}, sits in
 * {@link #maintainOwnEngineState}), the charge resume ({@link OwnChargeResumeLaw}) and the own-burst
 * latch ({@link BurstWindowLaw}, {@link BurstCarryLaw}). WHY one unit: every member concerns the own
 * ship only, and the plugin's per-frame advance drives them at fixed points (the charge capture from
 * the command capture, ahead of the snapshot path; the burst carry drop ahead of the midflight sampler
 * and again at the own-row gate, then the activity note and the fresh-frame latch; the engine state,
 * then the charge verdict, on the snapshot path), so their state and their meter counters live
 * together. The method bodies keep the plugin's text; only the state that stays in the plugin (the
 * burst window, its carry and two of its counters, the shared log budget, the snapshot clock, the tier
 * ages, the own hull) is reached through {@code plugin.} / {@code PredictReconcileCombatPlugin.}. The
 * plugin's round reset and meter row, and the own-hull apply counters in
 * {@link FoeStateLaneCoordinator}, reach the fields here directly (package-private). Presentation-side
 * and fail-soft throughout. B-legal: engine API + the plugin.
 *
 */
final class OwnEngineStateLane {
    private final PredictReconcileCombatPlugin plugin;
    private boolean ownBurstFaultLogged;                     // the latch's fail-soft catches log once
    private boolean burstLatchWasLive;                      // off→on edge = a new burst window
    // The own-ENGINE meter rider — later UPGRADED to a full meter/apply lane
    // (see OWN_ENGINE_STATE_MODE): a recorded run met the meter-first shipping condition (548/5050
    // fresh frames disagreeing across a server-side flameout the replica never mirrored).
    int ownEngineFramesCarried;
    int ownEngineFramesMissing;
    int ownEngineAgree;
    int ownEngineDisagree;
    int ownEngineApplyDisables;
    int ownEngineApplyRepairs;
    /** Own apply-DISABLE edges deferred by the spawn-settle guard (counted, never silent). */
    int ownEngineDisableDeferred;
    /** WQ (96): own repair edges deferred by the flameout-ramp gate (counted, never silent). */
    int ownEngineRepairRampDeferred;
    // windows-shaped accounting (the mf_* streak idiom, simplified): 180241
    // read 87 disagree FRAMES = 4 transition windows — a frame-count meter on a boundary process
    // scales with damage taken, not desync, so the bar re-laws to windows n / maxTicks and the
    // raw frame count demotes to INFO. A streak = a contiguous disagree run in sim ticks, closed
    // by the first agreeing carried frame (or the round reset, honestly).
    long ownEngineStreakStartTick = Long.MIN_VALUE;
    long ownEngineStreakLastTick = Long.MIN_VALUE;
    int ownEngineStreaks;
    long ownEngineMaxStreakTicks;
    /**
     * The own flameout START mirror's state ({@link OwnFlameoutMirrorLaw}): the wire's own controller
     * code on the last carried frame ({@code UNKNOWN} until the round's first one; a frame with no
     * engine tier leaves it as it is), the local-only classifier, and the two counters the own-engine
     * meter row prints.
     */
    int ownFlameoutPrevWire = OwnFlameoutMirrorLaw.UNKNOWN;
    int ownFlameoutLocalState = OwnFlameoutMirrorLaw.LOCAL_IDLE;
    int ownFlameoutForced;
    int ownFlameoutLocalOnly;
    /**
     * The own charge resume's state ({@link OwnChargeResumeLaw}): the arm our forced flameout sets (its
     * snapshot tick, its age in advancing capture frames); the hold (the local state it saved, its frame
     * time and frame count); the charge clock with the dt it added on the latest capture frame; the
     * previous capture frame's local state; the last wire state the verdict read; the active read the
     * verdict took on the hold's previous fresh frame (true until the hold's first: the resume's two-read
     * wait, {@link OwnChargeResumeLaw#resumeReady}); and the counters. The
     * own-engine meter row prints three: resumed, released (by the server's own state, or by a fresh
     * local activation inside the hold) and capped. The fault count stays in memory; its first throw
     * logs once. The resets clear the rest, never the counters.
     * The previous active read:
     */
    private boolean ownChargeArmed;
    private long ownChargeArmTick = OwnChargeResumeLaw.NO_TICK;
    private int ownChargeArmFrames;
    private boolean ownChargePending;
    private int ownChargeSaved = OwnChargeResumeLaw.UNKNOWN;
    private float ownChargeHeldSec;
    private int ownChargeHeldFrames;
    private float ownChargeClock;
    private float ownChargeLastDt;
    private int ownChargePrevLocal = OwnChargeResumeLaw.UNKNOWN;
    private int ownChargeLastWire = OwnChargeResumeLaw.UNKNOWN;
    private boolean ownChargePrevActive = true;
    int ownChargeResumed;
    int ownChargeReleased;
    int ownChargeCapped;
    private int ownChargeFaults;

    OwnEngineStateLane(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * A full lane (see
     * {@link PredictKnobConfig#OWN_ENGINE_STATE_MODE}) — the own-ship ENGINE-STATE meter/apply. Meter: compare the
     * OWN local controller's derived 3-state code against the carried authoritative v6
     * {@code controllerState}, the same compare the foe lane runs ({@link FoeStateLaneCoordinator#maintainFoeEngineState}).
     * Apply (opt-in): hand the carried per-engine masks to {@link FoeStateLaneCoordinator#applyEngineState} — the
     * meter-first shipping condition ("no write ships until this meter ever disagrees", baseline
     * 0x0) was MET on a later run (548/5050 disagree across a server-side flameout the
     * replica never mirrored). Formerly gated with the weapon-state knob; now its
     * own knob {@code cc.predict.ownEngineState} (default meter keeps the recorded behavior).
     * Both modes also run the flameout START mirror ({@link OwnFlameoutMirrorLaw}): meter counts the
     * wire edges it would mirror, apply makes the one engine call per edge.
     */
    /** Close the open own-engine disagree window into the streak counters
     *  (streaks n / max ticks) — called at the first agreeing carried frame and the round reset. */
    void closeOwnEngineStreak() {
        if (ownEngineStreakStartTick == Long.MIN_VALUE) {
            return;
        }
        long ticks = Math.max(0L, ownEngineStreakLastTick - ownEngineStreakStartTick);
        ownEngineStreaks++;
        if (ticks > ownEngineMaxStreakTicks) {
            ownEngineMaxStreakTicks = ticks;
        }
        ownEngineStreakStartTick = Long.MIN_VALUE;
        ownEngineStreakLastTick = Long.MIN_VALUE;
    }

    void maintainOwnEngineState(ShipAPI own, ServerEntityPose ownPose, boolean freshSnapshot,
            long simTick) {
        if (!OWN_ENGINE_METER || !freshSnapshot || own == null || ownPose == null || !own.isAlive()) {
            return;
        }
        try {
            if (!ownPose.hasEngineState()) {
                ownEngineFramesMissing++;
                plugin.ownEngineStall.release(own, simTick); // weapon-lane parity — no engine tier ⇒ no stall
                return;
            }
            ownEngineFramesCarried++;
            // own-hull malfunction/regen suppression rides ONLY with the
            // apply lane live (the gate lives inside the method) — wire stays the sole author
            plugin.compDmgShield.ensureOwnEngineFace(own, ownPose, simTick);
            ShipEngineControllerAPI ctrl = own.getEngineController();
            if (ctrl == null) {
                ownFlameoutPrevWire = OwnFlameoutMirrorLaw.nextPrev(ownPose.engineControllerState()); // a carried frame advances the edge memory
                return;
            }
            int localState = ctrl.isFlamingOut() ? 1 : (ctrl.isDisabled() ? 2 : 0);
            if (localState == ownPose.engineControllerState()) {
                ownEngineAgree++;
                closeOwnEngineStreak(); // M4(5): first agreeing carried frame closes the window
            } else {
                ownEngineDisagree++;
                if (ownEngineStreakStartTick == Long.MIN_VALUE) {
                    ownEngineStreakStartTick = simTick;
                }
                ownEngineStreakLastTick = simTick;
                // A disagree streak past 120 ticks (2 s — a storm, never an edge
                // blip) re-arms the shared budget so the storm's APPLY/disagree lines land.
                if (simTick - ownEngineStreakStartTick > 120) {
                    plugin.weaponLane.reopen(200, 3);
                }
                // Shares the weapon lane's log cap (one rollout lane).
                // @tick + ticks-since-lifecycle-edge so the next
                // own-engine disagree burst pins its field (kill-window artifact vs mid-round real).
                plugin.weaponLane.log("predict own-engine disagree @tick=" + simTick
                        + " ticksSinceEdge=" + (plugin.fireLanes.lastLifecycleEdgeTick == Long.MIN_VALUE
                                ? "n/a" : String.valueOf(simTick - plugin.fireLanes.lastLifecycleEdgeTick))
                        + ": local=" + localState
                        + " auth=" + ownPose.engineControllerState()
                        + " disabledMask=0x" + Integer.toHexString(ownPose.engineDisabledMask())
                        + " permMask=0x" + Integer.toHexString(ownPose.enginePermDisabledMask()));
            }
            // The own flameout START mirror (the law and its WHY:
            // OwnFlameoutMirrorLaw), ahead of the per-engine apply below, which keeps the END. The edge
            // memory advances on EVERY carried frame (settle and meter mode included) and BEFORE the
            // engine call, so nothing can repeat the call at a held code.
            int wireState = ownPose.engineControllerState();
            boolean forceFlameout = OwnFlameoutMirrorLaw.force(ownFlameoutPrevWire, wireState, localState != 0,
                    OwnFireLockLaw.disableSettleActive(simTick, plugin.fireLanes.ownHullEpochBumpTick));
            ownFlameoutPrevWire = OwnFlameoutMirrorLaw.nextPrev(wireState);
            if (forceFlameout) {
                ownFlameoutForced++;
                if (OWN_ENGINE_APPLY) {
                    ctrl.forceFlameout(); // the no-argument form: the engine's own "Flameout!" text shows
                    plugin.compDmgShield.ramRoll.noteMirror(own); // the ram roll guard YIELDs to this flag
                }
                ShipSystemAPI sys = own.getSystem();
                // OUR forced call arms the charge resume
                // (OwnChargeResumeLaw) with this snapshot tick, only in apply mode and only while the
                // local system reads IN or ACTIVE (the same collapse shape from any other path opens nothing).
                if (OwnChargeResumeLaw.arms(OWN_ENGINE_APPLY, ownChargeCode(sys))) {
                    ownChargeArmed = true;
                    ownChargeArmTick = simTick;
                    ownChargeArmFrames = 0;
                }
                plugin.weaponLane.log("predict own-engine FORCE flameout @tick=" + simTick + " auth=" + wireState
                        + " sysActive=" + (sys != null && sys.isActive())
                        + " sysState=" + (sys != null ? String.valueOf(sys.getState()) : "none")
                        + " applied=" + OWN_ENGINE_APPLY);
            }
            if (OwnFlameoutMirrorLaw.localOnlyEnds(ownFlameoutLocalState, localState, wireState)) {
                ownFlameoutLocalOnly++;
                plugin.weaponLane.log("predict own-engine LOCAL-ONLY flameout ended @tick=" + simTick
                        + " (the wire read 0 on every carried frame of it; counted, no behaviour)");
            }
            ownFlameoutLocalState = OwnFlameoutMirrorLaw.localOnlyStep(ownFlameoutLocalState, localState, wireState);
            if (OWN_ENGINE_APPLY) {
                plugin.foeState.applyEngineState(own, ctrl, ownPose, simTick, true);
            }
        } catch (Throwable ignore) {
            // presentation-side meter/apply; never break the watch
        }
    }

    /**
     * The own system's state on the wire's own codes ({@link OwnChargeResumeLaw}: 0 IDLE, 1 IN, 2 ACTIVE,
     * 3 OUT, 4 COOLDOWN), by name, never by ordinal; {@code UNKNOWN} for no system or no state.
     *
     */
    static int ownChargeCode(ShipSystemAPI sys) {
        ShipSystemAPI.SystemState state = sys != null ? sys.getState() : null;
        if (state == ShipSystemAPI.SystemState.IDLE) {
            return OwnChargeResumeLaw.IDLE;
        }
        if (state == ShipSystemAPI.SystemState.IN) {
            return OwnChargeResumeLaw.IN;
        }
        if (state == ShipSystemAPI.SystemState.ACTIVE) {
            return OwnChargeResumeLaw.ACTIVE;
        }
        if (state == ShipSystemAPI.SystemState.OUT) {
            return OwnChargeResumeLaw.OUT;
        }
        return state == ShipSystemAPI.SystemState.COOLDOWN ? OwnChargeResumeLaw.COOLDOWN : OwnChargeResumeLaw.UNKNOWN;
    }

    /**
     * Clears the charge resume's arm, hold (with its previous active read) and clock: the transit and own-killed neutralizations, the
     * round reset, and a frame with no own system. The counters persist like the meter's others.
     *
     */
    void resetOwnCharge() {
        ownChargeArmed = false;
        ownChargeArmTick = OwnChargeResumeLaw.NO_TICK;
        ownChargeArmFrames = 0;
        ownChargePending = false;
        ownChargeSaved = OwnChargeResumeLaw.UNKNOWN;
        ownChargeHeldSec = 0f;
        ownChargeHeldFrames = 0;
        ownChargeClock = 0f;
        ownChargeLastDt = 0f;
        ownChargePrevLocal = OwnChargeResumeLaw.UNKNOWN;
        ownChargeLastWire = OwnChargeResumeLaw.UNKNOWN;
        ownChargePrevActive = true;
    }

    /**
     * The charge resume's capture half ({@link OwnChargeResumeLaw}), once per frame from the system-bit
     * block of {@link PredictReconcileCombatPlugin#captureOwnCommands}, which runs before the snapshot path of the same frame. On an
     * advancing frame, in this order: age the arm, then open the hold or disarm; keep the hold (its frame
     * time against the cap, a fresh local activation ending it); step the charge clock by the ship's own
     * game seconds (the frame amount times the ship's time mult, the dt the engine's ship advance hands
     * the system); remember the
     * local state. A paused frame changes nothing. Returns true while the hold keeps the system bit high.
     * Fail-soft: a throw logs once and leaves the hold as it was (the cap still ends it).
     *
     *
     * <p>The resume's two-read wait ({@link #maintainOwnChargeResume}) is counted inside this same cap, never
     * past it: the hold opens on a frame whose active read is still true, so the second consecutive inactive
     * read lands on the hold's third frame at the earliest (every frame fresh). Above about 12 fps that fits
     * the cap; at 12 fps or less the cap releases first with no write, the behaviour before the resume. A
     * carried frame takes no read, so a wire slower than the frame rate stretches the wait toward the cap.
     *
     */
    boolean stepOwnCharge(ShipAPI own, ShipSystemAPI sys, float amount) {
        if (sys == null) {
            resetOwnCharge();
            return false;
        }
        if (!(amount > 0f)) {
            return ownChargePending;
        }
        try {
            int local = ownChargeCode(sys);
            if (ownChargeArmed) {
                ownChargeArmFrames++;
                boolean alive = OwnChargeResumeLaw.armAlive(ownChargeArmFrames);
                if (OwnChargeResumeLaw.opens(alive, ownChargePrevLocal, local)) {
                    ownChargeArmed = false;
                    ownChargePending = true;
                    ownChargeSaved = ownChargePrevLocal;
                    ownChargeHeldSec = 0f;
                    ownChargeHeldFrames = 0;
                    ownChargeLastWire = OwnChargeResumeLaw.UNKNOWN;
                    ownChargePrevActive = true;
                    plugin.weaponLane.log("predict own-charge HOLD @tick=" + plugin.lastSnapshotSimTick
                            + " state=" + PredictReconcileCombatPlugin.systemStateForCode(ownChargeSaved)
                            + " t=" + PredictReconcileCombatPlugin.fmt4(ownChargeClock)
                            + " speed=" + PredictReconcileCombatPlugin.fmt1(own.getVelocity().length()));
                } else if (OwnChargeResumeLaw.disarms(alive, local)) {
                    ownChargeArmed = false;
                }
            }
            if (ownChargePending) {
                if (!OwnChargeResumeLaw.holdKept(local)) {
                    ownChargeReleased++;
                    releaseOwnCharge("local", plugin.lastSnapshotSimTick);
                } else {
                    ownChargeHeldSec += amount;
                    ownChargeHeldFrames++;
                    if (OwnChargeResumeLaw.capped(ownChargeHeldSec)) {
                        ownChargeCapped++;
                        releaseOwnCharge("cap", plugin.lastSnapshotSimTick);
                    }
                }
            }
            float dt = amount * own.getMutableStats().getTimeMult().getModifiedValue();
            boolean counts = OwnChargeResumeLaw.clockCounts(ownChargePrevLocal, local, ownChargePending);
            ownChargeClock = OwnChargeResumeLaw.clockAfter(ownChargePrevLocal, local, ownChargePending,
                    ownChargeClock, dt);
            ownChargeLastDt = counts ? dt : 0f;
            ownChargePrevLocal = local;
        } catch (Throwable t) {
            noteOwnChargeFault(t);
        }
        return ownChargePending;
    }

    /**
     * The charge resume's verdict half ({@link OwnChargeResumeLaw}), right after the own-engine state
     * pass on the snapshot path: on a fresh snapshot while the hold is open, read the server's own system
     * state and the tick its system tier was asserted (the merger's per-entity tier ages off the frame's ONE
     * age stamp, {@code plugin.frameAges}, tick-checked against this snapshot as the parity walk does: no
     * stamp or a torn one = no tier), then WAIT, RELEASE or RESUME. A resume is consumed BEFORE its one
     * engine call ({@code forceState}, the engine's own public mid-window seam), so a throw never retries it.
     *
     *
     * <p>Two-read wait: each such frame first takes ONE active read of the system, whatever the verdict, and
     * a RESUME writes only when this read and the previous one are both inactive
     * ({@link OwnChargeResumeLaw#resumeReady}; the memory is true when the hold opens). Until then the
     * verdict is not consumed: the hold stays open, the capture half keeps the system bit high and its cap
     * still ends it. WHY: the ram-roll guard's listener reads the active state before the system advances in
     * the ship's advance, so a write at the first inactive
     * read makes the next listener frame see a fall with the state at ACTIVE and count a false ram-roll
     * MISSED; the second consecutive inactive read proves a listener frame already saw the fall at COOLDOWN.
     * The reads ride fresh frames only, a subset of the frames the ship advanced (the plugin returns early
     * on a paused frame and runs this once a frame), so two reads always have a ship advance between them.
     *
     */
    void maintainOwnChargeResume(ShipAPI own, ServerEntityPose ownPose, boolean freshSnapshot,
            long simTick) {
        if (!ownChargePending || !freshSnapshot || own == null || ownPose == null) {
            return;
        }
        try {
            ShipSystemAPI sys = own.getSystem();
            if (sys == null) {
                resetOwnCharge();
                return;
            }
            boolean nowActive = sys.isActive();
            boolean ready = OwnChargeResumeLaw.resumeReady(ownChargePrevActive, nowActive);
            ownChargePrevActive = nowActive;
            boolean hasState = ownPose.hasSystemState();
            int wire = hasState ? ownPose.systemStateCode() : OwnChargeResumeLaw.UNKNOWN;
            long tierTick = OwnChargeResumeLaw.NO_TICK;
            PredictReconcileCombatPlugin.AgeStamp ages = plugin.frameAges;
            if (ages != null && ages.simTick() == simTick) {
                cc.starsector.client.net.SnapshotChunkMerger.TierTicks ownAges = ages.byId(ownPose.entityId());
                if (ownAges != null
                        && ownAges.systemTick() != cc.starsector.client.net.SnapshotChunkMerger.NEVER_ASSERTED) {
                    tierTick = ownAges.systemTick();
                }
            }
            ownChargeLastWire = wire;
            int verdict = OwnChargeResumeLaw.verdict(hasState && tierTick != OwnChargeResumeLaw.NO_TICK, wire,
                    tierTick, ownChargeArmTick);
            if (verdict == OwnChargeResumeLaw.RELEASE) {
                ownChargeReleased++;
                releaseOwnCharge("wire", simTick);
                return;
            }
            if (verdict != OwnChargeResumeLaw.RESUME) {
                return;
            }
            if (!ready) {
                return; // not yet two inactive reads in a row: wait, nothing consumed
            }
            ownChargePending = false;
            ownChargeResumed++;
            float t = OwnChargeResumeLaw.resumeElapsed(ownChargeClock, ownChargeLastDt);
            float inDur = sys.getChargeUpDur();
            float activeDur = sys.getChargeActiveDur();
            int state = OwnChargeResumeLaw.resumeState(ownChargeSaved, t, inDur);
            ShipSystemAPI.SystemState target = PredictReconcileCombatPlugin.systemStateForCode(state);
            if (target == null) {
                return; // a saved state outside IN / ACTIVE: opens() never saves one, so nothing to write
            }
            float p = OwnChargeResumeLaw.resumeProgress(ownChargeSaved, state, t, inDur, activeDur);
            sys.forceState(target, p);
            ownChargeClock = OwnChargeResumeLaw.resumedClock(ownChargeSaved, state, t, inDur);
            ownChargePrevLocal = state;
            plugin.weaponLane.log("predict own-charge RESUME @tick=" + simTick + " state=" + target
                    + " p=" + PredictReconcileCombatPlugin.fmt4(p) + " t=" + PredictReconcileCombatPlugin.fmt4(t) + " heldSec=" + PredictReconcileCombatPlugin.fmt4(ownChargeHeldSec)
                    + " frames=" + ownChargeHeldFrames + " wire=" + wire + " tierTick=" + tierTick
                    + " speed=" + PredictReconcileCombatPlugin.fmt1(own.getVelocity().length()));
        } catch (Throwable t) {
            noteOwnChargeFault(t);
        }
    }

    /** Closes the hold as a release (the bit follows the local system again) and logs the capped row. */
    private void releaseOwnCharge(String why, long tick) {
        ownChargePending = false;
        plugin.weaponLane.log("predict own-charge RELEASE @tick=" + tick + " why=" + why
                + " heldSec=" + PredictReconcileCombatPlugin.fmt4(ownChargeHeldSec) + " wire=" + ownChargeLastWire);
    }

    /** Counts a charge-resume throw; the first one logs its class name once. */
    private void noteOwnChargeFault(Throwable t) {
        if (ownChargeFaults++ == 0) {
            plugin.weaponLane.log("predict own-charge FAULT #1: " + t.getClass().getSimpleName());
        }
    }

    /**
     * Contact/step-change detector + ONE-shot own-ship velocity re-base (see
     * {@link PredictKnobConfig#STEP_REBASE_ENABLED}). Called on FRESH snapshots only: diffs the authoritative velocity
     * against the previous fresh frame's, normalized per sim tick (a 69 u/s step stays detectable up to a
     * 13-tick snapshot gap; measured cadence is 1 tick/snapshot). Past {@link PredictKnobConfig#STEP_REBASE_THRESHOLD} the
     * local velocity takes the server's real engine-computed value once — replacing the phantom drag with
     * the real collision impulse. The max-step instrument and the baseline update run even when the flag is
     * off. Fail-soft; the baseline reseeds in {@code finally} so a hiccup cannot wedge the detector.
     */
    /**
     * Advance the own-burst latch on a fresh frame (field block doc): a locally
     * active own ship system re-arms the expiry; the off→on edge counts a new burst window. The
     * backwards-clock self-heal mirrors the under-fire latch (round restart). Fail-soft.
     * The latch input is this frame's local read OR the carried {@link PredictReconcileCombatPlugin#ownBurstActiveSinceFresh}
     * ({@link BurstCarryLaw#consumed}): the carry is consumed here whatever the read does, and an arm
     * that rests on the carry alone counts into {@code own_burst_arm_carried} (the speed-meter row).
     *
     */
    void updateOwnBurstLatch(ShipAPI own, long tickNow) {
        boolean carried = plugin.ownBurstActiveSinceFresh;
        plugin.ownBurstActiveSinceFresh = false;
        try {
            ShipSystemAPI sys = own.getSystem();
            boolean activeNow = sys != null && sys.isActive();
            if (BurstCarryLaw.carriedArm(activeNow, carried, tickNow, plugin.burstUntilTick)) {
                plugin.ownBurstArmCarried++;
            }
            // Arithmetic delegated to the pure BurstWindowLaw so the offline replay
            // harness drives the EXACT shipped law (the VelocityGlideLaw extraction pattern).
            plugin.burstUntilTick = BurstWindowLaw.advance(BurstCarryLaw.consumed(activeNow, carried), tickNow,
                    plugin.burstUntilTick);
            boolean live = BurstWindowLaw.live(tickNow, plugin.burstUntilTick);
            if (live && !burstLatchWasLive) {
                plugin.burstWindows++;
            }
            burstLatchWasLive = live;
        } catch (Throwable fault) {
            noteOwnBurstFault(fault); // presentation-side instrument; never break the watch
        }
    }

    /**
     * A frame with no
     * live own row (own hull unbound, the own id absent from the roster, or its authoritative hull at
     * zero: the same test as the own-row gate) ends what the own life carried from frame to frame:
     * the own-burst carry ({@link BurstCarryLaw#kept}) and the own-cloak disagree streak. WHY: both
     * are advanced only inside the own-row block, so a death left them standing through the gap. The
     * carry then armed a full burst window on the respawned hull's first fresh frame (STEP-16
     * suppressed, the escape frozen, the weak tether, for 2 s it never earned); the streak's old
     * start stamp made the new hull's first disagreeing samples force the cloak at once.
     * Called twice a fed frame and idempotent: ahead of the midflight sampler, and at the own-row
     * gate (a rebind between the two cannot skip it). Not covered, same class as the window itself
     * crossing a rebind: a command transfer between two LIVE hulls inside one fresh interval.
     *
     */
    void endOwnLifeCarries(ServerEntityPose ownPose) {
        boolean ownLiveRow = plugin.ownShip != null && ownPose != null && ownPose.hitpoints() > 0f;
        plugin.ownBurstActiveSinceFresh = BurstCarryLaw.kept(plugin.ownBurstActiveSinceFresh, ownLiveRow);
        if (!ownLiveRow) {
            plugin.ownCloakDisagreeStreak = 0;
        }
    }

    /**
     * Every fed frame with a live own ship, BEFORE the fresh-frame {@link #updateOwnBurstLatch}: OR
     * the local own system's {@code isActive()} into {@link PredictReconcileCombatPlugin#ownBurstActiveSinceFresh}, so a one-frame
     * activation on a frame that brings no new snapshot still arms the next fresh frame's latch. Reads
     * the local engine only (no wire input, no wait). Fail-soft: an unreadable system leaves the flag
     * as it was.
     *
     */
    void noteOwnBurstActive(ShipAPI own) {
        try {
            ShipSystemAPI sys = own.getSystem();
            if (sys != null && sys.isActive()) {
                plugin.ownBurstActiveSinceFresh = true;
            }
        } catch (Throwable fault) {
            noteOwnBurstFault(fault);
        }
    }

    /** The own-burst latch's fail-soft catches log their first fault once (a bounded SimpleName token). */
    private void noteOwnBurstFault(Throwable fault) {
        if (!ownBurstFaultLogged) {
            ownBurstFaultLogged = true;
            PilotWatchLog.info("predict own-burst latch fault=" + fault.getClass().getSimpleName()
                    + " (fail-soft: the latch keeps its last state; later faults are not logged)");
        }
    }
}
