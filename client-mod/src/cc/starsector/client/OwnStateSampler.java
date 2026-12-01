package cc.starsector.client;

import cc.starsector.client.net.PredictSession;
import cc.starsector.client.net.ServerEntityPose;
import cc.starsector.client.net.ServerSnapshotFrame;
import cc.starsector.server.runtime.TickRecordCodec;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI;
import com.fs.starfarer.api.combat.listeners.DamageListener;
import org.lwjgl.util.vector.Vector2f;

/**
 * The tick recorder's render-thread wiring, and the one
 * tick-record class that touches {@link ShipAPI} (getters only).
 *
 * <p>WHY: the echo clock pairs each delivered snapshot tick with the UP the server held when it
 * built that tick, and that UP names the render frame whose input values it carried. The own-ship
 * state of that frame is gone by the time the snapshot lands, so every frame is written into the
 * own-state ring at the input deposit, BEFORE the frame's reconcile, keyed by its frame index.
 *
 * <p>What runs here, all on the render thread:
 * <ul>
 * <li>{@link #bind}, at every session bind and every re-admit: the sink's LIVE
 *     {@code enabled()} read (taken after the admit seeded the match config) publishes the
 *     process's one clock and one ring into {@link TickRecordPort}, or nulls both. The pair is
 *     allocated ONCE, at the first bind that reads enabled, never in the frame sample; a client
 *     whose {@code enabled()} never reads true allocates neither. The own-hit feed registers here,
 *     once per combat.</li>
 * <li>{@link #frame}, once per frame while the ring is published: the stride setter when the
 *     delivered stride or tick timing changed, the ring sample, then the frame-index hand-off.</li>
 * <li>{@link #record}, once per delivered snapshot (main's join): the clock's
 *     pairing of that tick, the matched and the latest ring frame, the pure
 *     {@link TickRecordBuilder#fill}, then the sink's offer.</li>
 * </ul>
 *
 * <p>FRAME HAND-OFF: {@link #upFrame()} is written LAST in the frame's input mailbox (the sample
 * runs after every mailbox value of the frame is written) and the UP sender reads it FIRST, before
 * the values it sends. The index an UP records is therefore a lower bound: that UP carries the
 * indexed frame's values or, for a value the render thread re-wrote while the sender read, the next
 * frame's (a +1 frame tolerance, never -1).
 *
 * <p>INVARIANT (off costs one test): the plugin calls {@link #frame} only while
 * {@code TickRecordPort.ring} is non-null. A frame allocates nothing, takes no lock and never
 * waits; it logs only the first fault of the process. Two frames per process are timed into the
 * port (the first sample and the {@value #WARM_SAMPLE}th); no other frame reads the clock twice.
 */
final class OwnStateSampler {

    /** The frame whose sample cost the port keeps as the warm figure (frame 1 is the cold one). */
    static final long WARM_SAMPLE = 1024L;

    // ---- process-wide, render thread: the one clock + ring and the frame counter that keys the ring
    private static InputEchoClock clockInstance;
    private static OwnStateRing ringInstance;
    /** The render frame index, from 1 and monotone across combats, so no two combats share a ring key. */
    private static long frameIndex;
    /** The hand-off the UP sender reads (see the class doc); 0 = no frame sampled yet. */
    private static volatile long upFrame;
    /** The delivered stride last handed to the clock; 0 = none handed yet. */
    private static int appliedStride;
    /** Frames whose sample threw (each wrote nothing) and own-hit feed registrations that threw;
     *  counted, the first of each logs once. */
    private static long sampleFaults;
    private static long feedFaults;
    /** The tick-timing inputs last handed to the clock (ticks per second, the announced sim speed); 0 = none. */
    private static int appliedTps;
    private static float appliedSimSpeed;
    // ---- the record call's reused holders (render thread), allocated with the clock + ring, never per frame
    private static InputEchoClock.Pair recPair;
    private static OwnStateRing.Frame recMatched;
    private static OwnStateRing.Frame recLatest;
    private static TickRecordBuilder.In recIn;
    private static TickRecordBuilder recBuilder;
    private static int[] rec;
    /** Record builds, skipped snapshots and builds that threw, since the process began. */
    private static long recordBuilds;
    private static long recordSkips;
    private static long recordFaults;

