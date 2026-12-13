package cc.starsector.client;

import java.util.ArrayList;

import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.MutableStat;

/**
 * STEP-9 CLOCK SERVO — the plugin-side engine seam of
 * the presentation-pacing servo. STEP-7/8 named the client clock deficit: CombatState.traverse()
 * paces combat with an OPEN-LOOP ms-truncated relative Thread.sleep — the sim is credited the
 * PLANNED frame period while the real sleep overshoots (one-sided, never re-measured), so a
 * sleep-paced client can ONLY lose vs wall (0.84–0.87x here at fps:120/540). The owner's fps:9999
 * never-sleep A-test erased the deficit (1.03–1.05; the residual overshoot IS the formula's
 * ms-quantization floor max(f43, 1/fpsTarget)) — confirming the credit model in BOTH directions.
 * This servo closes that open loop with the engine's OWN public time-scale knob: a modifier on
 * engine.getTimeMult(), which CombatEngine.advance multiplies into the per-frame amount (STEP-7
 * disasm offsets 250–272). Each measured frame recovers the engine's RAW pacer credit
 * f5 = amount / getTimeMult() — dividing out our own modifier AND any legitimate time-dilation
 * effect, so the servo never fights a real slow-mo mechanic (it composes multiplicatively with
 * them) — then EMAs pacer-vs-wall and applies the clamped inverse, driving the client's
 * presentation clock to wall-true == the canonical server clock (STEP-8(5): absolute-deadline
 * pacer, exactly 1.0x). Outcomes stay server-owned; this corrects presentation PACING only.
 * Kill switch: -Dcc.predict.clockServo=false.
 *
 * <p>K20 extraction (the 9500-backstop payment, extraction-first as
 * its own gated commit). Own-file per the PredictReconcileCombatPlugin growth-anchor law
 * — a new lane gets its own file:
 * PRCP carries only the delegate touchpoints. MOVED here: the servo statics + {@link ClockServoLaw}
 * instance, the STEP-9 v3 trace state + emitter, the leg-6 announced-sim-speed retarget
 * pair, the I.9 combatSpeedMult latch, the D-M2-5 engine-global timeMult scrub + its
 * lifetime counter, and the servo apply/remove seam. PRCP KEEPS: {@code measureFrameClock} (the
 * frame intake — it also tallies the clock-meter and the overrun witness), the clock-meter
 * fields + {@code logClockMeter} verdict, and the 1 Hz slope/net-rate sampling buffers
 * ({@code sampleRateWindows} — the lane fires it once per filled trace interval; the FoeInterpLane
 * isolation idiom). Every log/HUD string literal is byte-identical to the pre-extraction PRCP —
 * servo-guard.ps1 and verify-servo-replay.ps1 parse the servo-trace and clock-meter lines
 * column-exact. Zero policy change.
 *
 * <p>THE PER-FRAME LAW'S SEAM. The average above answers a frame-rate change seconds
 * late: in an uncapped window the engine credits a 1-2 ms frame 1.852 or 2.000 ms whatever it took, so a change
 * of frame rate ran this whole engine up to 10 % fast or slow for about 4 s. {@link #preStep}, called first in
 * the pre-core input hook, hands such a window to {@link ClockFrameLaw}: inside its regime every frame is
 * stepped by its own wall time (the gap between two {@link ClockFrameStamp} stamps), written to the same stat
 * BEFORE the engine reads it. The average keeps measuring every frame there and is not applied; it takes the
 * stat back at the hook where the regime ends. Outside the regime the code above runs as it always did: a
 * window that never credits under the law's gate gets no stamp plugin and pays a few field tests and the
 * law's floor-credit test (two float compares) a frame. Switch: {@code -Dcc.predict.clockFrameLaw=floor|all|off} (default {@code floor};
 * {@code all} governs every window and is for tests until a real window has measured it).
 */
final class ClockServoLane {

    private final PredictReconcileCombatPlugin plugin;

    private static final String SERVO_MOD_ID = "cc_clock_servo";
    /** Kill switch, read by the clock-meter verdict too (package-private for that one reader). */
    static final boolean SERVO_ENABLED = !"false".equals(System.getProperty("cc.predict.clockServo"));
    /** The CONTROL LAW — constants (TC, min-window, clamp edges + their measured history, outlier
     *  guards) and the decayed-window state live in {@link ClockServoLaw} (I.13
     *  code-motion extraction, game-free so the I.8 replay harness can drive it offline). This lane
     *  keeps the engine seam only: the stat read, the modifier apply, and the trace. */
    private final ClockServoLaw law = new ClockServoLaw();

    /** STEP-9 v3 servo TRACE:
     *  once per wall second emit ONE log line
     *  carrying the interval-true numbers otherwise read off the HUD by eye — fps (the verify-2 cap
     *  underrun to ~400 @ fps:540), the engine's RAW open-loop pacer rate, the CORRECTED rate the player
     *  actually experienced that second (a transient servo-lag overshoot — verify-2's "sim sped to ~1.2x on
     *  an fps spike" — lands HERE), the now-EMA span, the UNCLAMPED target vs the applied mult (shows clamp
     *  railing), and the cumulative C for HUD cross-reference. A verify run now documents itself in
     *  starsector.log ([CC-PILOT-WATCH] servo-trace), transients included. */
    private static final double SERVO_TRACE_PERIOD_SEC = 1.0d;
    private long traceFrames;          // measured frames this interval (fps = frames / wall)
    private double traceWallSec;       // Σ realDt this interval
    private double traceAmountSec;     // Σ corrected amount this interval (interval corrected rate)
    private double tracePacerSec;      // Σ raw pacer credit over the interval's NON-outlier frames
    private double tracePacerWallSec;  // Σ realDt over the SAME non-outlier frames (raw-rate denominator)
    private long traceOutlierFrames;   // frames the outlier guard kept out of the servo window
    private double traceNowMin = Double.POSITIVE_INFINITY; // span of the "now" EMA within the interval
    private double traceNowMax = Double.NEGATIVE_INFINITY;
    private int lastTraceFps = -1;     // last completed interval's fps, surfaced on the HUD sim-rate lines
    // The census window's fps mean/min, accumulated
    // from the 1 Hz trace intervals already computed here (zero new per-frame cost) and drained
    // by RemoteEntityCensus so FPS reads beside the population terms on ONE line.
    private long fpsWinSum;
    private int fpsWinCount;
    private int fpsWinMin = Integer.MAX_VALUE;

