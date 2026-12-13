package cc.starsector.client;

import cc.starsector.client.net.ServerEntityPose;
import cc.starsector.client.net.ServerSnapshotFrame;
import cc.starsector.client.net.WireWorldLaw;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.CombatUIAPI;
import com.fs.starfarer.api.combat.CombatViewOffsetAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemSpecAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.plugins.ShipSystemStatsScript;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;
import org.lwjgl.util.vector.Vector2f;

/**
 * THE WIRE-BOUND LANDING, knob {@code cc.predict.ownJumpBind} = {@code off|meter|apply}
 * (default {@code apply}; invalid values THROW at class load). WHY: the engine fixes a displacer's landing
 * at the tick the press is consumed (the place plus the range along the velocity, then the free-spot
 * rings). The kit runs that rule on its own press frame and the server one round trip later on the same
 * ship, so the two landings sit tens to hundreds of su apart and a chain compounds the gap into a snap
 * at the fence. The server and the wire stay as they are: the kit stops trusting its own press-frame
 * landing and BINDS its landing from the wire.
 * <ul>
 * <li>win = the server's accept tick: the first own wire row whose system state shows the charge-up
 *     (under a label gap, back-dated by the row's effect level). wout = win + the charge-in in ticks - 1 =
 *     the server's landing tick.</li>
 * <li>X = the server's landing: {@link DisplacerLandingLaw} on the own state at win. Before win shows,
 *     an ESTIMATE: the newest own row carried to the predicted accept tick (the press label plus the
 *     session's round trip in ticks, rounded up; once the wire passes that tick with no accept shown, the
 *     label after the newest: {@code predEff}) at constant acceleration from the one-label velocity
 *     difference. A per-label velocity change above {@link #IMPULSE_FACTOR} times the ship's own thrust
 *     per tick is a contact impulse: it is already in the row's velocity, so the acceleration term drops
 *     for that label. While the previous jump's server landing is still ahead of the newest label, the
 *     carry takes that landing at its tick (a displacer leaves the velocity as it is).</li>
 * <li>Y = X - F, F = the travel the server's ship still makes from the frame's label to wout on the same
 *     carry. The kit shows the jump a round trip early and keeps flying; landing on X would hand that
 *     flight back at the fence.</li>
 * <li>On the kit's landing frame the place is set to Y through the fence's own snap writer, velocity
 *     and facing untouched, and the view is held still through the engine's own view-offset seam (the
 *     one it moves itself at activation: no viewport call can do it without taking the camera). A win
 *     that shows after the landing moves the place ONCE by (Y from the true X) - (Y from the estimate
 *     the landing used), while the jump's window is open. Through the charge-in the engine's ghost is
 *     drawn at Y with a vector this class owns (the one the engine hands out aliases its private
 *     landing and is read, never written).</li>
 * </ul>
 * Everything else stays with {@link TeleportJumpLane}: the window, patience, the chain hold, the marker
 * pairing and the fence's close snap. The SYSTEM_JUMP marker is the corrector and this class's meter:
 * |X - the marker's dest| on every jump's row (a port that drifts from the engine shows there first). A
 * jump the wire cannot derive STANDS DOWN, counted per reason ({@link StandDown}), and runs today's
 * behaviour: no bind, no true-up, the engine's own ghost. {@code meter} computes, counts and prints every
 * figure and writes nothing; the writes need {@code apply} here AND the fence at {@code apply} (under the
 * fence's meter its glide drags a bound ship back on the same frame).
 *
 * <p>Built for headless rows: a decision core over plain longs and floats ({@link #feedRow},
 * {@link #beginJump}, {@link #computeY}, {@link #bind}, {@link #settleTrueX}, {@link #trueUp},
 * {@link #closeJump}) inside a thin engine shell ({@link #frame}: the reads, the body census, the place
 * write, the view hold and the ghost). Hostile-host law: every wire float is finite-checked before use,
 * every loop is bounded by a named cap, an array is never sized by a wire count, a stand-down never
 * throws, and nothing here adds wire surface or reflection.
 *
 */
final class OwnJumpBindLane {

    private static final String MODE = PredictReconcileCombatPlugin.PredictLane.parseMode(
            "cc.predict.ownJumpBind", System.getProperty("cc.predict.ownJumpBind", "apply"));
    /** Derive, count and print (every mode but {@code off}). */
    static final boolean METER = !"off".equals(MODE);
    /** Write the bind, the true-up, the view hold and the ghost (still gated on the fence's own apply). */
    static final boolean APPLY = "apply".equals(MODE);

    /** "No tick": an unset label (the fence's own sentinel). */
    static final long NO = TeleportJumpLane.NO_CORE_TICK;
    /** Own wire rows kept: the newest 64 labels fed (labels skip; the gaps are allowed). */
    static final int RING = 64;
    /** The estimate's carry cap in labels (0.8 s at 60 Hz): past it a constant-acceleration carry of the own ship is noise. */
    static final long N_CAP = 48L;
    /** Bodies the free-spot search takes at most; one more stands the jump down. */
    static final int BODY_CAP = 256;
    /** The farthest a bind or a true-up moves the own place: the engine counter-moves its own view at activation
     *  only under this reach. Honest binds measure 35 to 378 su and a two-sided free-spot ring flip at most 1,600,
     *  so a target past it is a broken derivation or a lying host, never written.
     * */
    static final float REACH_MAX_SU = 2000f;
    /** A per-label velocity change above this many times the ship's own thrust per tick is a contact impulse.
     *  Honest diagonal thrust changes the velocity by about 1.41 times the thrust a tick; the contact impulses
     *  measured were 9.6 to 86 su/s a label. */
    static final float IMPULSE_FACTOR = 2.0f;
    /** The charge-in the derivation takes, in ticks (10 s at 60 Hz); outside 1..this the jump stands down. */
    static final int CHARGE_TICKS_MAX = 600;
    /** A ghost move between two frames at or above this many su is counted. */
    static final float GHOST_BIG_SU = 10f;
    /** The engine's ghost-facing reach: a live target nearer the landing than this sets the post-jump facing. */
    static final float GHOST_TARGET_SU = 1500f;
    /** The state code of a charging-up own system on the wire (the engine's IN). */
    static final int CODE_CHARGEUP = 1;
    /** The family the landing rule is a port of: the system spec JSON's {@code type}. */
    static final String DISPLACER_TYPE = "DISPLACER";
    /** The one-row-a-jump log cap (its own budget). */
    private static final int ROW_LOG_MAX = 64;
    /** The longest carry any caller asks for: the estimate's cap plus the longest charge-in plus a ring of slack. */
    private static final long CARRY_MAX = N_CAP + CHARGE_TICKS_MAX + RING;

    /** Why a jump runs today's behaviour; each reason counts on its own. */
    enum StandDown {
        NONE("-"),
        /** The own system is not of the displacer family (its spec JSON type). */
        TYPE("type"),
        /** The system has no range (range 0: no landing to move, as the engine's own arm test reads it). */
        RANGE("range"),
        /** The system adds a random offset to its landing: no derivation can match it. */
        RANDOM_RANGE("random-range"),
        /** The newest own label is not in the ring (never fed, or fed non-finite). */
        NO_POSE("no-pose"),
        /** The own row carries no system state before win showed: the accept cannot be seen. */
        NO_SYSTEM_STATE("no-system-state"),
        /** No own core tick this frame (a torn or null age stamp). */
        NO_CORE_TICK("no-core-tick"),
        /** A non-finite input (a wire row, a body, a spec value) or result. */
        NON_FINITE("non-finite"),
        /** No round-trip figure at the press (no echo yet): no accept tick can be predicted. */
        NO_PING("no-ping"),
        /** The carry to the estimate's target is over {@link #N_CAP}. The far side only: a wire past the predicted
         *  accept with no accept shown rolls the target ({@code predEff}), it never stands the jump down. */
        N_RANGE("n-range"),
        /** The charge-in in ticks is outside 1..{@link #CHARGE_TICKS_MAX}. */
        CHARGE_TICKS("charge-ticks"),
        /** More than {@link #BODY_CAP} bodies. */
        BODY_CAP("body-cap"),
        /** Every free-spot candidate blocked: the engine then picks at random. */
        ALL_BLOCKED("all-blocked"),
        /** The place write refused the bind. */
        REFUSED("refused"),
        /** The bind's target failed the world law or lay past {@link #REACH_MAX_SU} from the own place. */
        REACH("reach"),
        /** An engine read or the landing rule threw. */
        READ_THREW("read-threw");