    // ---- per combat, render thread
    private final PredictReconcileCombatPlugin plugin;
    /** The hull of the last sample: the own-hit feed's identity key. */
    private ShipAPI sampledShip;
    /** Set by the own-hit feed, consumed by the next sample. */
    private boolean ownHit;
    private boolean feedRegistered;
    /** The frame index of the last sample the ring took (0 = none): the record's latest frame, or no record. */
    private long sampledFrame;
    /** The previous delivered snapshot's tick and clean first arrival; the frames and largest dt since it. */
    private long prevSnapTick = Long.MIN_VALUE;
    private long prevArrivalNanos;
    private boolean prevArrivalSet;
    private long framesSinceSnap;
    private float maxDtSinceSnap;

    OwnStateSampler(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
    }

    /** The UP sender's read, any thread: the newest frame index handed off; 0 = none yet. */
    static long upFrame() {
        return upFrame;
    }

    /** Frames whose sample threw since the process began (render thread). */
    static long sampleFaults() {
        return sampleFaults;
    }

    /**
     * Publishes the process's clock + ring into the port, or nulls both, from the sink's live
     * {@code enabled()}. Called at the session bind and at each re-admit, AFTER that admit seeded
     * the match config; a stranger's server joined after a debug one therefore records nothing.
     */
    void bind() {
        if (!TickRecordPort.out.enabled()) {
            TickRecordPort.clock = null;
            TickRecordPort.ring = null;
            return;
        }
        if (clockInstance == null) {
            clockInstance = new InputEchoClock();
            ringInstance = new OwnStateRing();
            recPair = new InputEchoClock.Pair();
            recMatched = new OwnStateRing.Frame();
            recLatest = new OwnStateRing.Frame();
            recIn = new TickRecordBuilder.In();
            recBuilder = new TickRecordBuilder();
            rec = new int[TickRecordCodec.W];
        }
        registerOwnHitFeed();
        TickRecordPort.ring = ringInstance;
        TickRecordPort.clock = clockInstance; // the volatile publish, last: the readers see it fully built
    }

    /**
     * One frame while the ring is published, at the input deposit and BEFORE the frame's reconcile:
     * the stride setter (only when the delivered stride changed), one ring sample of the own hull
     * ({@code dt} = the frame's seconds; {@code heldMask} = the held-controls word the UP carries),
     * then the frame-index hand-off. A frame with no own hull, or whose sample threw, still advances
     * the index and hands it off: its slot is never written, so a reader reads a miss.
     */
    void frame(float dt, int heldMask) {
        OwnStateRing ring = TickRecordPort.ring;
        if (ring == null) {
            return;
        }
        long nanos = System.nanoTime();
        InputEchoClock clock = TickRecordPort.clock;
        int stride = ClientWireKnobs.snapStrideTicksValue();
        if (clock != null && stride != appliedStride) {
            appliedStride = stride;
            if (stride > 0) {
                clock.setStride(stride); // 0 = not delivered yet this admit: the clock keeps its last k
            }
        }
        int tps = ServerTickRate.ticksPerSecond();
        float speed = plugin.clockServo.simSpeed();
        if (clock != null && (tps != appliedTps || speed != appliedSimSpeed)) {
            appliedTps = tps;
            appliedSimSpeed = speed;
            clock.setTickTiming(1.0 / tps, speed); // on change only; a non-positive input is refused + counted there
        }
        long f = ++frameIndex;
        framesSinceSnap++;
        if (dt > maxDtSinceSnap) {
            maxDtSinceSnap = dt;
        }
        CombatEngineAPI engine = plugin.engine;
        ShipAPI ship = plugin.ownShip != null ? plugin.ownShip : engine != null ? engine.getPlayerShip() : null;
        if (ship != null) {
            try {
                sampleShip(ring, f, nanos, dt, ship, heldMask);
            } catch (RuntimeException fault) {
                if (sampleFaults++ == 0L) {
                    PilotWatchLog.info("tickrec sample fault=" + fault.getClass().getSimpleName()
                            + " (that frame wrote nothing; later faults only count)");
                }
            }
        }
        upFrame = f;
        if (f == 1L || f == WARM_SAMPLE) {
            long cost = System.nanoTime() - nanos;
            if (f == 1L) {
                TickRecordPort.sampleFirstNanos = cost;
            } else {
                TickRecordPort.sampleWarmNanos = cost;
            }
        }
    }