    /** I.2' (I.14 trace-touch bundle — the slope/net-rate half stays plugin-side with its buffers):
     *  the cumulative {@code C} carries warmup + spawn-hitch drag forever, so anchor a second
     *  cumulative at the frame the servo window first LOCKS — {@code C_lock} is the corrected-clock
     *  cumulative a verify run should actually read. Re-armed via {@link #resetTrace} (the
     *  no-feed→fed transition resets {@code clientSimTimeSec}). */
    private long lockWallStartNanos = Long.MIN_VALUE; // wall anchor at the servo window's first locked frame
    private double lockClientSimStart;                // clientSimTimeSec at that frame

    /** The server's ANNOUNCED sim-speed (AWSD v5 {@code simSpeedPermille}, 1000 =
     *  1.0x; wire-enforced [250,2000]) — net-thread written at the AWSD fold, render-thread consumed
     *  by {@link #advanceClockServo} (servo target x S). Hold-last by design: the server's speed
     *  persists across round wraps, and an AWSS-only serve never announces ⇒ stays 1000. */
    private volatile int announcedSimSpeedPermille = 1000;
    /** Render-thread edge detect for the retarget (initial 1000 = no log at the default speed). */
    private int simSpeedPermilleApplied = 1000;

    /** The engine multiplies the {@code combatSpeedMult} SETTINGS scalar into every
     *  frame's amount AFTER {@code getTimeMult()} (disasm offsets 251–272), where the servo's divide-out
     *  can't see it — a non-1 value is invisible plant gain the law silently inverts (S=1.25 is canceled
     *  to wall-true; S=2 rails the floor). Latent at this install (S=1); read once lazily and log LOUDLY
     *  if ≠1 so the fight is at least visible in the trace. {@code NaN} = not yet read. */
    private float combatSpeedMultSetting = Float.NaN;

    // run-cumulative APPLIED-mult stats (wall-time-weighted), emitted once
    // at teardown by removeClockServo: the (71c) adjudicator for "is the servo the accelerator".
    // share>1.05 = wall-time the servo ran the sim FAST; share<0.95 = the counter-slow regime
    // (measured live at fps 500+: the open-loop pacer OVER-credits, servo x0.87-0.95).
    private double multStatWallSec;
    private double multStatWeighted;
    private float multStatMin = Float.POSITIVE_INFINITY;
    private float multStatMax = Float.NEGATIVE_INFINITY;
    private double multStatFastSec;
    private double multStatSlowSec;
    private boolean multStatLogged;

    // D-M2-5 — the DD2 engine-global timeMult scrub (see scrubEngineTimeMult): lifetime
    // count of foreign (non-servo) modifier ids stripped; foe-only combats expect 0 — the counter
    // doubles as a free correctness meter (any hit names an unmodeled engine-global writer).
    private long timeMultScrubCount;
    /** One-shot first-sight log latch for the scrub (the counter keeps running). */
    private boolean timeMultScrubLogged;

    // ---------------------------------------------------------------- the per-frame clock law's seam state

    /** The per-frame law's switch: {@code floor} (default), {@code all} or {@code off}; read once a combat. */
    private static final String FRAME_LAW_PROP = "cc.predict.clockFrameLaw";
    private static final double NANOS_TO_SEC = 1.0e-9d;
    /** One line a JVM for a switch word that is none of the three. */
    private static boolean frameLawUnknownWordLogged;

    /** The seam's wall clock: {@code System.nanoTime()} in the game; the rows' rig injects its own. */
    interface NanoClock {
        long nanos();
    }

    private static final NanoClock SYSTEM_CLOCK = new NanoClock() {
        @Override
        public long nanos() {
            return System.nanoTime();
        }
    };

    /** The clock of the hook's and the advance side's phase stamps (never the law's: its clock is the stamp). */
    NanoClock frameClock = SYSTEM_CLOCK;

    /** The per-frame law (pure; its state is one combat's). */
    private final ClockFrameLaw frameLaw;
    private final String frameModeWord;   // the rows' mode= token: floor, all or off
    private final boolean frameFloorMode; // the stamp plugin waits for a floor credit (else: the first hook)
    /** False = {@link #preStep} returns at once: the switch or the servo is off, three faults, or torn down. */
    private boolean frameArmed;
    /** The early stamp, null until the law first needs it (a window that never credits under the gate: never). */
    private ClockFrameStamp stamp;
    private CombatEntityAPI stampEntity;
    /** The law's regime as of the last hook: true = the hook owns the stat and the average is not applied. */
    private boolean frameRegime;
    /** The multiplier the hook wrote for the frame in flight; NaN = it wrote none. */
    private float hookMult = Float.NaN;
    /** The frame in flight was stepped by its own wall time (read off the law right after its decide). */
    private boolean hookGoverned;
    /** combatSpeedMult x the engine's whole steps a frame, read once a combat; NaN = not yet read. */
    private float frameStepScale = Float.NaN;
    private long hookSeenFrames;      // the stamp count at the previous hook
    private boolean lastHookFresh;    // the previous hook saw a stamp taken in its own frame
    private long lastHookNanos;       // the previous hook's phase stamp
    /** sum(amount) - S x sum(realDt) over the measured non-outlier frames since the regime last turned on. */
    private double driftSec;
    private long frameGovernedTotal;  // measured frames stepped by their own wall time, this combat
    private long frameFramesTotal;    // measured frames of the trace intervals already closed, this combat
    private boolean frameRollupLogged;
    private boolean frameDisarmLogged;
    private boolean frameHandBackFaultLogged;
    private boolean frameStepsReadFaultLogged;
    // The trace interval's frame-law sums (reset with the interval).
    private long ivGoverned;
    private float ivMultMin = Float.POSITIVE_INFINITY;
    private float ivMultMax = Float.NEGATIVE_INFINITY;
    // The phase row's running sums, seconds (reset with the interval): hook side, then advance side.
    private boolean phaseHookSampled; // the hook sampled the frame in flight; the advance side takes its half
    private long phaseHookNanos;
    private long phHookN;
    private double phTopHookSum;
    private double phTopHookMax = Double.NEGATIVE_INFINITY;
    private double phDTopSum;
    private double phDTopSq;
    private double phDHookSum;
    private double phDHookSq;
    private double phCreditSum;
    private double phCreditSq;
    private long phAdvN;
    private double phHookAdvSum;
    private double phDAdvSum;
    private double phDAdvSq;
    /** The last printed interval rows (null until one printed): the rows' read of what the log carried. */
    private String lastFrameLawRow;
    private String lastFramePhaseRow;