        final String token;

        StandDown(String token) {
            this.token = token;
        }
    }

    private final PredictReconcileCombatPlugin plugin;
    private final TeleportJumpLane fence;

    // ---- the own-row ring: plain values, the newest RING rows fed ----
    private final long[] rLabel = new long[RING];
    private final float[] rX = new float[RING];
    private final float[] rY = new float[RING];
    private final float[] rVx = new float[RING];
    private final float[] rVy = new float[RING];
    private final float[] rFacing = new float[RING];
    private final float[] rAngVel = new float[RING];
    private final float[] rEffect = new float[RING];
    private final int[] rCode = new int[RING];
    private final int[] rAmmo = new int[RING];
    private int rHead = -1;
    private int rCount;

    // ---- scratch: no allocation per frame at rest; a frame that runs the body census allocates the wire-ship
    // resolver's boxed id key (under the registry shape) and the engine ship / asteroid lists' iterators ----
    private final float[] lawOut = new float[DisplacerLandingLaw.OUT_LEN];
    private final float[] bodies = new float[BODY_CAP * DisplacerLandingLaw.BODY_STRIDE];
    private final float[] carryA = new float[4];
    private final float[] carryB = new float[4];
    private final float[] flightA = new float[2];
    private final float[] flightB = new float[2];
    /** The ghost's place: a vector this class owns, never the engine's. */
    private final Vector2f ghostVec = new Vector2f();
    private final Set<ShipAPI> resolvedBodies = Collections.newSetFromMap(new IdentityHashMap<ShipAPI, Boolean>());

    // ---- the open jump (one record from the charge-in start until its row prints) ----
    private boolean live;
    private StandDown standDown = StandDown.NONE;
    private long kin = NO;
    private long kout = NO;
    private long predWin = NO;
    /** The estimate's target while win has not shown = max(predWin, the newest own label + 1): no accept showed
     *  up to the newest label, so the accept is at the next one at the earliest. An accept later than predicted
     *  keeps the jump bound: a chained press the server held one tick used to stand the jump down on the first
     *  frame past predWin. {@link #NO} until the first carry. predWin itself is never
     *  rewritten: it stays the predictor's meter (late, n, the foreign-edge test). */
    private long predEff = NO;
    /** The largest predEff - predWin of this jump, in labels (0 = the wire never passed the predicted accept). */
    private long roll;
    private long win = NO;
    private float winX = Float.NaN;
    private float winY = Float.NaN;
    private float winVx = Float.NaN;
    private float winVy = Float.NaN;
    private float winFacing = Float.NaN;
    private int tps;
    private float inSec = Float.NaN;
    private int chargeTicks;
    private float range = Float.NaN;
    private float ownRadius = Float.NaN;
    private float impulseStep = Float.NaN;
    private float xX = Float.NaN;
    private float xY = Float.NaN;
    private boolean xFromTrue;
    private float yX = Float.NaN;
    private float yY = Float.NaN;
    private long yFrame = NO;
    private boolean trueKnown;
    private boolean trueTried;
    private float trueXx = Float.NaN;
    private float trueXy = Float.NaN;
    private int slot = DisplacerLandingLaw.SLOT_ALL_BLOCKED;
    private float margin = Float.NaN;
    private int lastSlot = DisplacerLandingLaw.SLOT_ALL_BLOCKED;
    private float lastMargin = Float.NaN;
    private boolean landed;
    private long nAtBind = NO;
    private String src = "none";
    private boolean bindFromEstimate;
    private float bindXx = Float.NaN;
    private float bindXy = Float.NaN;
    private long bindWout = NO;
    private float bindSu = Float.NaN;
    private boolean trueUpDone;
    private float trueUpDx;
    private float trueUpDy;
    private float trueUpSu;
    private boolean markerPaired;
    private float markerX = Float.NaN;
    private float markerY = Float.NaN;
    private float ghostFacing = Float.NaN;
    private float ghostPrevX = Float.NaN;
    private float ghostPrevY = Float.NaN;
    private float ghostMax;
    private int ghostBig;
    private int drops;
    private long lastDropLabel = NO;
    private int bodiesWire;
    private int bodiesBodiless;
    private int bodiesHulks;
    private int bodiesAsteroids;
    private int bodiesFar;
    private int cams;
    private float lastLaw = -1f;

    // ---- across jumps: the previous jump's server landing, still ahead of the wire (the next carry takes it) ----
    private boolean pendValid;
    private long pendWout = NO;
    private float pendX = Float.NaN;
    private float pendY = Float.NaN;
    /** The previous jump's predicted accept, while its accept has not shown (an edge nearer it is that jump's). */
    private long prevPredWin = NO;
    private boolean prevWinShown = true;

    // ---- meters (cumulative per match; never reset mid-match) ----
    private final int[] standDowns = new int[StandDown.values().length];
    private int jumps;
    /** Jumps whose estimate's target rolled past predWin (roll over 0). */
    private int predRolled;
    private int binds;
    private int bindsMetered;
    private int trueUps;
    private int trueUpsMetered;
    private int trueUpsSkipped;
    private int trueUpsRefused;
    private int reachRefusals;
    private int ghostFrames;
    private int ghostFails;
    private int camHolds;
    private int camFails;
    private int impulseDrops;
    private int edgesForeign;
    private int rowsNonFinite;
    private int lawRows;
    private float lawMax;
    private int rowLines;
    private StandDown gatherFault = StandDown.NONE;
    /** The census place P (the own place the rule runs on this frame), NaN when it cannot be derived. */
    private float censusX = Float.NaN;
    private float censusY = Float.NaN;
    /** The own wire id of the frame (the body census skips it). */
    private long ownEntityId = Long.MIN_VALUE;

    /** @param plugin the plugin (null in a headless row: only the core is driven); @param fence the own jump window */
    OwnJumpBindLane(PredictReconcileCombatPlugin plugin, TeleportJumpLane fence) {
        this.plugin = plugin;
        this.fence = fence;
    }

    // =====================================================================================================
    // The engine shell
    // =====================================================================================================

    /**
     * One frame, right after the fence's own window pass (so the kit's own landing is recorded first, and
     * after the ship's own advance, so the engine's landing and ghost of this frame are already set): feed
     * the ring, then act on the frame's own edges. The charge-in start opens a record (the spec read once);
     * each charge-in frame derives Y and draws the ghost there; the landing frame binds; after the landing a
     * win that shows trues the place up once while the window is open; the window's end prints the row.
     *
     *
     * @param newest the own pose's core tick off the frame's age stamp (server ticks), or {@link #NO}
     */
    void frame(ShipAPI own, ServerEntityPose pose, ServerSnapshotFrame snap, long newest) {
        if (!METER || own == null || pose == null || snap == null || fence == null) {
            return;
        }
        long frameTick = snap.simTick();
        ownEntityId = pose.entityId();
        feedPose(newest, pose);
        boolean landedNow = fence.ownLandedThisFrame();
        boolean inNow = fence.ownInThisFrame();
        if (fence.ownChargeStartedThisFrame()) {
            beginFromShip(own, frameTick, inNow);
        }
        if (!live) {
            return;
        }
        if (!landed) {
            if (inNow || landedNow) {
                boolean haveY = computeFromShip(own, snap, frameTick, newest);
                if (landedNow) {
                    bindFromShip(own, frameTick, newest);
                } else if (haveY) {
                    noteGhost(yX, yY);
                    drawGhost(own);
                }
            } else if (!fence.ownJumpPairing()) {
                closeJump(); // the system idled before the kit landed: no landing to bind
            }
            return;
        }
        if (win != NO && !trueKnown && !trueTried && standDown == StandDown.NONE) {
            trueTried = true;
            int count = gatherOrFault(own, snap, win, newest, false); // bound already: a census fault skips the true-up
            if (count >= 0) {
                settleTrueX(bodies, count, mapHalf(true), mapHalf(false));
            }
        }
        if (fence.ownWindowOpen()) {
            if (trueUp(frameTick, newest)) {
                writeTrueUp(own);
            }
        } else {
            closeJump(); // the window ended (its marker, its fail-safe, or the next jump's start)
        }
    }