    /**
     * Main's join: one tick record per DELIVERED snapshot, called at
     * the plugin's fresh-snapshot block while the ring is published, after this frame's sample and BEFORE its
     * reconcile. The clock pairs the tick, the ring gives the matched and the latest frame, the builder fills
     * the reused int row and the sink copies it. Nothing allocates, locks or waits; only the first fault of
     * the process logs. The first build and the {@value #WARM_SAMPLE}th are timed into the port.
     *
     * <p>NO RECORD, counted in {@code TickRecordPort.recordSkips}, for a snapshot that does not carry the own
     * hull or on a frame whose sample wrote nothing: a reader sees a SIM_TICK step that is not the next
     * record's INTERVAL_TICKS. INTERVAL, MISSED, FRAMES and MAX_DT span the snapshots the RENDER thread saw (a
     * tick lost, late or conflated between two frames is missed alike); MISSED = the interval minus one
     * delivered stride. CR_AGE and CLOAK_AGE = the tick minus the merger's tier assert tick, and
     * {@code Integer.MAX_VALUE} = never asserted; an identity frame that carries the tier reads age 0
     * ({@code TickRecordBuilder.tierAge}). LANE stays 0 (unknown): the merger publishes no record
     * kind, and a keyframe reads as CR_AGE 0. ARRIVAL_DELTA is 0 unless this tick and the previous delivered
     * one both read a clean first arrival. LOCAL_FLAGS is the LATEST frame's word (ruled: the edge classes
     * are windows far longer than one loop age, and the codec has one slot).
     */
    void record(ServerSnapshotFrame snapshot) {
        long tick = snapshot.simTick();
        long prevTick = prevSnapTick;
        long frames = framesSinceSnap;
        float maxDt = maxDtSinceSnap;
        prevSnapTick = tick;
        framesSinceSnap = 0L;
        maxDtSinceSnap = 0f;
        OwnStateRing ring = TickRecordPort.ring;
        InputEchoClock clock = TickRecordPort.clock;
        TickRecordOut out = TickRecordPort.out;
        PredictSession s = plugin.session;
        if (ring == null || clock == null || s == null || !out.enabled()) {
            return;
        }
        try {
            ShipAPI ship = sampledShip;
            ServerEntityPose wire = snapshot.entityById(s.shipId());
            if (wire == null || ship == null || sampledFrame != frameIndex || !ring.read(sampledFrame, recLatest)) {
                prevArrivalSet = false; // the next delta would span a snapshot with no record
                TickRecordPort.recordSkips = ++recordSkips;
                return;
            }
            boolean timed = recordBuilds == 0L || recordBuilds == WARM_SAMPLE - 1L;
            long began = timed ? System.nanoTime() : 0L;
            recordBuilds++;
            InputEchoClock.Pair pair = recPair;
            boolean valid = clock.pair(s.tickRecordGeneration(), s.tickRecordRound(), tick, pair);
            OwnStateRing.Frame matched = valid && ring.read(pair.matchedFrame, recMatched) ? recMatched : null;
            TickRecordBuilder.In in = recIn;
            in.intervalTicks = prevTick == Long.MIN_VALUE || tick <= prevTick ? 1L : tick - prevTick;
            in.missedTicks = Math.max(0L, in.intervalTicks - Math.max(1, appliedStride));
            in.crAgeTicks = TickRecordBuilder.tierAge(tick, wire.crTierTick(),
                    ServerEntityPose.UNKNOWN_CLOAK_TIER_TICK, wire.hasCr());
            in.cloakAgeTicks = TickRecordBuilder.tierAge(tick, wire.cloakTierTick(),
                    ServerEntityPose.UNKNOWN_CLOAK_TIER_TICK, wire.hasPhaseCloakState());
            boolean arrived = pair.datagrams > 0L;
            in.arrivalDeltaNanos = arrived && prevArrivalSet ? pair.firstArrivalNanos - prevArrivalNanos : 0L;
            prevArrivalSet = arrived;
            prevArrivalNanos = pair.firstArrivalNanos;
            in.wireLocX = wire.locX();
            in.wireLocY = wire.locY();
            in.wireVelX = wire.velX();
            in.wireVelY = wire.velY();
            in.wireFacing = wire.facing();
            in.wireAngVel = wire.angularVelocity();
            boolean fluxTier = wire.hasFlux();
            in.wireFlux = fluxTier ? wire.currFlux() : 0f;
            in.wireHardFlux = wire.hasHardFlux() ? wire.hardFlux() : 0f;
            in.wireHull = wire.hitpoints();
            in.wireCr = wire.hasCr() ? wire.cr() : 0f;
            in.maxFlux = fluxTier && wire.maxFlux() > 0f ? wire.maxFlux() : ship.getMaxFlux();
            in.maxHull = wire.hasMaxHp() ? wire.maxHp() : ship.getMaxHitpoints();
            in.maxCr = 1f;
            in.localHull = ship.getHitpoints();
            in.localCr = ship.getCurrentCR();
            in.framesInInterval = frames;
            in.maxDtSeconds = maxDt;
            in.wireFlags = wireFlags(wire);
            in.liveAccel = ship.getAcceleration(); // the engine controller's effective value, system included
            in.tps = ServerTickRate.ticksPerSecond();
            in.drops = TickRecordPort.sinkDrops;
            TickRecordBuilder b = recBuilder;
            if (b.fill(rec, pair, matched, recLatest, in)) {
                out.offer(rec);
            }
            if (b.saturations() != TickRecordPort.buildSaturations) {
                TickRecordPort.buildSaturations = b.saturations();
            }
            if (b.matchedMisses() != TickRecordPort.buildMatchedMisses) {
                TickRecordPort.buildMatchedMisses = b.matchedMisses();
            }
            if (b.refused() != TickRecordPort.buildRefused) {
                TickRecordPort.buildRefused = b.refused();
            }
            if (timed) {
                long cost = System.nanoTime() - began;
                if (recordBuilds == 1L) {
                    TickRecordPort.recordFirstNanos = cost;
                } else {
                    TickRecordPort.recordWarmNanos = cost;
                }
            }
        } catch (RuntimeException fault) {
            if (recordFaults++ == 0L) {
                PilotWatchLog.info("tickrec record fault=" + fault.getClass().getSimpleName()
                        + " (that snapshot built no record; later faults only count)");
            }
            TickRecordPort.recordFaults = recordFaults;
        }
    }