    ClockServoLane(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
        String word = System.getProperty(FRAME_LAW_PROP);
        this.frameLaw = new ClockFrameLaw(ClockFrameLaw.parse(word));
        this.frameModeWord = frameLaw.mode().name().toLowerCase(java.util.Locale.ROOT);
        this.frameFloorMode = frameLaw.mode() == ClockFrameLaw.Mode.FLOOR;
        this.frameArmed = SERVO_ENABLED && frameLaw.armed();
        if (word != null && !ClockFrameLaw.knownWord(word) && !frameLawUnknownWordLogged) {
            frameLawUnknownWordLogged = true;
            PilotWatchLog.info("predict clock frame-law: unknown switch word (length " + word.length()
                    + ") -> floor");
        }
    }

    /** One measured frame — the {@code measureFrameClock} handoff (pause gaps never reach here):
     *  servo step first, then the per-frame law's advance-side books (only once its stamp plugin exists),
     *  then the trace fold rates raw-vs-corrected off the step's credit. */
    void frame(float amount, double realDt) {
        double rawPacerDt = advanceClockServo(amount, realDt);
        if (stamp != null) {
            foldFrameLawAdvance(amount, realDt, rawPacerDt);
        }
        traceServoFrame(amount, realDt, rawPacerDt);
    }

    /** The announced-sim-speed net-thread write at the AWSD fold; consumed on the render thread by
     *  {@link #advanceClockServo} (volatile handoff, hold-last by design). */
    void noteAnnouncedSimSpeed(int permille) {
        announcedSimSpeedPermille = permille;
    }

    /** The debrief token value ({@code predict_time_scrub_foreign_ids=}). */
    long foreignScrubCount() {
        return timeMultScrubCount;
    }

    /** The clock-meter verdict's lock test ({@code law.wallAccumSec() >= SERVO_MIN_WINDOW_SEC}). */
    boolean windowLocked() {
        return law.wallAccumSec() >= ClockServoLaw.SERVO_MIN_WINDOW_SEC;
    }

    /** The server's announced sim speed S as the servo law holds it (1 = none announced): the tick recorder's
     *  wall tick period is dt / S. */
    float simSpeed() {
        return law.simSpeed();
    }

    /** Reset the servo TRACE state for the no-feed→fed re-anchor
     *  ({@code resetClockMeter}). DELIBERATELY NOT reset: the {@link ClockServoLaw} state
     *  (window + mult) — the plant (fps cap + scheduler) is the same machine across the
     *  no-feed→fed transition, so the fed window starts PRE-LOCKED with the learned mult (I.7's
     *  priming for free) instead of re-paying warmup at the raw deficit. The I.14 post-lock anchor
     *  re-arms on the next locked frame — i.e. immediately — giving C_lock a clean post-reset base
     *  instead of a stale clientSim offset. */
    void resetTrace() {
        frameFramesTotal += traceFrames; // the combat's measured-frame total keeps the dropped interval's frames
        resetFrameLawInterval();
        traceFrames = 0L;
        traceWallSec = 0d;
        traceAmountSec = 0d;
        tracePacerSec = 0d;
        tracePacerWallSec = 0d;
        traceOutlierFrames = 0L;
        traceNowMin = Double.POSITIVE_INFINITY;
        traceNowMax = Double.NEGATIVE_INFINITY;
        lastTraceFps = -1;
        lockWallStartNanos = Long.MIN_VALUE;
        lockClientSimStart = 0d;
    }

    /**
     * One servo step for THIS measured frame (see the field block). Reads the
     * time-mult IN EFFECT when the engine computed this frame's {@code amount} (i.e. before this frame's
     * re-apply), divides it out to recover the engine's raw open-loop pacer credit, folds pacer + wall dt
     * into the decayed window, and re-applies the clamped inverse on {@code engine.getTimeMult()}. Pause
     * gaps never reach here ({@code PredictReconcileCombatPlugin#measureFrameClock} excludes them), so a
     * stale post-pause dt cannot spike the window. Inside the per-frame law's regime ({@link #preStep}) the
     * window folds the same and the re-apply is skipped: the hook owns the stat there, and the average stays
     * warm for the frame the regime ends.
     *
     * @return the raw pacer credit this frame folded into the servo window; {@code amount} unchanged when
     *         the servo is disabled/unavailable (so the v3 trace still rates the engine); {@code NaN} when
     *         the outlier guard excluded the frame or the stat read threw (I.4: a corrected amount must not
     *         masquerade as raw).
     */
    private double advanceClockServo(float amount, double realDt) {
        // Consume the ANNOUNCED sim-speed (net-thread written at the AWSD fold)
        // — retarget the law on the render thread that owns it, one loud line per change. With
        // the servo OFF the announcement is unconsumable (presentation free-runs 1.0×) — say so.
        int permille = announcedSimSpeedPermille;
        if (permille != simSpeedPermilleApplied) {
            simSpeedPermilleApplied = permille;
            float s = permille / 1000f;
            law.setSimSpeed(s);
            PilotWatchLog.info("predict sim-speed: server announced " + fmt2(s) + "x (permille="
                    + permille + ") -> servo retargeted"
                    + (SERVO_ENABLED ? "" : " (cc.predict.clockServo=false — NOT consumable;"
                            + " presentation free-runs 1.0x)"));
        }
        if (realDt >= ClockServoLaw.SERVO_OUTLIER_DT_SEC) {
            return Double.NaN; // hitch outlier — real time jumped (load/GC); its ratio is meaningless
        }
        if (!SERVO_ENABLED || plugin.vanillaWindow || plugin.engine == null) {
            // servo off/unavailable — or a TRUE-VANILLA compare window: the law never
            // folds and no modifier of ours is ever applied, so amount IS the raw credit (the clock
            // meter keeps rating the engine's own stock pacing).
            return ClockServoLaw.passthroughRawCredit(amount);
        }
        try {
            MutableStat timeMult = plugin.engine.getTimeMult();
            if (timeMult == null) {
                // 1290 (81) R6: UNEXPECTED null (the knob-off/vanilla-window passthroughs above
                // are deliberate and stay silent) — the clock silently runs open-loop.
                FallbackAnnounce.announceOnce("r6-timemult-null",
                        "engine.getTimeMult() null -> servo passthrough (open-loop clock)");
                return ClockServoLaw.passthroughRawCredit(amount);
            }
            double rawPacerDt = law.fold(amount, realDt, timeMult.getModifiedValue());
            if (!Double.isNaN(rawPacerDt) && law.applyReady() && !frameRegime) {
                timeMult.modifyMult(SERVO_MOD_ID, law.mult());
            }
            return rawPacerDt;
        } catch (Throwable ignore) {
            // the servo is presentation-side pacing; never break the run on a stat hiccup. NaN, not amount
            // (I.4): with a mult possibly applied, amount is CORRECTED — folding it into the trace's raw=
            // column as if raw would silently mislabel that second; excluded-as-outlier is the honest bucket.
            return Double.NaN;
        }
    }