    /** The fence paired this jump's SYSTEM_JUMP marker: its dest is the law's meter. */
    void notePairedMarker(float destX, float destY) {
        if (live && Float.isFinite(destX) && Float.isFinite(destY)) {
            markerPaired = true;
            markerX = destX;
            markerY = destY;
        }
    }

    /** The own life ended or the round reset: the open row prints, the ring and the held landing clear. */
    void clear() {
        closeJump();
        clearRing();
        pendValid = false;
        pendWout = NO;
        prevPredWin = NO;
        prevWinShown = true;
    }

    private void feedPose(long newest, ServerEntityPose pose) {
        if (newest == NO) {
            return; // computeY stands the jump down on the same reading
        }
        if (!pose.hasSystemState()) {
            standDownBeforeWin(StandDown.NO_SYSTEM_STATE);
            return;
        }
        feedRow(newest, pose.locX(), pose.locY(), pose.velX(), pose.velY(), pose.facing(),
                pose.angularVelocity(), pose.systemStateCode(), pose.systemEffectLevel(), pose.systemAmmo());
    }

    /** The charge-in started: the spec values once, then the core's record; the ghost facing on an IN frame. */
    private void beginFromShip(ShipAPI own, long frameTick, boolean inNow) {
        String type = "";
        float rangeNull = Float.NaN;
        float randomRange = Float.NaN;
        float rangeLive = Float.NaN;
        float in = Float.NaN;
        float accel = Float.NaN;
        float decel = Float.NaN;
        float radius = Float.NaN;
        boolean threw = false;
        try {
            ShipSystemAPI sys = own.getSystem();
            ShipSystemSpecAPI spec = sys != null ? sys.getSpecAPI() : null;
            if (spec != null) {
                JSONObject json = spec.getSpecJson();
                type = json != null ? json.optString("type", "") : "";
                rangeNull = spec.getRange(null);
                randomRange = spec.getRandomRange();
                MutableShipStatsAPI stats = own.getMutableStats();
                rangeLive = spec.getRange(stats);
                in = sys.getChargeUpDur();
                ShipSystemStatsScript script = spec.getStatsScript();
                if (script != null) {
                    float override = script.getInOverride(own);
                    if (override >= 0f) {
                        in = override; // the engine's tracker takes the script's charge-in when it gives one
                    }
                }
                accel = stats.getAcceleration().getModifiedValue();
                decel = stats.getDeceleration().getModifiedValue();
            }
            radius = own.getCollisionRadius();
        } catch (Throwable t) {
            threw = true;
            FallbackAnnounce.announceOnce("own-jump-bind-spec-threw", "own system spec read threw "
                    + t.getClass().getSimpleName() + " -> that jump stands down");
        }
        if (threw) {
            // The read that threw is the reason, taken before any spec check
            // could count the unread values as another one
            openRecord(frameTick);
            standDown(StandDown.READ_THREW);
        } else {
            double ping = plugin != null && plugin.session != null ? plugin.session.netPingMillis() : Double.NaN;
            beginJump(frameTick, type, rangeNull, randomRange, rangeLive, in, servedTicksPerSecond(), ping,
                    accel, decel, radius);
        }
        if (inNow && standDown == StandDown.NONE) {
            ghostFacing = ghostFacingOf(own);
        }
    }

    /** Bodies at the rule's tick (only while a derivation needs them), the map, then the core. */
    private boolean computeFromShip(ShipAPI own, ServerSnapshotFrame snap, long frameTick, long newest) {
        if (standDown != StandDown.NONE) {
            return false;
        }
        int count = 0;
        if (win == NO || !trueKnown) {
            count = gatherOrFault(own, snap, win != NO ? win : estTarget(newest), newest, true);
            if (count < 0) {
                return false;
            }
        }
        return computeY(frameTick, newest, bodies, count, mapHalf(true), mapHalf(false));
    }

    private void bindFromShip(ShipAPI own, long frameTick, long newest) {
        float lx = Float.NaN;
        float ly = Float.NaN;
        try {
            Vector2f loc = own.getLocation();
            if (loc != null) {
                lx = loc.x;
                ly = loc.y;
            }
        } catch (Throwable t) {
            FallbackAnnounce.announceOnce("own-jump-bind-landing-unread", "own location read threw "
                    + t.getClass().getSimpleName() + " -> the bind row prints no bind size");
        }
        if (!bind(frameTick, newest, lx, ly)) {
            return;
        }
        if (!writesArmed()) {
            bindsMetered++;
            return;
        }
        // The write is fail-soft like the true-up's; a throw from the engine
        // reads or the snap writer stands the jump down and never rises into the plugin's advance
        StandDown wrote;
        try {
            wrote = placeHoldingView(own, yX, yY);
        } catch (Throwable t) {
            FallbackAnnounce.announceOnce("own-jump-bind-write-threw", "own bind write threw "
                    + t.getClass().getSimpleName() + " -> that jump stands down");
            wrote = StandDown.READ_THREW;
        }
        if (wrote == StandDown.NONE) {
            binds++;
        } else {
            standDown(wrote);
        }
    }

    private void writeTrueUp(ShipAPI own) {
        if (!writesArmed()) {
            trueUpsMetered++;
            return;
        }
        try {
            Vector2f loc = own.getLocation();
            if (loc != null && placeHoldingView(own, loc.x + trueUpDx, loc.y + trueUpDy) == StandDown.NONE) {
                trueUps++;
                return;
            }
        } catch (Throwable t) {
            FallbackAnnounce.announceOnce("own-jump-bind-trueup-threw", "own true-up threw "
                    + t.getClass().getSimpleName() + " -> counted refused");
        }
        trueUpsRefused++;
    }

    /**
     * The place write and the view hold, in order: the place before, the reach gate ({@link #reachOk}: a target
     * out of reach writes nothing, counted), the fence's own snap writer, the place after; the view's offset
     * then moves by (before - after) MEASURED (the writer can refuse or be held), so the world stands still on
     * screen while the ship moves within it. The hold runs only for the player's ship with no follow target,
     * no external camera control and an offset to move. A throw is counted by both callers (the bind and the
     * true-up), never raised. Returns {@link StandDown#NONE} when the place moved, else why not
     * ({@link StandDown#REACH} or {@link StandDown#REFUSED}).
     *
     */
    private StandDown placeHoldingView(ShipAPI ship, float x, float y) {
        Vector2f loc = ship.getLocation();
        if (loc == null) {
            return StandDown.REFUSED;
        }
        float bx = loc.x;
        float by = loc.y;
        if (!reachOk(bx, by, x, y)) {
            reachRefusals++;
            return StandDown.REACH;
        }
        if (!plugin.foeState.reconcilePosition(ship, x, y, 1f, true)) {
            return StandDown.REFUSED;
        }
        Vector2f after = ship.getLocation();
        if (after != null) {
            holdView(ship, bx - after.x, by - after.y);
        }
        return StandDown.NONE;
    }

    private void holdView(ShipAPI ship, float dx, float dy) {
        if (!Float.isFinite(dx) || !Float.isFinite(dy) || (dx == 0f && dy == 0f)) {
            return;
        }
        try {
            CombatEngineAPI eng = plugin.engine;
            if (eng == null || ship != eng.getPlayerShip()) {
                return;
            }
            CombatUIAPI ui = eng.getCombatUI();
            if (ui == null || ui.getEntityToFollowV2() != null) {
                return;
            }
            ViewportAPI view = eng.getViewport();
            if (view == null || view.isExternalControl()) {
                return; // a rig's camera lock owns the view: it follows the ship rigidly
            }
            CombatViewOffsetAPI off = ui.getViewMouseOffset();
            if (off == null) {
                return;
            }
            off.setCurr(off.getX() + dx, off.getY() + dy);
            off.nudge(); // a settled offset only moves again once the cursor's target moves: push it now
            cams++;
            camHolds++;
        } catch (Throwable t) {
            camFails++;
            FallbackAnnounce.announceOnce("own-jump-bind-view-threw", "view hold threw "
                    + t.getClass().getSimpleName() + " -> the view lurches by the bind once");
        }
    }