    /**
     * The wire's flag word for {@code TickRecordCodec.WIRE_FLAGS}, the wire's own codes (never re-mapped onto
     * the local word's): bits 0-7 the flux status flags exactly as carried, bit 8 = the flux tier was carried,
     * bits 12-15 the system state code plus 1, bits 16-19 the cloak state code plus 1 (0 = never carried).
     */
    static int wireFlags(ServerEntityPose wire) {
        int word = wire.hasFluxFlags() ? (wire.fluxFlags() & 0xFF) | 0x100 : 0;
        word |= ((wire.systemStateCode() + 1) & 0xF) << 12;
        word |= ((wire.cloakStateCode() + 1) & 0xF) << 16;
        return word;
    }

    private void sampleShip(OwnStateRing ring, long f, long nanos, float dt, ShipAPI ship, int heldMask) {
        if (ship != sampledShip) {
            sampledShip = ship;
            ownHit = false; // a hit on the previous hull never marks this one
        }
        Vector2f loc = ship.getLocation();
        Vector2f vel = ship.getVelocity();
        FluxTrackerAPI flux = ship.getFluxTracker();
        ShieldAPI shield = ship.getShield();
        ServerSnapshotFrame snap = plugin.latestSnapshot;
        // The burst latch as the previous reconcile left it (this runs before the frame's reconcile).
        boolean burstLive = PredictKnobConfig.BURST_EXEMPT_ENABLED && snap != null
                && BurstWindowLaw.live(snap.simTick(), plugin.burstUntilTick);
        int flags = OwnStateRing.packFlags(flux.isOverloaded(), flux.isVenting(), ship.isPhased(),
                shield != null && shield.isOn(), burstLive, ownHit, stateCode(ship.getSystem()),
                stateCode(ship.getPhaseCloak()), edgeClass(ship, loc.y, nanos));
        ownHit = false;
        PredictSession s = plugin.session;
        if (ring.sample(f, nanos, dt, loc.x, loc.y, vel.x, vel.y, ship.getFacing(), ship.getAngularVelocity(),
                flux.getCurrFlux(), flux.getHardFlux(), flags, heldMask, s != null ? s.lastUpSeq() : 0L,
                plugin.fireLanes.ownHullEpoch)) {
            sampledFrame = f;
        }
    }