    /**
     * D-M2-5 — the DD2 ENGINE-GLOBAL timeMult scrub:
     * on the client the engine-global {@code engine.getTimeMult()} stat belongs to the STEP-9
     * clock servo ALONE ({@link #SERVO_MOD_ID}). The engine's own stat scripts write it for the
     * PLAYER-branch ship ({@code PhaseCloakStats} + {@code TemporalShellStats} —
     * the O9 census: both self-unmodify on the non-player branch every tick), which on a replica
     * presentation would slow THIS whole engine while the server's world marches on. Strip every
     * foreign modifier id each frame — called BEFORE the paused early-return in
     * {@code PredictReconcileCombatPlugin#advance} (the player branch advances even while paused
     * via {@code advanceEvenIfPaused}) and BEFORE {@link #advanceClockServo} (its multInEffect
     * read must see a servo-only mult or the fold mislabels the frame). CME-safe:
     * {@code unmodify(id)} mutates all three live mod maps, so the key lists are COPIED first.
     * Engine-global ONLY — per-ship {@code stats.getTimeMult()} is the faithful per-ship time lane
     * and is never touched (shared-time-contract OWNER-DECIDED #1). The lifetime counter doubles
     * as a correctness meter (foe-only combats expect 0 — any hit names an unmodeled engine-global
     * writer); it rides the debrief via {@code PredictReconcileCombatPlugin#logTimeMultScrubMeter}.
     */
    void scrubEngineTimeMult() {
        if (plugin.engine == null) {
            return;
        }
        try {
            MutableStat timeMult = plugin.engine.getTimeMult();
            if (timeMult == null) {
                return;
            }
            java.util.LinkedHashSet<String> foreign = null;
            foreign = collectForeignTimeMultIds(timeMult.getMultMods(), foreign);
            foreign = collectForeignTimeMultIds(timeMult.getFlatMods(), foreign);
            foreign = collectForeignTimeMultIds(timeMult.getPercentMods(), foreign);
            if (foreign == null) {
                return;
            }
            for (String id : foreign) {
                timeMult.unmodify(id);
            }
            timeMultScrubCount += foreign.size();
            if (!timeMultScrubLogged) {
                timeMultScrubLogged = true;
                PilotWatchLog.info("predict engine-timemult-scrub: FIRST foreign engine-global"
                        + " timeMult modifier(s) stripped ids=" + foreign
                        + " (servo-only law; lifetime counter rides the debrief)");
            }
        } catch (Throwable ignore) {
            // the scrub is a presentation-side guard; never break the frame
        }
    }

    /** {@link #scrubEngineTimeMult} helper: fold this live mod map's non-servo keys (COPIED —
     *  never iterate a map {@code unmodify} mutates) into {@code out} ({@code null} until the
     *  first hit; a set so an id present in two maps counts once). */
    private static java.util.LinkedHashSet<String> collectForeignTimeMultIds(
            java.util.Map<String, MutableStat.StatMod> mods, java.util.LinkedHashSet<String> out) {
        if (mods == null || mods.isEmpty()) {
            return out;
        }
        for (String id : new ArrayList<String>(mods.keySet())) {
            if (!SERVO_MOD_ID.equals(id)) {
                if (out == null) {
                    out = new java.util.LinkedHashSet<String>();
                }
                out.add(id);
            }
        }
        return out;
    }