    /** The ghost at Y: only on a frame whose live system state is IN (a copy set after the system idles
     *  would stand for good: the engine clears it once), after the engine's own call of the frame. */
    private void drawGhost(ShipAPI own) {
        if (!writesArmed() || standDown != StandDown.NONE) {
            return;
        }
        try {
            ShipSystemAPI sys = own.getSystem();
            if (sys == null || sys.getState() != ShipSystemAPI.SystemState.IN) {
                return;
            }
            ghostVec.set(yX, yY);
            float facing = Float.isFinite(ghostFacing) ? ghostFacing : own.getFacing();
            own.setCopyLocation(ghostVec, sys.getEffectLevel() * 0.5f, facing);
            ghostFrames++;
        } catch (Throwable t) {
            ghostFails++;
            FallbackAnnounce.announceOnce("own-jump-bind-ghost-threw", "ghost draw threw "
                    + t.getClass().getSimpleName() + " -> the engine's own ghost stands");
        }
    }

    /**
     * The ghost's facing, ported from the engine's post-jump facing for the player's ship: a live target
     * within {@link #GHOST_TARGET_SU} of the engine's landing L sets the angle from L to it; else the angle
     * from the ship to the cursor. L is read by VALUE off the copy location (the engine's private landing
     * while IN). A ship that is not the player's keeps its facing (the engine's own nearest-hull pick is not
     * on the public surface). NaN when unread.
     */
    private float ghostFacingOf(ShipAPI own) {
        try {
            Vector2f copy = own.getCopyLocation();
            if (copy == null) {
                return Float.NaN;
            }
            float lx = copy.x;
            float ly = copy.y;
            ShipAPI target = own.getShipTarget();
            if (target != null && !target.isHulk()) {
                Vector2f tl = target.getLocation();
                if (tl != null) {
                    float dx = tl.x - lx;
                    float dy = tl.y - ly;
                    if ((float) Math.sqrt(dx * dx + dy * dy) < GHOST_TARGET_SU) {
                        return DisplacerLandingLaw.angleDeg(lx, ly, tl.x, tl.y);
                    }
                }
            }
            CombatEngineAPI eng = plugin.engine;
            if (eng != null && own == eng.getPlayerShip()) {
                Vector2f mouse = own.getMouseTarget();
                Vector2f at = own.getLocation();
                if (mouse != null && at != null) {
                    return DisplacerLandingLaw.angleDeg(at.x, at.y, mouse.x, mouse.y);
                }
            }
            return own.getFacing();
        } catch (Throwable t) {
            FallbackAnnounce.announceOnce("own-jump-bind-ghost-facing-threw", "ghost facing read threw "
                    + t.getClass().getSimpleName() + " -> the ghost takes the ship's facing");
            return Float.NaN;
        }
    }

    /** The body census: the census place first (a far body is skipped as it is read), then the bodies; returns
     *  the count, or -1 (the jump stood down when {@code standDownOnFault}). */
    private int gatherOrFault(ShipAPI own, ServerSnapshotFrame snap, long t, long newest, boolean standDownOnFault) {
        int count;
        try {
            censusPlace(newest);
            count = gatherBodies(own, snap, t);
        } catch (Throwable e) {
            FallbackAnnounce.announceOnce("own-jump-bind-bodies-threw", "body census threw "
                    + e.getClass().getSimpleName() + " -> that jump stands down");
            gatherFault = StandDown.READ_THREW;
            count = -1;
        }
        if (count < 0 && standDownOnFault) {
            standDown(gatherFault);
        }
        return count;
    }

    /**
     * The free-spot bodies at the tick the rule runs at, at the server's values where the kit holds them:
     * (1) every wire ship but the own one, its wire place carried at its wire velocity from its own core
     * tick to {@code t}, its radius the local body's (a wire id with no local body is counted and skipped);
     * (2) every local hulk not already a wire ship; (3) every local asteroid; (2) and (3) carried from the
     * frame's snapshot tick. Fighters and shuttle pods never count (the engine's own filter); a body no
     * candidate can touch is counted far and skipped ({@link #putBody}). Returns the count, or -1 with
     * {@link #gatherFault} set (one near body over {@link #BODY_CAP}, or a non-finite body).
     */
    private int gatherBodies(ShipAPI own, ServerSnapshotFrame snap, long t) {
        gatherFault = StandDown.NONE;
        bodiesWire = 0;
        bodiesBodiless = 0;
        bodiesHulks = 0;
        bodiesAsteroids = 0;
        bodiesFar = 0;
        resolvedBodies.clear();
        int n = 0;
        float rate = (float) tps;
        long ownId = ownEntityId;
        List<ServerEntityPose> poses = snap.entities();
        PredictReconcileCombatPlugin.AgeStamp ages = plugin.frameAges;
        long frameTick = snap.simTick();
        int size = poses != null ? poses.size() : 0;
        for (int i = 0; i < size; i++) {
            ServerEntityPose p = poses.get(i);
            if (p == null || p.entityId() == ownId) {
                continue;
            }
            ShipAPI s = WireShipResolver.resolve(plugin, p.entityId());
            if (s == null) {
                bodiesBodiless++;
                continue;
            }
            if (s == own || s.isFighter() || s.isShuttlePod()) {
                continue;
            }
            long core = TeleportJumpLane.ownCoreTick(ages, frameTick, p.entityId());
            float dt = (t - (core != NO ? core : frameTick)) / rate;
            int kept = putBody(n, p.locX() + p.velX() * dt, p.locY() + p.velY() * dt, s.getCollisionRadius());
            if (kept < 0) {
                return -1;
            }
            if (kept > n) {
                bodiesWire++;
            }
            n = kept;
            resolvedBodies.add(s); // kept or far: a resolved wire ship is never counted again as a local hulk
        }
        CombatEngineAPI eng = plugin.engine;
        if (eng == null) {
            return n;
        }
        long base = plugin.lastSnapshotSimTick;
        float dtLocal = base == Long.MIN_VALUE ? 0f : (t - base) / rate;
        for (ShipAPI s : eng.getShips()) {
            if (s == null || s == own || !s.isHulk() || s.isFighter() || s.isShuttlePod()
                    || resolvedBodies.contains(s)) {
                continue;
            }
            int kept = putLocal(n, s.getLocation(), s.getVelocity(), s.getCollisionRadius(), dtLocal);
            if (kept < 0) {
                return -1;
            }
            if (kept > n) {
                bodiesHulks++;
            }
            n = kept;
        }
        for (CombatEntityAPI a : eng.getAsteroids()) {
            if (a == null) {
                continue;
            }
            int kept = putLocal(n, a.getLocation(), a.getVelocity(), a.getCollisionRadius(), dtLocal);
            if (kept < 0) {
                return -1;
            }
            if (kept > n) {
                bodiesAsteroids++;
            }
            n = kept;
        }
        return n;
    }

    private int putLocal(int n, Vector2f loc, Vector2f vel, float radius, float dt) {
        if (loc == null) {
            gatherFault = StandDown.NON_FINITE;
            return -1;
        }
        float vx = vel != null ? vel.x : 0f;
        float vy = vel != null ? vel.y : 0f;
        return putBody(n, loc.x + vx * dt, loc.y + vy * dt, radius);
    }

    /** Half the map's width or height (the engine's own bound test is inclusive at it); NaN when unread. */
    private float mapHalf(boolean width) {
        try {
            CombatEngineAPI eng = plugin.engine;
            if (eng == null) {
                return Float.NaN;
            }
            return (width ? eng.getMapWidth() : eng.getMapHeight()) / 2f;
        } catch (Throwable t) {
            FallbackAnnounce.announceOnce("own-jump-bind-map-threw", "map size read threw "
                    + t.getClass().getSimpleName() + " -> that jump stands down");
            return Float.NaN;
        }
    }