    /**
     * The frame's ONE edge class (an {@code OwnStateRing.EDGE_*} code), by precedence: a local park
     * while the wire holds the hull on the map comes first (PARKED_FIRST while the dive plays out,
     * else PARK_ONLY, whose long run is a client-only park, so it never hides under a broader
     * class); then the wire's off-map park; the dive; a cursor-teleport send inside its latch window;
     * the fly-in hold. The wire pose is the last one the reconcile adopted (this runs before the
     * frame's reconcile); with none yet the wire reads on-map. Every frame inside a teleport's latch
     * window is marked: a frame cannot know which one the server's teleport lands on.
     */
    private int edgeClass(ShipAPI ship, float localY, long nanos) {
        ServerEntityPose wire = plugin.lastOwnPose;
        float wireY = wire != null ? wire.locY() : Float.NaN;
        boolean diving = plugin.phaseDive.isDiving(ship);
        if (OwnReconEdgeLaw.localParkOnly(wireY, localY)) {
            return diving ? OwnStateRing.EDGE_LOCAL_PARKED_FIRST : OwnStateRing.EDGE_LOCAL_PARK_ONLY;
        }
        if (OwnReconEdgeLaw.offMap(wireY)) {
            return OwnStateRing.EDGE_WIRE_OFF_MAP;
        }
        if (diving) {
            return OwnStateRing.EDGE_DIVE;
        }
        if (OwnReconEdgeLaw.teleportLatched(TeleportCursorLane.lastSendNanos(), Long.MIN_VALUE, nanos)) {
            return OwnStateRing.EDGE_TELEPORT_LATCHED;
        }
        ShipSystemAPI drive = ship.getTravelDrive();
        if (drive != null && drive.isOn() || wire != null && OwnVelReconcileLaw.flyInHold(wire.velX(),
                wire.velY(), ship.getMutableStats().getMaxSpeed().getModifiedValue(), false)) {
            return OwnStateRing.EDGE_FLY_IN_HOLD;
        }
        return OwnStateRing.EDGE_NONE;
    }

    /**
     * A ship system's state code for the flags word, in [0, 7]: 0 = no such system (or no state),
     * IDLE 1, IN 2, ACTIVE 3, OUT 4, COOLDOWN 5, and 7 = a state this build does not name. Explicit,
     * never the enum ordinal, so an engine that reorders the enum cannot silently shift a code.
     */
    static int stateCode(ShipSystemAPI system) {
        ShipSystemAPI.SystemState state = system != null ? system.getState() : null;
        if (state == null) {
            return 0;
        }
        if (state == ShipSystemAPI.SystemState.IDLE) {
            return 1;
        }
        if (state == ShipSystemAPI.SystemState.IN) {
            return 2;
        }
        if (state == ShipSystemAPI.SystemState.ACTIVE) {
            return 3;
        }
        if (state == ShipSystemAPI.SystemState.OUT) {
            return 4;
        }
        return state == ShipSystemAPI.SystemState.COOLDOWN ? 5 : 7;
    }

    private void registerOwnHitFeed() {
        CombatEngineAPI engine = plugin.engine;
        if (feedRegistered || engine == null) {
            return;
        }
        feedRegistered = true;
        try {
            engine.getListenerManager().addListener(new OwnHitFeed(this));
        } catch (RuntimeException fault) {
            if (feedFaults++ == 0L) {
                PilotWatchLog.info("tickrec own-hit feed registration fault=" + fault.getClass().getSimpleName()
                        + " (the own-hit flag reads 0 this combat)");
            }
        }
    }

    /**
     * The engine's own damage seam: marks a hit on the sampled hull since the previous sample (the
     * engine applies damage on the render thread). One identity compare per damage event; registered
     * at the first enabled bind of a combat and gone with that combat's engine.
     */
    static final class OwnHitFeed implements DamageListener {
        private final OwnStateSampler sampler;

        OwnHitFeed(OwnStateSampler sampler) {
            this.sampler = sampler;
        }

        @Override
        public void reportDamageApplied(Object source, CombatEntityAPI target, ApplyDamageResultAPI result) {
            if (target != null && target == sampler.sampledShip) {
                sampler.ownHit = true;
            }
        }
    }
}