    /**
     * STEP-9 v3 — fold ONE measured frame into the servo trace interval and emit the once-per-second
     * trace line when the interval fills ({@link #SERVO_TRACE_PERIOD_SEC}). {@code rawPacerDt} is what
     * {@link #advanceClockServo} folded into its window ({@code NaN} = outlier-excluded). {@code raw} vs
     * {@code corrected} is the servo's whole job in one line; {@code corrected} far above 1.0 for a second
     * is the verify-2 fps-spike overshoot, now measurable without recording software. Fail-soft by
     * construction (pure arithmetic + the proven {@link PilotWatchLog} seam).
     *
     * <p>Inside the per-frame law's regime the line's {@code servo=} and {@code target=} are the PASSIVE
     * average's (what the average would apply; the stat holds the hook's multiplier instead), and the
     * servo-rollup's applied-mult stats take the hook's multiplier on every frame the hook wrote one. The
     * per-frame law's own interval rows print right after the line ({@link #logFrameLawInterval}).
     */
    private void traceServoFrame(float amount, double realDt, double rawPacerDt) {
        // Fold the mult ACTUALLY in effect this frame (1.0 during warmup/off —
        // nothing applied then) into the run-cumulative stats removeClockServo emits.
        float applied = !Float.isNaN(hookMult) ? hookMult : SERVO_ENABLED && !plugin.vanillaWindow
                && law.wallAccumSec() >= ClockServoLaw.SERVO_MIN_WINDOW_SEC ? law.mult() : 1f;
        multStatWallSec += realDt;
        multStatWeighted += applied * realDt;
        if (applied < multStatMin) {
            multStatMin = applied;
        }
        if (applied > multStatMax) {
            multStatMax = applied;
        }
        if (applied > 1.05f) {
            multStatFastSec += realDt;
        } else if (applied < 0.95f) {
            multStatSlowSec += realDt;
        }
        traceFrames++;
        traceWallSec += realDt;
        traceAmountSec += amount;
        if (Double.isNaN(rawPacerDt)) {
            traceOutlierFrames++;
        } else {
            tracePacerSec += rawPacerDt;
            tracePacerWallSec += realDt;
        }
        if (law.wallAccumSec() >= ClockServoLaw.SERVO_MIN_WINDOW_SEC) {
            // I.2′: anchor the post-lock cumulative at the first locked frame (re-armed by resetClockMeter).
            if (lockWallStartNanos == Long.MIN_VALUE) {
                lockWallStartNanos = System.nanoTime();
                lockClientSimStart = plugin.clientSimTimeSec;
            }
            double now = law.corrAccumSec() / law.wallAccumSec();
            if (now < traceNowMin) {
                traceNowMin = now;
            }
            if (now > traceNowMax) {
                traceNowMax = now;
            }
        }
        if (traceWallSec < SERVO_TRACE_PERIOD_SEC) {
            return;
        }
        lastTraceFps = (int) Math.round(traceFrames / traceWallSec);
        fpsWinSum += lastTraceFps;
        fpsWinCount++;
        if (lastTraceFps < fpsWinMin) {
            fpsWinMin = lastTraceFps;
        }
        double wallSec = (System.nanoTime() - plugin.combatWallStartNanos) / 1_000_000_000.0d;
        // The 1 Hz slope/net-rate sampling rides the trace cadence by design (I.3);
        // the buffers and their readers stay plugin-side (K20 extraction seam).
        plugin.sampleRateWindows(wallSec);
        // I.9: first emission reads combatSpeedMult once; ≠1 logs loudly (the servo silently inverts it).
        if (Float.isNaN(combatSpeedMultSetting)) {
            combatSpeedMultSetting = readCombatSpeedMult();
            if (combatSpeedMultSetting != 1f) {
                PilotWatchLog.info("predict clock servo I.9 WARNING: combatSpeedMult="
                        + fmt2(combatSpeedMultSetting) + " ≠ 1 — invisible plant gain; the servo will fight"
                        + " it (cancel toward wall-true or rail a clamp). S= rides every servo-trace line.");
            }
        }
        String raw = tracePacerWallSec > 0d ? fmt2(tracePacerSec / tracePacerWallSec) : "n/a";
        String nowSpan = traceNowMin <= traceNowMax
                ? fmt2(traceNowMin) + ".." + fmt2(traceNowMax) : "warmup";
        // I.4 companion: `now` with OUR mult divided back out — disambiguates servo action from a legitimate
        // dilation mechanic (now≈1 + nowEx≈raw = servo correcting; now<1 + nowEx<raw = real slow-mo active).
        String nowEx = law.wallAccumSec() >= ClockServoLaw.SERVO_MIN_WINDOW_SEC && law.mult() > 0f
                ? fmt2(law.corrAccumSec() / law.wallAccumSec() / law.mult()) : "warmup";
        String target = (law.wallAccumSec() >= ClockServoLaw.SERVO_MIN_WINDOW_SEC && law.pacerAccumSec() > 0d)
                ? fmt2(law.wallAccumSec() / law.pacerAccumSec()) : "warmup";
        String cumulative = wallSec > 0.001d ? fmt2(plugin.clientSimTimeSec / wallSec) : "n/a";
        double lockWallSec = lockWallStartNanos != Long.MIN_VALUE
                ? (System.nanoTime() - lockWallStartNanos) / 1_000_000_000.0d : 0d;
        String cLock = lockWallSec > 0.5d ? fmt2((plugin.clientSimTimeSec - lockClientSimStart) / lockWallSec) : "n/a";
        PilotWatchLog.info("predict clock servo-trace [t=" + fmt2(wallSec) + "s]: fps=" + lastTraceFps
                + " raw=" + raw + " corrected=" + fmt2(traceAmountSec / traceWallSec)
                + " now=" + servoNowRate() + " [" + nowSpan + "]" + " nowEx=" + nowEx
                + " target=" + target + " servo=" + servoState()
                + " outliers=" + traceOutlierFrames + "/" + traceFrames
                + " C=" + cumulative + " C_lock=" + cLock
                + (law.simSpeed() != 1f ? " speed=" + fmt2(law.simSpeed()) : "")
                + (!Float.isNaN(combatSpeedMultSetting) && combatSpeedMultSetting != 1f
                        ? " S=" + fmt2(combatSpeedMultSetting) : ""));
        frameFramesTotal += traceFrames;
        if (stamp != null) {
            logFrameLawInterval(wallSec, traceFrames);
        }
        traceFrames = 0L;
        traceWallSec = 0d;
        traceAmountSec = 0d;
        tracePacerSec = 0d;
        tracePacerWallSec = 0d;
        traceOutlierFrames = 0L;
        traceNowMin = Double.POSITIVE_INFINITY;
        traceNowMax = Double.NEGATIVE_INFINITY;
    }

    /** Drop the servo modifier and re-neutralize (idempotent; teardown hygiene). The per-frame
     *  law ends here too: its rollup row prints (once, whatever the mode), its hook is disarmed and its stamp
     *  plugin is retired and removed. */
    void removeClockServo() {
        // One servo-rollup line per combat (latched — remove is idempotent).
        if (!multStatLogged && multStatWallSec > 0.5d) {
            multStatLogged = true;
            PilotWatchLog.info("predict clock servo-rollup: mult mean=" + fmt2(multStatWeighted
                    / multStatWallSec) + " min=" + fmt2(multStatMin) + " max=" + fmt2(multStatMax)
                    + " share>1.05=" + fmt2(100d * multStatFastSec / multStatWallSec)
                    + "% share<0.95=" + fmt2(100d * multStatSlowSec / multStatWallSec)
                    + "% wall=" + fmt2(multStatWallSec) + "s");
        }
        if (!frameRollupLogged) {
            frameRollupLogged = true;
            PilotWatchLog.info(frameLawRollupRow());
        }
        frameArmed = false;
        frameRegime = false;
        hookMult = Float.NaN;
        if (stamp != null) {
            stamp.retire(); // the engine's own sweep drops an expired plugin, whatever the remove below does
        }
        try {
            if (plugin.engine != null && plugin.engine.getTimeMult() != null) {
                plugin.engine.getTimeMult().unmodify(SERVO_MOD_ID);
            }
            if (plugin.engine != null && stampEntity != null) {
                plugin.engine.removeEntity(stampEntity);
            }
        } catch (Throwable ignore) {
            // teardown is best-effort
        }
        stampEntity = null;
        law.neutralize();
    }

    /** The instantaneous (servo-window) corrected clock rate as a display string, {@code …}
     *  during warmup. The cumulative HUD {@code C} value carries the warmup + spawn-hitch seconds forever
     *  (the owner's fps:540 verify read 0.98–0.99 from that drag alone), so this shows what the corrected
     *  clock is doing NOW — the number a verify run should read (expect ≈1.00). */
    String servoNowRate() {
        if (law.wallAccumSec() < ClockServoLaw.SERVO_MIN_WINDOW_SEC) {
            return "…";
        }
        return fmt2(law.corrAccumSec() / law.wallAccumSec());
    }

    /** STEP-9 v3 — the last completed trace interval's fps for the HUD sim-rate lines ({@code …}
     *  until the first interval fills). The owner's verify-2 observations all tracked framerate (cap
     *  underrun to ~400, overshoot on fps spikes), so the HUD now carries the number beside the rates. */
    String fpsState() {
        return lastTraceFps >= 0 ? Integer.toString(lastTraceFps) : "…";
    }

    /** The census window's trace-interval fps as {@code mean/min} ("-" before the
     *  first interval), and reset the window (render thread; one caller per census line). */
    String fpsWindowTake() {
        String out = fpsWindowPeek();
        fpsWinSum = 0L;
        fpsWinCount = 0;
        fpsWinMin = Integer.MAX_VALUE;
        return out;
    }