    /** The served tick rate; a throwing read (a bad operator value) is announced once and reads the default. */
    private static int servedTicksPerSecond() {
        try {
            return ServerTickRate.ticksPerSecond();
        } catch (Throwable t) {
            FallbackAnnounce.announceOnce("own-jump-bind-tickrate-threw", "tick rate read threw "
                    + t.getClass().getSimpleName() + " -> the default rate");
            return ServerTickRate.DEFAULT_TICKS_PER_SECOND;
        }
    }

    /** The writes are armed: this mode at apply AND the fence at apply. */
    static boolean writesArmed() {
        return APPLY && TeleportJumpLane.APPLY;
    }

    // =====================================================================================================
    // The decision core: plain values in, plain values out
    // =====================================================================================================

    /**
     * Feeds one own wire row (its label = the own core tick). A label at or under the newest is a held
     * pose (equal: nothing new) or a clock that went back (under: the ring restarts). Detects win on the
     * first CHARGEUP row after a row that is not one. Returns whether this row showed the open jump's win.
     *
     */
    boolean feedRow(long label, float x, float y, float vx, float vy, float facing, float angVel,
            int code, float effect, int ammo) {
        if (label == NO) {
            return false;
        }
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(vx) || !Float.isFinite(vy)
                || !Float.isFinite(facing) || !Float.isFinite(effect)) {
            rowsNonFinite++;
            standDownBeforeWin(StandDown.NON_FINITE);
            return false;
        }
        if (rCount > 0) {
            long last = rLabel[rHead];
            if (label == last) {
                return false;
            }
            if (label < last) {
                clearRing();
            }
        }
        rHead = (rHead + 1) % RING;
        rLabel[rHead] = label;
        rX[rHead] = x;
        rY[rHead] = y;
        rVx[rHead] = vx;
        rVy[rHead] = vy;
        rFacing[rHead] = facing;
        rAngVel[rHead] = angVel;
        rEffect[rHead] = effect;
        rCode[rHead] = code;
        rAmmo[rHead] = ammo;
        if (rCount < RING) {
            rCount++;
        }
        if (pendValid && label >= pendWout) {
            pendValid = false; // the wire reached the held server landing: it is in the rows now
        }
        if (rCount < 2 || code != CODE_CHARGEUP) {
            return false;
        }
        int a = (rHead + RING - 1) % RING;
        if (rCode[a] == CODE_CHARGEUP) {
            return false;
        }
        return noteAcceptEdge(a, rHead);
    }

    /**
     * An accept edge between ring rows a and b. Under a label gap the accept is back-dated by b's effect
     * level (the charge-in's elapsed share; the accept row already holds one tick of charge), clamped into
     * (La, Lb]. It is the open jump's win unless it falls at or before the press label, or nearer the
     * previous jump's predicted accept than this one's (that jump's edge, still in flight at this press).
     * The own state at win = row b, or the straight line between a and b under a gap.
     */
    private boolean noteAcceptEdge(int a, int b) {
        long la = rLabel[a];
        long lb = rLabel[b];
        if (!live || standDown != StandDown.NONE || win != NO) {
            return false;
        }
        long w = lb;
        if (lb > la + 1 && inSec > 0f && tps > 0) {
            float e = Math.max(0f, Math.min(1f, rEffect[b]));
            w = lb - (Math.round(e * inSec * tps) - 1);
            w = Math.max(la + 1, Math.min(lb, w));
        }
        if (w <= kin) {
            edgesForeign++;
            return false;
        }
        if (!prevWinShown && prevPredWin != NO && Math.abs(w - prevPredWin) < Math.abs(w - predWin)) {
            edgesForeign++;
            prevWinShown = true; // the previous jump's accept, late: the next edge is this jump's
            return false;
        }
        win = w;
        if (w == lb) {
            winX = rX[b];
            winY = rY[b];
            winVx = rVx[b];
            winVy = rVy[b];
            winFacing = rFacing[b];
        } else {
            float f = (float) (w - la) / (float) (lb - la);
            winX = rX[a] + f * (rX[b] - rX[a]);
            winY = rY[a] + f * (rY[b] - rY[a]);
            winVx = rVx[a] + f * (rVx[b] - rVx[a]);
            winVy = rVy[a] + f * (rVy[b] - rVy[a]);
            winFacing = rFacing[a] + f * wrap180(rFacing[b] - rFacing[a]);
        }
        return true;
    }

    /**
     * The charge-in started (the kit's press label {@code kinLabel} = the frame's snapshot tick): the
     * previous record prints, a fresh one opens and every stand-down the spec decides is taken here.
     * predWin = kin + ceil(round trip ms x ticks per second / 1000); the impulse line = {@link #IMPULSE_FACTOR}
     * x max(acceleration, deceleration) / ticks per second, from the ship's live stats.
     *
     */
    void beginJump(long kinLabel, String type, float rangeNull, float randomRange, float rangeLive,
            float inSeconds, int ticksPerSecond, double pingMs, float accel, float decel, float radius) {
        openRecord(kinLabel);
        tps = ticksPerSecond;
        inSec = inSeconds;
        range = rangeLive;
        ownRadius = radius;
        if (!DISPLACER_TYPE.equals(type)) {
            standDown(StandDown.TYPE);
            return;
        }
        if (!Float.isFinite(rangeNull) || !Float.isFinite(randomRange)) {
            standDown(StandDown.NON_FINITE);
            return;
        }
        if (rangeNull <= 0f) {
            standDown(StandDown.RANGE);
            return;
        }
        if (randomRange > 0f) {
            standDown(StandDown.RANDOM_RANGE);
            return;
        }
        if (ticksPerSecond <= 0 || !Float.isFinite(rangeLive) || rangeLive <= 0f || !Float.isFinite(radius)
                || radius < 0f || !Float.isFinite(accel) || !Float.isFinite(decel) || !Float.isFinite(inSeconds)) {
            standDown(StandDown.NON_FINITE);
            return;
        }
        chargeTicks = chargeTicksOf(inSeconds, ticksPerSecond);
        if (chargeTicks < 1 || chargeTicks > CHARGE_TICKS_MAX) {
            standDown(StandDown.CHARGE_TICKS);
            return;
        }
        if (!Double.isFinite(pingMs) || pingMs < 0.0) {
            standDown(StandDown.NO_PING);
            return;
        }
        double ahead = Math.ceil(pingMs * ticksPerSecond / 1000.0);
        if (ahead > N_CAP + CHARGE_TICKS_MAX) {
            standDown(StandDown.N_RANGE);
            return;
        }
        predWin = kin + (long) ahead;
        impulseStep = IMPULSE_FACTOR * Math.max(accel, decel) / ticksPerSecond;
    }

    /** A fresh record for the press at {@code kinLabel} (the previous record prints first), before any check.
     * */
    private void openRecord(long kinLabel) {
        closeJump();
        resetRecord();
        live = true;
        jumps++;
        kin = kinLabel;
    }

    /**
     * The charge-in in ticks, as the engine's tracker counts it: the accept tick already holds one tick
     * of charge and the system leaves IN on the k-th tick, k the smallest count whose float sum of
     * 1/tps reaches the charge-in. -1 for a bad input; above {@link #CHARGE_TICKS_MAX} when it never does.
     */
    static int chargeTicksOf(float inSeconds, int ticksPerSecond) {
        if (ticksPerSecond <= 0 || !Float.isFinite(inSeconds) || inSeconds < 0f) {
            return -1;
        }
        float step = 1f / ticksPerSecond;
        float acc = 0f;
        int k = 0;
        do {
            acc += step;
            k++;
        } while (acc < inSeconds && k <= CHARGE_TICKS_MAX);
        return k;
    }

    /**
     * The census place P: the own place the rule runs on this frame, known before any body is put so a far body
     * is skipped as it is read. (winX, winY) once win showed (the true row the rule runs on), else the newest own
     * row carried to the estimate's target exactly as {@link #computeY} carries it; NaN (every body kept) when neither can be
     * derived, and {@link #computeY} then stands the jump down for its own reason.
     *
     *
     * @param newest the own core tick, or {@link #NO}
     */
    void censusPlace(long newest) {
        censusX = Float.NaN;
        censusY = Float.NaN;
        if (!live || standDown != StandDown.NONE) {
            return;
        }
        if (win != NO) {
            censusX = winX;
            censusY = winY;
            return;
        }
        int ib = newest != NO ? indexOf(newest) : -1;
        if (ib >= 0 && carryToWin(ib, newest)) {
            censusX = carryA[0];
            censusY = carryA[1];
        }
    }

    /**
     * One census body (at the rule's tick) into the scratch the rule reads. A body {@link #farBody} from the
     * census place is counted far and skipped, never toward {@link #BODY_CAP}, so a body-dense map stands a jump
     * down only for bodies that could block it. Returns the new count, or -1 with the census fault set (a
     * non-finite body, or one near body over the cap).
     *
     */
    int putBody(int n, float bx, float by, float br) {
        if (!Float.isFinite(bx) || !Float.isFinite(by) || !Float.isFinite(br)) {
            gatherFault = StandDown.NON_FINITE;
            return -1;
        }
        if (farBody(censusX, censusY, range, ownRadius, bx, by, br)) {
            bodiesFar++;
            return n;
        }
        if (n < 0 || n >= BODY_CAP) {
            gatherFault = StandDown.BODY_CAP;
            return -1;
        }
        int o = n * DisplacerLandingLaw.BODY_STRIDE;
        bodies[o] = bx;
        bodies[o + 1] = by;
        bodies[o + 2] = br;
        return n + 1;
    }

    /**
     * Whether a body can block no free-spot candidate of a rule run from P = (px, py): every candidate lies
     * within RINGS x ownRadius of the arm end, the arm end at most range from P, and a body blocks only inside
     * bodyRadius + ownRadius of a candidate, so a body farther than range + (RINGS + 1) x ownRadius + bodyRadius
     * + 1 su from P never blocks (the 1 su keeps the kept set a superset under the rule's float rounding). The
     * landing is then bit-identical with or without it. A non-finite input keeps the body.
     *
     */
    static boolean farBody(float px, float py, float range, float ownRadius, float bx, float by, float br) {
        double dx = (double) bx - px;
        double dy = (double) by - py;
        double line = (double) range + (DisplacerLandingLaw.RINGS + 1) * (double) ownRadius + br + 1.0;
        return Math.sqrt(dx * dx + dy * dy) > line;
    }

    /**
     * Whether a place write from (bx, by) to (tx, ty) is in reach: the target passes the world law's coordinate
     * bound and lies at most {@link #REACH_MAX_SU} from the place before the write. A non-finite value fails.
     *
     */
    static boolean reachOk(float bx, float by, float tx, float ty) {
        if (!WireWorldLaw.coordOk(tx) || !WireWorldLaw.coordOk(ty)) {
            return false;
        }
        double dx = (double) tx - bx;
        double dy = (double) ty - by;
        return dx * dx + dy * dy <= (double) REACH_MAX_SU * REACH_MAX_SU;
    }

    /**
     * One frame's X, F and Y for the open jump. X = the rule on the own state at win once win has shown
     * (derived once, then held), else the rule on the newest own row carried to the estimate's target (predEff);
     * {@code bodies} are at that tick. F = the carried travel from the frame's label to wout. Returns
     * false with the jump stood down when it cannot be derived.
     *
     *
     * @param frameTick the frame's snapshot tick (server ticks)
     * @param newest    the own core tick, or {@link #NO}
     */
    boolean computeY(long frameTick, long newest, float[] bodyXyr, int bodyCount, float halfW, float halfH) {
        if (!live || standDown != StandDown.NONE) {
            return false;
        }
        if (newest == NO) {
            return standDown(StandDown.NO_CORE_TICK);
        }
        int ib = indexOf(newest);
        if (ib < 0) {
            return standDown(StandDown.NO_POSE);
        }
        if (win != NO) {
            if (!trueKnown) {
                StandDown f = landOn(winX, winY, winVx, winVy, winFacing, bodyXyr, bodyCount, halfW, halfH);
                if (f != StandDown.NONE) {
                    return standDown(f);
                }
                holdTrueX();
            }
            xX = trueXx;
            xY = trueXy;
            xFromTrue = true;
        } else {
            if (!carryToWin(ib, newest)) {
                return standDown(StandDown.N_RANGE);
            }
            StandDown f = landOn(carryA[0], carryA[1], carryA[2], carryA[3], rFacing[ib], bodyXyr, bodyCount,
                    halfW, halfH);
            if (f != StandDown.NONE) {
                return standDown(f);
            }
            xX = lawOut[DisplacerLandingLaw.OUT_X];
            xY = lawOut[DisplacerLandingLaw.OUT_Y];
            xFromTrue = false;
            slot = lastSlot;
            margin = lastMargin;
        }
        flight(ib, frameTick, newest, woutNow(), flightA);
        float y0 = xX - flightA[0];
        float y1 = xY - flightA[1];
        if (!Float.isFinite(y0) || !Float.isFinite(y1)) {
            return standDown(StandDown.NON_FINITE);
        }
        yX = y0;
        yY = y1;
        yFrame = frameTick;
        return true;
    }

    /**
     * The kit's landing frame, after {@link #computeY} on it: the record marks the landing, and when Y is
     * this frame's the bind's figures are kept (the X it used, its wout, |Y - L| for the kit's own landing
     * L at (lx, ly)) and that X is held as this jump's server landing for the next jump's carry. Returns
     * whether the place should move to ({@link #yX()}, {@link #yY()}).
     *
     */
    boolean bind(long frameTick, long newest, float lx, float ly) {
        if (!live || landed) {
            return false;
        }
        landed = true;
        kout = frameTick;
        nAtBind = newest != NO && predWin != NO ? predWin - newest : NO;
        if (standDown != StandDown.NONE || yFrame != frameTick) {
            return false;
        }
        bindFromEstimate = !xFromTrue;
        src = xFromTrue ? "true" : "est";
        bindXx = xX;
        bindXy = xY;
        bindWout = woutNow();
        float dx = yX - lx;
        float dy = yY - ly;
        bindSu = (float) Math.sqrt(dx * dx + dy * dy);
        holdServerLanding(bindWout, xX, xY);
        return true;
    }

    /**
     * After the landing: the rule on the own state at win, once, for the true-up and the law's meter. A
     * rule that cannot run on the true row is counted (the true-up skips), never a stand-down: the jump
     * is already bound.
     */
    boolean settleTrueX(float[] bodyXyr, int bodyCount, float halfW, float halfH) {
        trueTried = true;
        if (!live || win == NO || trueKnown) {
            return trueKnown;
        }
        if (landOn(winX, winY, winVx, winVy, winFacing, bodyXyr, bodyCount, halfW, halfH) != StandDown.NONE) {
            return false;
        }
        holdTrueX();
        return true;
    }

    /**
     * The true-up, once a jump: on the first frame after the landing that holds both a shown win and its
     * true X, while the jump's window is open (the caller's test), when the bind used the estimate. The
     * place moves by (Y from the true X) - (Y from the estimate the bind used), both F taken on this
     * frame's rows (to the true wout and to the bind's wout). Returns whether to move by
     * ({@link #trueUpDx()}, {@link #trueUpDy()}); a rule that could not run on the true row counts as skipped.
     *
     */
    boolean trueUp(long frameTick, long newest) {
        if (!live || !landed || trueUpDone || standDown != StandDown.NONE || !bindFromEstimate || win == NO
                || !trueTried) {
            return false;
        }
        trueUpDone = true;
        int ib = newest != NO ? indexOf(newest) : -1;
        if (!trueKnown || ib < 0) {
            trueUpsSkipped++;
            return false;
        }
        long woutTrue = win + chargeTicks - 1;
        flight(ib, frameTick, newest, woutTrue, flightA);
        flight(ib, frameTick, newest, bindWout, flightB);
        float dx = (trueXx - flightA[0]) - (bindXx - flightB[0]);
        float dy = (trueXy - flightA[1]) - (bindXy - flightB[1]);
        if (!Float.isFinite(dx) || !Float.isFinite(dy)) {
            trueUpsSkipped++;
            return false;
        }
        trueUpDx = dx;
        trueUpDy = dy;
        trueUpSu = (float) Math.sqrt(dx * dx + dy * dy);
        holdServerLanding(woutTrue, trueXx, trueXy);
        return true;
    }

    /** A ghost frame's Y: the largest move between two frames and the count of moves of {@link #GHOST_BIG_SU} or more. */
    void noteGhost(float x, float y) {
        if (Float.isFinite(ghostPrevX)) {
            float dx = x - ghostPrevX;
            float dy = y - ghostPrevY;
            float d = (float) Math.sqrt(dx * dx + dy * dy);
            if (d > ghostMax) {
                ghostMax = d;
            }
            if (d >= GHOST_BIG_SU) {
                ghostBig++;
            }
        }
        ghostPrevX = x;
        ghostPrevY = y;
    }

    /**
     * The open jump's row prints (one line, its own cap; numbers and fixed tokens only) and the record
     * closes; its predicted accept is kept while its accept has not shown. law = |true X - the paired
     * marker's dest| in su, -1 when either is missing.
     *
     */
    void closeJump() {
        if (!live) {
            return;
        }
        live = false;
        prevPredWin = predWin;
        prevWinShown = win != NO;
        float law = -1f;
        if (trueKnown && markerPaired) {
            float dx = trueXx - markerX;
            float dy = trueXy - markerY;
            law = (float) Math.sqrt(dx * dx + dy * dy);
            lawRows++;
            if (law > lawMax) {
                lawMax = law;
            }
        }
        lastLaw = law;
        if (rowLines >= ROW_LOG_MAX) {
            return;
        }
        rowLines++;
        long wout = woutNow();
        PilotWatchLog.info("predict own-jump-bind #" + rowLines + ": kin=" + tick(kin) + " kout=" + tick(kout)
                + " predWin=" + tick(predWin) + " win=" + tick(win) + " wout=" + tick(wout)
                + " n=" + tick(nAtBind) + " src=" + src + " slot=" + slot + " margin=" + margin
                + " bind=" + bindSu + " trueUp=" + trueUpSu
                + " late=" + (win != NO && predWin != NO ? Long.toString(win - predWin) : "NaN") + " roll=" + roll
                + " law=" + law + " ghostMax=" + ghostMax + " ghostBig=" + ghostBig + " drops=" + drops
                + " bodies=" + bodiesWire + "/" + bodiesBodiless + "/" + bodiesHulks + "/" + bodiesAsteroids + "/" + bodiesFar
                + " cam=" + cams + " standDown=" + standDown.token + " mode=" + MODE
                + " writes=" + (writesArmed() ? "on" : "off"));
    }

    /** The meter census line (silent at {@code off}; cumulative per match). */
    void logMeters(String where) {
        if (!METER) {
            return;
        }
        StringBuilder sb = new StringBuilder(256);
        for (StandDown r : StandDown.values()) {
            if (r != StandDown.NONE) {
                sb.append(sb.length() == 0 ? "" : ",").append(r.token).append(':').append(standDowns[r.ordinal()]);
            }
        }
        PilotWatchLog.info("predict own-jump-bind-meter [" + where + "]: mode=" + MODE
                + " writes=" + (writesArmed() ? "on" : "off")
                + " jumps=" + jumps + " binds=" + binds + " binds_metered=" + bindsMetered
                + " true_ups=" + trueUps + " true_ups_metered=" + trueUpsMetered
                + " true_ups_skipped=" + trueUpsSkipped + " true_ups_refused=" + trueUpsRefused
                + " reach_refused=" + reachRefusals
                + " ghost_frames=" + ghostFrames + " ghost_fails=" + ghostFails
                + " view_holds=" + camHolds + " view_fails=" + camFails
                + " impulse_drops=" + impulseDrops + " edges_foreign=" + edgesForeign
                + " rows_nonfinite=" + rowsNonFinite + " law_rows=" + lawRows + " law_max=" + lawMax
                + " pred_rolled=" + predRolled
                + " stand_downs=" + sb);
    }

    // ---- core helpers ----

    /**
     * The ring row {@code ib} carried {@code n} labels ahead (writes x, y, vx, vy): each tick the place
     * takes the velocity over a tick, then the velocity takes the constant acceleration from the one-label
     * velocity difference against the row before it (per label under a gap; dropped on an impulse, see
     * {@link #IMPULSE_FACTOR}); at tick {@code hopT} (a held server landing) the place is set to it instead.
     */
    /** The estimate's carry, shared by the census place and {@link #computeY}: the newest own row (ring index
     *  {@code ib}) carried n = predEff - newest labels (1 or more) into the carry scratch, through the held
     *  landing's hop; the jump's roll is counted here. False when n is over {@link #N_CAP}.
     *  The rolled target = main's */
    private boolean carryToWin(int ib, long newest) {
        if (predWin == NO) {
            return false;
        }
        predEff = estTarget(newest);
        long r = predEff - predWin;
        if (r > roll) {
            if (roll == 0L) {
                predRolled++;
            }
            roll = r;
        }
        long n = predEff - newest;
        if (n > N_CAP) {
            return false;
        }
        long hopT = pendValid && pendWout > newest ? pendWout : NO;
        carry(ib, n, hopT, pendX, pendY, carryA);
        return true;
    }

    private void carry(int ib, long n, long hopT, float hopX, float hopY, float[] out) {
        double x = rX[ib];
        double y = rY[ib];
        double vx = rVx[ib];
        double vy = rVy[ib];
        if (n > 0) {
            double ax = 0.0;
            double ay = 0.0;
            int ia = predecessor(ib);
            if (ia >= 0) {
                double dl = (double) (rLabel[ib] - rLabel[ia]);
                ax = (rVx[ib] - rVx[ia]) / dl;
                ay = (rVy[ib] - rVy[ia]) / dl;
                if (Math.sqrt(ax * ax + ay * ay) > impulseStep) {
                    ax = 0.0; // a change thrust cannot make: a contact impulse, already in the velocity
                    ay = 0.0;
                    noteDrop(rLabel[ib]);
                }
            }
            double dt = 1.0 / tps;
            long row = rLabel[ib];
            long steps = Math.min(n, CARRY_MAX);
            for (long t = 1; t <= steps; t++) {
                if (row + t == hopT) {
                    x = hopX;
                    y = hopY;
                } else {
                    x += vx * dt;
                    y += vy * dt;
                }
                vx += ax;
                vy += ay;
            }
        }
        out[0] = (float) x;
        out[1] = (float) y;
        out[2] = (float) vx;
        out[3] = (float) vy;
    }

    /** F: the carried travel (no held landing) from the frame's label to {@code wout}; 0 at or past it. */
    private void flight(int ib, long frameTick, long newest, long wout, float[] out) {
        long n2 = wout - newest;
        long lag = Math.max(0L, frameTick - newest);
        if (n2 <= lag) {
            out[0] = 0f;
            out[1] = 0f;
            return;
        }
        carry(ib, n2, NO, 0f, 0f, carryA);
        float ax = carryA[0];
        float ay = carryA[1];
        carry(ib, lag, NO, 0f, 0f, carryB);
        out[0] = ax - carryB[0];
        out[1] = ay - carryB[1];
    }

    private StandDown landOn(float px, float py, float vx, float vy, float facing, float[] bodyXyr,
            int bodyCount, float halfW, float halfH) {
        if (bodyCount < 0 || bodyCount > BODY_CAP
                || (bodyCount > 0 && (bodyXyr == null || bodyXyr.length < bodyCount * DisplacerLandingLaw.BODY_STRIDE))) {
            return StandDown.BODY_CAP;
        }
        if (!Float.isFinite(px) || !Float.isFinite(py) || !Float.isFinite(vx) || !Float.isFinite(vy)
                || !Float.isFinite(facing) || !Float.isFinite(halfW) || !Float.isFinite(halfH)) {
            return StandDown.NON_FINITE;
        }
        int s;
        try {
            s = DisplacerLandingLaw.land(px, py, vx, vy, facing, range, ownRadius, bodyXyr, bodyCount,
                    halfW, halfH, lawOut);
        } catch (Throwable t) {
            FallbackAnnounce.announceOnce("own-jump-bind-law-threw", "landing rule threw "
                    + t.getClass().getSimpleName() + " -> that jump stands down");
            return StandDown.READ_THREW;
        }
        if (s == DisplacerLandingLaw.SLOT_ALL_BLOCKED) {
            return StandDown.ALL_BLOCKED;
        }
        if (!Float.isFinite(lawOut[DisplacerLandingLaw.OUT_X]) || !Float.isFinite(lawOut[DisplacerLandingLaw.OUT_Y])) {
            return StandDown.NON_FINITE;
        }
        lastSlot = s;
        lastMargin = lawOut[DisplacerLandingLaw.OUT_MARGIN];
        return StandDown.NONE;
    }

    private void holdTrueX() {
        trueXx = lawOut[DisplacerLandingLaw.OUT_X];
        trueXy = lawOut[DisplacerLandingLaw.OUT_Y];
        trueKnown = true;
        slot = lastSlot;
        margin = lastMargin;
    }

    /** This jump's server landing, held until the wire passes its tick (the next jump's carry takes it). */
    private void holdServerLanding(long wout, float x, float y) {
        if (wout != NO && Float.isFinite(x) && Float.isFinite(y)) {
            pendValid = true;
            pendWout = wout;
            pendX = x;
            pendY = y;
        }
    }

    /** max(predWin, newest + 1): the estimate's target tick while win has not shown (see {@link #predEff}). */
    private long estTarget(long newest) {
        return newest != NO && predWin != NO && newest >= predWin ? newest + 1 : predWin;
    }

    private long woutNow() {
        long base = win != NO ? win : (predEff != NO ? predEff : predWin);
        return base == NO ? NO : base + chargeTicks - 1;
    }

    private void noteDrop(long label) {
        if (label != lastDropLabel) {
            lastDropLabel = label;
            drops++;
            impulseDrops++;
        }
    }

    private boolean standDown(StandDown reason) {
        if (live && standDown == StandDown.NONE && reason != StandDown.NONE) {
            standDown = reason;
            standDowns[reason.ordinal()]++;
        }
        return false;
    }

    /** A wire reading that only matters until win shows (its accept can no longer be seen or carried). */
    private void standDownBeforeWin(StandDown reason) {
        if (live && win == NO) {
            standDown(reason);
        }
    }

    private int indexOf(long label) {
        for (int k = 0; k < rCount; k++) {
            int i = (rHead - k + RING) % RING;
            if (rLabel[i] == label) {
                return i;
            }
        }
        return -1;
    }

    private int predecessor(int ib) {
        if (rCount < 2) {
            return -1;
        }
        int oldest = (rHead - rCount + 1 + RING) % RING;
        return ib == oldest ? -1 : (ib + RING - 1) % RING;
    }

    private void clearRing() {
        rHead = -1;
        rCount = 0;
    }

    private void resetRecord() {
        live = false;
        standDown = StandDown.NONE;
        kin = NO;
        kout = NO;
        predWin = NO;
        predEff = NO;
        roll = 0L;
        win = NO;
        winX = Float.NaN;
        winY = Float.NaN;
        winVx = Float.NaN;
        winVy = Float.NaN;
        winFacing = Float.NaN;
        tps = 0;
        inSec = Float.NaN;
        chargeTicks = 0;
        range = Float.NaN;
        ownRadius = Float.NaN;
        impulseStep = Float.NaN;
        xX = Float.NaN;
        xY = Float.NaN;
        xFromTrue = false;
        yX = Float.NaN;
        yY = Float.NaN;
        yFrame = NO;
        trueKnown = false;
        trueTried = false;
        trueXx = Float.NaN;
        trueXy = Float.NaN;
        slot = DisplacerLandingLaw.SLOT_ALL_BLOCKED;
        margin = Float.NaN;
        landed = false;
        nAtBind = NO;
        src = "none";
        bindFromEstimate = false;
        bindXx = Float.NaN;
        bindXy = Float.NaN;
        bindWout = NO;
        bindSu = Float.NaN;
        trueUpDone = false;
        trueUpDx = 0f;
        trueUpDy = 0f;
        trueUpSu = 0f;
        markerPaired = false;
        markerX = Float.NaN;
        markerY = Float.NaN;
        ghostFacing = Float.NaN;
        ghostPrevX = Float.NaN;
        ghostPrevY = Float.NaN;
        ghostMax = 0f;
        ghostBig = 0;
        drops = 0;
        lastDropLabel = NO;
        bodiesWire = 0;
        bodiesBodiless = 0;
        bodiesHulks = 0;
        bodiesAsteroids = 0;
        bodiesFar = 0;
        cams = 0;
    }

    private static float wrap180(float d) {
        return ((d % 360f) + 540f) % 360f - 180f;
    }

    private static String tick(long t) {
        return t == NO ? "NaN" : Long.toString(t);
    }

    // ---- read-only state and counts (the contract rows read them) ----
    static String mode() {
        return MODE;
    }

    boolean live() {
        return live;
    }

    StandDown standDown() {
        return standDown;
    }

    int standDowns(StandDown reason) {
        return standDowns[reason.ordinal()];
    }

    long kin() {
        return kin;
    }

    long kout() {
        return kout;
    }

    long predWin() {
        return predWin;
    }

    long roll() {
        return roll;
    }

    int predRolled() {
        return predRolled;
    }

    long win() {
        return win;
    }

    long wout() {
        return woutNow();
    }

    int chargeTicks() {
        return chargeTicks;
    }

    float winX() {
        return winX;
    }

    float winY() {
        return winY;
    }

    float xX() {
        return xX;
    }

    float xY() {
        return xY;
    }

    boolean xFromTrue() {
        return xFromTrue;
    }

    float yX() {
        return yX;
    }

    float yY() {
        return yY;
    }

    boolean trueKnown() {
        return trueKnown;
    }

    float trueXx() {
        return trueXx;
    }

    float trueXy() {
        return trueXy;
    }

    boolean landed() {
        return landed;
    }

    long nAtBind() {
        return nAtBind;
    }

    String src() {
        return src;
    }

    float bindSu() {
        return bindSu;
    }

    float trueUpDx() {
        return trueUpDx;
    }

    float trueUpDy() {
        return trueUpDy;
    }

    float trueUpSu() {
        return trueUpSu;
    }

    boolean trueUpDone() {
        return trueUpDone;
    }

    float lastLaw() {
        return lastLaw;
    }

    float ghostMax() {
        return ghostMax;
    }

    int ghostBig() {
        return ghostBig;
    }

    int drops() {
        return drops;
    }

    boolean pendValid() {
        return pendValid;
    }

    long pendWout() {
        return pendWout;
    }

    float pendX() {
        return pendX;
    }

    float pendY() {
        return pendY;
    }

    int ringCount() {
        return rCount;
    }

    int jumps() {
        return jumps;
    }

    int binds() {
        return binds;
    }

    int bindsMetered() {
        return bindsMetered;
    }

    int trueUps() {
        return trueUps;
    }

    int trueUpsMetered() {
        return trueUpsMetered;
    }

    int trueUpsSkipped() {
        return trueUpsSkipped;
    }

    int trueUpsRefused() {
        return trueUpsRefused;
    }

    /** Place writes (bind or true-up) the reach gate refused. */
    int reachRefusals() {
        return reachRefusals;
    }

    /** Census bodies skipped as far (the last census). */
    int bodiesFar() {
        return bodiesFar;
    }

    /** The census scratch {@link #putBody} fills (the rule's bodies). */
    float[] censusBodies() {
        return bodies;
    }

    /** Why the last census failed ({@link StandDown#NONE} when it did not). */
    StandDown censusFault() {
        return gatherFault;
    }

    int ghostFrames() {
        return ghostFrames;
    }

    int ghostFails() {
        return ghostFails;
    }

    int viewHolds() {
        return camHolds;
    }

    int viewFails() {
        return camFails;
    }

    int impulseDrops() {
        return impulseDrops;
    }

    int edgesForeign() {
        return edgesForeign;
    }

    int rowsNonFinite() {
        return rowsNonFinite;
    }

    int lawRows() {
        return lawRows;
    }

    float lawMax() {
        return lawMax;
    }

    int rowLines() {
        return rowLines;
    }
}