    /** The window WITHOUT the reset — safe to read from the net-thread
     *  backstops (a racy diagnostic read at worst; the drain stays render-thread-only). */
    String fpsWindowPeek() {
        int count = fpsWinCount;
        return count == 0 ? "-" : (fpsWinSum / count) + "/" + fpsWinMin;
    }

    /** Short servo state for the HUD/log lines: {@code x1.19}, {@code warmup}, or {@code off}.
     *  Inside the per-frame law's regime the figure is the passive average's (what it would apply), not the
     *  multiplier the hook wrote for the frame. */
    String servoState() {
        if (!SERVO_ENABLED || plugin.vanillaWindow) {
            return "off"; // vanilla: window — servo silenced; init logged the why
        }
        if (law.wallAccumSec() < ClockServoLaw.SERVO_MIN_WINDOW_SEC) {
            return "warmup";
        }
        return "x" + fmt2(law.mult());
    }

    /** {@link #nextStepScale}'s own once-read copy of the {@code combatSpeedMult} scalar (the I.9 latch keeps its first-emission warning). */
    private float stepScaleCombatSpeedMult = Float.NaN;

    /**
     * The scale the engine applies to the NEXT frame's clamped raw step:
     *
     * the engine time mult as it stands NOW times the settings scalar. Called after
     * {@link #advanceClockServo}'s apply in the same plugin pass, it is the mult the next engine step
     * reads (the servo is the stat's one client writer: the D-M2-5 scrub). NaN when unreadable.
     * No product code reads it;
     * {@code ClockFrameLawRows} pins it. One stat read a frame.
     *
     * <p>Inside the per-frame law's regime the next step's multiplier is not written yet (the next hook
     * decides it), so the return is the announced sim speed times the settings scalar: the law never lets one
     * engine sub-step exceed that scale times the engine's own 1/30 s cap, so the return bounds the next
     * engine step's length.
     */
    float nextStepScale() {
        try {
            if (plugin.engine == null) {
                return Float.NaN;
            }
            MutableStat timeMult = plugin.engine.getTimeMult();
            if (timeMult == null) {
                return Float.NaN;
            }
            if (Float.isNaN(stepScaleCombatSpeedMult)) {
                stepScaleCombatSpeedMult = readCombatSpeedMult();
            }
            if (frameRegime) {
                return law.simSpeed() * stepScaleCombatSpeedMult;
            }
            return timeMult.getModifiedValue() * stepScaleCombatSpeedMult;
        } catch (Throwable unreadable) {
            return Float.NaN;
        }
    }

    // ---------------------------------------------------------------- the per-frame clock law's seam

    /**
     * The per-frame clock law's hook: decides THIS frame's engine time multiplier and writes it before the
     * engine reads it. Called first in the pre-core input hook with the engine's raw credit of the frame
     * (seconds, before any time multiplier; (0, 1/30] in practice, any garbage tolerated).
     *
     *
     * <p>In order. Not armed (the switch or the servo is off, a vanilla compare window, no engine, three
     * faults, torn down): return. No stamp plugin yet: it is added on the first raw credit under the law's gate
     * ({@link ClockFrameLaw#isFloorCredit}; mode {@code all}: on the first call) and the call returns, so a
     * window that never credits under the gate pays that test (two float compares) here and never gets the plugin. Then
     * {@link #governAtHook}: this frame's stamp gap, the regime latch, and
     * <ul>
     * <li>regime on, engine paused (the engine's own pause flag: a paused frame still carries a full amount):
     * not governed, the carry dropped, the stat left alone;</li>
     * <li>regime on: a foreign modifier scrubbed, then {@link ClockFrameLaw#decide}'s multiplier written;</li>
     * <li>the regime ended at this call: the stat handed back to the average ({@link #handBack});</li>
     * <li>else nothing is written: the average's post-step apply stands.</li>
     * </ul>
     *
     * <p>Never throws: the engine turns a throw from this hook into a combat crash. A throw inside counts a
     * fault ({@link #hookFault}): the frame runs on the average, and the third fault disarms the law for the
     * combat with one log line.
     *
     *
     * <p>Frame-loop cost once the stamp plugin exists: one clock read (the phase row's hook stamp), the law's
     * few float operations, the phase row's running sums and, inside the regime, one stat write (it replaces
     * the average's post-step one). No allocation, no logging.
     *
     *
     */
    void preStep(float rawCredit) {
        try {
            if (!frameArmed || plugin.vanillaWindow || plugin.engine == null) {
                return;
            }
            if (stamp == null) {
                if (frameFloorMode && !ClockFrameLaw.isFloorCredit(rawCredit)) {
                    return;
                }
                ClockFrameStamp fresh = new ClockFrameStamp();
                stampEntity = plugin.engine.addLayeredRenderingPlugin(fresh);
                stamp = fresh; // its first stamp lands a frame or two on, when the engine has taken the add
                return;
            }
            governAtHook(rawCredit);
        } catch (Throwable t) {
            hookFault();
        }
    }

    /** {@link #preStep}'s body once the stamp plugin exists. May throw: the caller's catch counts it. */
    private void governAtHook(float rawCredit) {
        ClockFrameStamp s = stamp;
        long hookNanos = frameClock.nanos();
        long seen = s.frames();
        long advanced = seen - hookSeenFrames;
        boolean fresh = advanced != 0L;
        // Two stamps = this frame's AND the frame before's, seen by two hooks in a row: a gap that spans a
        // frame without a stamp is no frame's wall time.
        boolean ready = fresh && lastHookFresh;
        double dt = ready ? (s.lastNanos() - s.prevNanos()) * NANOS_TO_SEC : 0d;
        double hookGap = (hookNanos - lastHookNanos) * NANOS_TO_SEC;
        boolean phaseFrame = ready && advanced == 1L;
        hookSeenFrames = seen;
        lastHookFresh = fresh;
        lastHookNanos = hookNanos;
        hookMult = Float.NaN;
        hookGoverned = false;
        phaseHookSampled = false;

        boolean was = frameRegime;
        frameLaw.stampsReady(ready);
        boolean on = frameLaw.noteCredit(rawCredit, dt);
        frameRegime = on;
        boolean paused = plugin.engine.isPaused();
        if (on) {
            if (!was) {
                driftSec = 0d; // the drift books restart with the regime
            }
            if (paused) {
                frameLaw.paused();
            } else {
                MutableStat timeMult = plugin.engine.getTimeMult();
                if (timeMult == null) {
                    hookFault(); // nothing to write to
                    return;
                }
                if (!servoOnly(timeMult)) {
                    scrubEngineTimeMult();
                }
                if (Float.isNaN(frameStepScale)) {
                    float scale = readCombatSpeedMult() * readCombatStepsPerFrame();
                    frameStepScale = scale == scale ? scale : 0f; // a NaN setting: every frame a stall
                }
                float m = frameLaw.decide(dt, rawCredit, law.simSpeed(), frameStepScale);
                hookGoverned = frameLaw.lastGoverned();
                timeMult.modifyMult(SERVO_MOD_ID, m);
                hookMult = m;
            }
        } else if (was) {
            handBack(plugin.engine.getTimeMult());
        }
        if (phaseFrame && !paused) {
            double topHook = (hookNanos - s.lastNanos()) * NANOS_TO_SEC;
            phHookN++;
            phTopHookSum += topHook;
            if (topHook > phTopHookMax) {
                phTopHookMax = topHook;
            }
            phDTopSum += dt;
            phDTopSq += dt * dt;
            phDHookSum += hookGap;
            phDHookSq += hookGap * hookGap;
            phCreditSum += rawCredit;
            phCreditSq += (double) rawCredit * rawCredit;
            phaseHookSampled = true;
            phaseHookNanos = hookNanos;
        }
    }

    /**
     * A throw inside {@link #preStep} (or a stat that is not there): the frame is not governed. The law counts
     * the fault and drops its carry, then the stat is handed back to the average inside its own guard, so the
     * frame runs on the average's multiplier and never on the previous frame's governed one. The third fault
     * disarms the law for the combat: one log line, and {@link #preStep} returns at once from then on. Never
     * throws.
     */
    private void hookFault() {
        frameLaw.fault();
        hookMult = Float.NaN;
        hookGoverned = false;
        phaseHookSampled = false;
        frameRegime = frameLaw.regime();
        try {
            if (plugin.engine != null) {
                handBack(plugin.engine.getTimeMult());
            }
        } catch (Throwable t) {
            if (!frameHandBackFaultLogged) {
                frameHandBackFaultLogged = true;
                PilotWatchLog.info("predict clock frame-law: the hand-back write failed after a hook fault ("
                        + t.getClass().getSimpleName() + "); the stat keeps its last value this frame");
            }
        }
        if (!frameLaw.armed()) {
            frameArmed = false;
            if (!frameDisarmLogged) {
                frameDisarmLogged = true;
                PilotWatchLog.info("predict clock frame-law: disarmed for this combat after "
                        + frameLaw.faults() + " hook faults; the average runs the clock");
            }
        }
    }

    /** The stat handed back to the average, before the engine's read: its multiplier when its window is
     *  ready, else no modifier of ours at all (what the stat holds when this law never ran). */
    private void handBack(MutableStat timeMult) {
        if (timeMult == null) {
            return;
        }
        if (law.applyReady()) {
            timeMult.modifyMult(SERVO_MOD_ID, law.mult());
        } else {
            timeMult.unmodify(SERVO_MOD_ID);
        }
    }

    /** The cheap test before the hook's write: the stat carries nothing, or our one multiplier and nothing
     *  else (the id is looked up; a lone foreign multiplier is not ours). False = {@link #scrubEngineTimeMult}
     *  runs. No allocation. */
    private static boolean servoOnly(MutableStat timeMult) {
        java.util.Map<String, MutableStat.StatMod> flat = timeMult.getFlatMods();
        java.util.Map<String, MutableStat.StatMod> percent = timeMult.getPercentMods();
        java.util.Map<String, MutableStat.StatMod> mult = timeMult.getMultMods();
        return (flat == null || flat.isEmpty()) && (percent == null || percent.isEmpty())
                && (mult == null || mult.isEmpty() || (mult.size() == 1 && mult.containsKey(SERVO_MOD_ID)));
    }

    /** The advance side of one measured frame, once the stamp plugin exists: the phase row's advance half
     *  (one more clock read, only on a frame the hook sampled), the governed-frame counts off the hook's
     *  flag, and the drift books. */
    private void foldFrameLawAdvance(float amount, double realDt, double rawPacerDt) {
        if (phaseHookSampled) {
            phaseHookSampled = false;
            phAdvN++;
            phHookAdvSum += (frameClock.nanos() - phaseHookNanos) * NANOS_TO_SEC;
            phDAdvSum += realDt;
            phDAdvSq += realDt * realDt;
        }
        if (hookGoverned) {
            hookGoverned = false; // one count a hook
            frameGovernedTotal++;
            ivGoverned++;
            if (hookMult < ivMultMin) {
                ivMultMin = hookMult;
            }
            if (hookMult > ivMultMax) {
                ivMultMax = hookMult;
            }
        }
        if (frameRegime && !Double.isNaN(rawPacerDt)) {
            driftSec += amount - (double) law.simSpeed() * realDt;
        }
    }

    /** The per-frame law's rows of one filled trace interval, printed right after its servo-trace line with
     *  the same {@code [t=..s]}; then the interval's sums restart. */
    private void logFrameLawInterval(double wallSec, long frames) {
        String lawRow = frameLawIntervalRow(wallSec, frames);
        if (lawRow != null) {
            lastFrameLawRow = lawRow;
            PilotWatchLog.info(lawRow);
        }
        String phaseRow = framePhaseRow(wallSec);
        if (phaseRow != null) {
            lastFramePhaseRow = phaseRow;
            PilotWatchLog.info(phaseRow);
        }
        resetFrameLawInterval();
    }

    /**
     * The per-frame law's interval row, or null when the interval held no governed frame:
     * {@code predict clock frame-law [t=..s]: mode= ff=<governed>/<frames> ffMult=<min>..<max> carry=<ms>
     * clips=<n> dropped=<ms> drift=<ms> faults=<n>}. {@code ff} = the interval's measured frames the law
     * stepped by their own wall time, over its measured frames (the servo-trace line's own count);
     * {@code ffMult} = the span of the multipliers written for them; {@code carry} = the sim time owed right
     * now. {@code clips}, {@code dropped} and {@code faults} are the combat's running totals. {@code dropped}
     * is SIGNED: the sim time the law gave up for good, the excess of every clip plus every carry a pause, a
     * fault or the regime's end discarded (positive = wall time the sim never ran). {@code faults} = hook
     * faults plus stamp faults. {@code drift} = sum(amount) - S x sum(realDt) over the measured non-outlier
     * frames since the regime last turned on: it is read off the ADVANCE clock, which the law never uses, so
     * it shows a bias the law cannot see in itself.
     */
    private String frameLawIntervalRow(double wallSec, long frames) {
        if (ivGoverned <= 0L) {
            return null;
        }
        return "predict clock frame-law [t=" + fmt2(wallSec) + "s]: mode=" + frameModeWord
                + " ff=" + ivGoverned + "/" + frames
                + " ffMult=" + fmt3(ivMultMin) + ".." + fmt3(ivMultMax)
                + " carry=" + fmt2(frameLaw.carrySec() * 1000d)
                + " clips=" + frameLaw.clips()
                + " dropped=" + fmt2(frameLaw.droppedSec() * 1000d)
                + " drift=" + fmt2(driftSec * 1000d)
                + " faults=" + frameFaults();
    }

    /**
     * The phase row, or null when the interval sampled no frame: {@code predict clock frame-phase [t=..s]:
     * fps= top_to_hook_ms=<mean>/<max> hook_to_adv_ms=<mean> sd_dTop_ms= sd_dHook_ms= sd_dAdv_ms=
     * sd_credit_ms=}. It measures what the law's model assumed: how steady the early stamp is against the
     * hook's and the advance's own clocks. {@code top_to_hook} = the stamp to the hook of one frame;
     * {@code hook_to_adv} = the hook to this lane's advance-side call; each {@code sd_} = the standard
     * deviation of that clock's frame-to-frame gap (the advance's = the measured {@code realDt}), and of the
     * engine's raw credit. A frame is sampled when it is not paused and its stamp, the stamp of the frame
     * before and the hook of the frame before all exist. Running sums only: no buffer.
     */
    private String framePhaseRow(double wallSec) {
        if (phHookN <= 0L) {
            return null;
        }
        return "predict clock frame-phase [t=" + fmt2(wallSec) + "s]: fps=" + lastTraceFps
                + " top_to_hook_ms=" + fmt3(1000d * phTopHookSum / phHookN) + "/" + fmt3(1000d * phTopHookMax)
                + " hook_to_adv_ms=" + (phAdvN > 0L ? fmt3(1000d * phHookAdvSum / phAdvN) : "n/a")
                + " sd_dTop_ms=" + fmt3(sdMs(phDTopSum, phDTopSq, phHookN))
                + " sd_dHook_ms=" + fmt3(sdMs(phDHookSum, phDHookSq, phHookN))
                + " sd_dAdv_ms=" + (phAdvN > 0L ? fmt3(sdMs(phDAdvSum, phDAdvSq, phAdvN)) : "n/a")
                + " sd_credit_ms=" + fmt3(sdMs(phCreditSum, phCreditSq, phHookN));
    }

    /**
     * The per-frame law's teardown row, printed once a combat whatever the mode: {@code predict clock
     * frame-law-rollup: mode= stamp=<present|absent> governed=<n>/<frames> regimeOn=<s>s entries=<n> clips=
     * dropped=<ms> drift=<ms> faults=}. {@code stamp=present} = the stamp plugin was added AND stamped at
     * least one frame (added but never rendered reads absent). {@code governed} = the measured frames stepped
     * by their own wall time, over all measured frames. {@code entries} = the times the regime turned on, a
     * re-entry after one frame without a stamp included. {@code dropped} (signed) and {@code faults} as on the
     * interval row; {@code drift} = the last regime's.
     */
    String frameLawRollupRow() {
        return "predict clock frame-law-rollup: mode=" + frameModeWord
                + " stamp=" + (stamp != null && stamp.frames() > 0L ? "present" : "absent")
                + " governed=" + frameGovernedTotal + "/" + (frameFramesTotal + traceFrames)
                + " regimeOn=" + fmt2(frameLaw.regimeOnSec()) + "s"
                + " entries=" + frameLaw.entries()
                + " clips=" + frameLaw.clips()
                + " dropped=" + fmt2(frameLaw.droppedSec() * 1000d)
                + " drift=" + fmt2(driftSec * 1000d)
                + " faults=" + frameFaults();
    }

    /** True while the per-frame law owns the engine's time multiplier (its regime as of the last hook). */
    boolean frameRegime() {
        return frameRegime;
    }

    /** The last printed {@code frame-law} interval row, null before the first. */
    String lastFrameLawRow() {
        return lastFrameLawRow;
    }

    /** The last printed {@code frame-phase} interval row, null before the first. */
    String lastFramePhaseRow() {
        return lastFramePhaseRow;
    }

    /** Every throw the per-frame law's seam swallowed: the hook's faults plus the stamp's (&gt;= 0). */
    private int frameFaults() {
        return frameLaw.faults() + (stamp != null ? stamp.faults() : 0);
    }

    private void resetFrameLawInterval() {
        ivGoverned = 0L;
        ivMultMin = Float.POSITIVE_INFINITY;
        ivMultMax = Float.NEGATIVE_INFINITY;
        phHookN = 0L;
        phTopHookSum = 0d;
        phTopHookMax = Double.NEGATIVE_INFINITY;
        phDTopSum = 0d;
        phDTopSq = 0d;
        phDHookSum = 0d;
        phDHookSq = 0d;
        phCreditSum = 0d;
        phCreditSq = 0d;
        phAdvN = 0L;
        phHookAdvSum = 0d;
        phDAdvSum = 0d;
        phDAdvSq = 0d;
    }

    /** A standard deviation in ms off running sums held in seconds; 0 for fewer than two samples. */
    private static double sdMs(double sum, double sumSq, long n) {
        if (n < 2L) {
            return 0d;
        }
        double mean = sum / n;
        double var = sumSq / n - mean * mean;
        return var > 0d ? Math.sqrt(var) * 1000d : 0d;
    }

    /** The engine's whole steps a frame, as the engine reads it (the {@code combatStepsPerFrame} setting,
     *  rounded); 1 on any read failure, said once. The dev-mode five-step key combo is not seen here.
     * */
    private float readCombatStepsPerFrame() {
        try {
            return Math.round(com.fs.starfarer.api.Global.getSettings().getFloat("combatStepsPerFrame"));
        } catch (Throwable t) {
            if (!frameStepsReadFaultLogged) {
                frameStepsReadFaultLogged = true;
                PilotWatchLog.info("predict clock frame-law: combatStepsPerFrame unreadable ("
                        + t.getClass().getSimpleName() + ") -> 1");
            }
            return 1f;
        }
    }

    /** I.9: the {@code combatSpeedMult} settings scalar, read via the public settings API; {@code 1} on any
     *  read failure (the engine's own default). */
    private static float readCombatSpeedMult() {
        try {
            return com.fs.starfarer.api.Global.getSettings().getFloat("combatSpeedMult");
        } catch (Throwable ignore) {
            return 1f;
        }
    }

    /** Two-decimal format, ROOT locale (grep-stable) — own copy per the FoeFacingLane lane idiom. */
    private static String fmt2(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    /** Three decimals, ROOT locale: the per-frame law's multipliers and the phase row's milliseconds. */
    private static String fmt3(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }
}
