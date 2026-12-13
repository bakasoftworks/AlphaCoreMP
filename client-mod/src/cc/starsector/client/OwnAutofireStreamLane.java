package cc.starsector.client;

import cc.starsector.client.net.ClientGameplayEdgeEvent;
import cc.starsector.client.net.PredictSession;
import cc.starsector.client.net.ServerSnapshotFrame;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.loading.ProjectileSpawnType;
import com.fs.starfarer.api.loading.ProjectileSpecAPI;
import com.fs.starfarer.api.loading.ProjectileWeaponSpecAPI;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.lwjgl.util.vector.Vector2f;

/**
 * The DOOR and the ROUND of the own-autofire stream: under the server-delivered switch
 * ({@link ClientWireKnobs#ownStreamValue()}, default off) a seat's own autofire guns stop firing on the kit's own
 * guess and fire on the server's cue. The door owns the kit side of that hand-over up to the trigger:
 * <ul>
 * <li>the MOUNT TABLE, bound to the own body by identity: each weapon's scope verdict
 * ({@link OwnAutofireStreamLaw#scope}), its group (read once per build: the engine's lookup walks the groups and
 * copies lists) and whether its autofire wrapper has bound. A mount is STREAM-OWNED iff it is in scope and its
 * wrapper bound; another mod's autofire pick has no wrapper and stays on today's path whole;</li>
 * <li>the PEEK ({@link #peek}), run before the player-ship controls and the engine advance: it looks at the queued
 * server events without removing any and ARMS at most one cue per stream-owned mount;</li>
 * <li>the ANSWER ({@link #answer}), which the autofire wrapper returns in place of the vanilla verdict for a held
 * mount: no armed cue = false (the hold); an armed cue = one native shot behind the pre-reads and the bend cap, or
 * a refusal the draw side turns into a drawn copy;</li>
 * <li>the bounds a hostile host meets, each refusing and counting: the refire floor ({@link #admitFloor}), the
 * kit-clock cooldown gate ({@link OwnAutofireStreamLaw#cooldownRefuses}), the peek's age gate, the peek walk, the
 * tag cap, the cap of the answered-cue memory;</li>
 * <li>the flux-pin sample ({@link #samplePin}), the round tag map's structure ({@link #mintTag}) and two row
 * families: the edge rows ({@code own-stream edge=}) and the per-mount arm stamp ({@code own-stream arm}).</li>
 * </ul>
 *
 * <p>WHY a peek and not the drain: the engine asks a gun whether to fire inside its own advance, and the event
 * drain runs in the plugin's. A cue must be known before the engine asks, so the peek reads the queue early and the
 * drain stays what it is: nothing here removes an event.
 *
 * <p>THE ROUND: every server-stamped autofire discharge on a stream-owned mount is drawn
 * exactly once. The plugin's event drain offers each own discharge to {@link #offerOwnDischarge}; an event the
 * stream TAKES never reaches the pairing ledger, so it can never expire into an adopted second round. In order:
 * the refire floor (refused = not drawn, no flux); a round the kit's own gun already fired on this event's cue
 * ({@link #takeNativeRound}, paired by identity at its birth) IS the round; else a round the kit fired on its own
 * before the switch came on pairs as the ledger always paired it; else the server's copy is spawned in this frame
 * ({@link AuthoritativePresenter#presentOwnStreamDischarge}), with the reason no native shot happened. Both kinds
 * of round take the ONE age write ({@link #ageWrite}) and a tag. Every spawn-path event past the floor pays the
 * shot's flux through the engine's own soft add, drawn or not, unless the last flux pin already holds it. Each
 * round writes one row on the row family's own budget ({@link OwnStreamRoundRowBudget}). The stream writes no ammo.
 *
 * <p>WHO STILL HEARS A STREAM ROUND (every ledger and meter the pairing path feeds, by round kind):
 * <ul>
 * <li>the plugin's birth counters and the in-lock fire witness: a NATIVE round is the kit's own gun's and is
 * counted by the birth sink like any own round; a SPAWN is not counted (no gun cycle ran on the kit, and the
 * projectile scan skips a presented round);</li>
 * <li>the damage witness's own-discharge intake: native = the birth sink; spawn = called here, at the spawn;</li>
 * <li>{@code recordLocalDischarge}'s cadence note and never-fired seed mask: native = fed as any own shot (both
 * run before the identity pair); spawn = not fed, since they describe the kit's own gun;</li>
 * <li>the fire declaration: native = never declared (the declaration skips an autofiring group's shot); spawn =
 * never reaches it (no local round exists);</li>
 * <li>the mount-confirmed bit and the wire aim resolve: once per taken event, at the identity pair for a native
 * round and in {@code matchAuthDischargeTaken} for every other taken event past the floor;</li>
 * <li>the pending server-discharge ledger, its cap, and its expiry into an adopt (with the adopt's false-late
 * ring, recent-adopt ring, burst note, mount seed, missile track, missile enrol and fuse tag): never, for a taken
 * event. It is not enqueued, so nothing of it expires; the stream seeds no mount, and a gun in scope fires no
 * missile and no fused shell;</li>
 * <li>the re-arm latch: native = armed at the identity pair with the event's own tick; a flip-window pair = armed
 * in the shared pair body; an unpaired taken event = the same truth stamp the ledger path makes;</li>
 * <li>the own-lead drain: a flip-window pair only (the shared pair body); a native or spawned round has no kit
 * fire time to drain;</li>
 * <li>the agree count: every identity and flip-window pair; the pairs-formed count: flip-window pairs only (it
 * is the ledger search's own count, and an identity pair runs no search);</li>
 * <li>the own-fire lock's ammo law: a taken event is in neither of its ledgers (no pending local, no owed server
 * discharge), so a spawn's ammo difference reads as settled and takes the server's count; a native round spends
 * its own ammo;</li>
 * <li>the presented-own set: spawn = added here, so the projectile scan skips the round; native = never in it.</li>
 * </ul>
 *
 * <p>ONE NATIVE SHOT PER HOST EVENT: every event the peek judges is remembered by identity
 * ({@link #seen}), and the floor's verdict on an event is decided once and replays. An event whose cue answered
 * true is never armed again: its entry outlives every table clear (a switch flip, a re-admit, a body swap, a frame
 * outside {@code on}), so frames whose drain did not run cannot fire one event twice whatever happens to the table
 * in between. An event the pairing ledger would pair with a round the kit fired on its own before the switch came
 * on is not armed at all ({@link OwnStreamRoundLaw#PEEK_PREFLIP}): that round IS the event's.
 *
 * <p>WHO REMOVES A KEPT ENTRY: the drain of its event, in every mode; the round reset; and
 * the round sweep ({@link #sweepGone}) once the event is past the age cap at the last peek label (the peek never
 * arms an event that old, and the draw refuses it) and no native round of it still waits for the drain. A native
 * round waiting for its event ({@link #born}) leaves the same three ways, the sweep also needing the engine to
 * hold the round no longer. A re-admit removes neither (a round fired before the blackout still meets its
 * event after it). An event that never drains holds neither past the first sweep
 * after its round is gone and its label is that old. CAPS: at most {@link OwnStreamRoundLaw#BORN_MAX} rounds wait (one
 * more evicts the oldest, counted) and at most {@link OwnStreamRoundLaw#ANSWERED_MAX} entries are kept (at it no cue is
 * armed, counted: the event is drawn as the server's copy). THE DRAIN of an event whose entry was removed finds
 * no round to take; what it draws instead is stated at {@link #born}.
 *
 * <p>THE REAL GUN'S RATE is bounded twice: by the refire floor on the host's tick labels, and by the cooldown gate
 * on the kit's own engine clock (a cue's reset cuts at most half the gun's own interval). Whatever labels a host
 * sends, the gun fires at most twice its own rate on the kit's clock.
 *
 * <p>COST (the frame-loop rule): with the switch off and nothing owed the plugin's call site pays one volatile read
 * and the three plain field tests of {@link #live()} and never enters this class; the wrapper pays one volatile
 * read; the drain pays one more plain field test per own autofire event. With it on, a frame pays the edge
 * sampler's reads (a fixed handful per ship, one per group, one per in-scope gun), one bounded queue walk under the
 * intake lock (reference copies only; every engine read happens outside the lock), per due cue of a stream-owned
 * mount one question to the pairing ledger (no pending local = one test; else one pass over them, no allocation)
 * and, per armed cue, the pre-reads and the cooldown gate's three reads once.
 *
 * <p>Thread: render thread only, like the plugin state it reads. No engine type is reached by reflection: public API
 * and project classes only.
 */
final class OwnAutofireStreamLane {

    /** A cue's disposition. ARMED = waiting for the wrapper to ask (an arm the engine never asked stays ARMED). */
    enum CueState { ARMED, ANSWERED_TRUE, REFUSED }

    /**
     * One server discharge the peek armed for a native shot, kept by event identity while the event stays queued.
     * Written by the door only; the draw side reads it.
     */
    static final class Cue {
        final ClientGameplayEdgeEvent event;
        /** The own ship's mount ordinal, {@code >= 0}. */
        final int mount;
        CueState state = CueState.ARMED;
        /** The refusal token when REFUSED (an {@link OwnAutofireStreamLaw} {@code WHY_*}), else null. */
        String why;
        /** ANSWERED_TRUE only: the gun was not idle when the engine's own reset ran before the shot. */
        boolean forced;
        /** The kit barrel against the server's mount angle at the answer, degrees {@code 0..180}; NaN = unread. */
        float bendDeg = Float.NaN;
        /** The cap that bend was tested against, degrees; NaN = unread or not finite. */
        float bendCap = Float.NaN;
        /** The plugin's frame ordinal at the answer ({@code >= 0}); -1 = never answered. */
        long frame = -1L;
        private boolean birthTaken;

        Cue(ClientGameplayEdgeEvent event, int mount) {
            this.event = event;
            this.mount = mount;
        }
    }

    /** One drawn or native round of the stream, keyed by the round's identity in {@link #tags}. */
    static final class Tag {
        /** The server discharge's tick. */
        final long evTick;
        /** The own ship's mount ordinal. */
        final int mount;
        /** The snapshot label the round's place matched right after the one age write: {@link #evTick} plus the
         *  labels a native round had flown on its own by then (0 for a spawned copy) plus the labels the write
         *  moved it by (both 0 = drawn at the muzzle). Equals {@link #evTick} until that write, final after it. */
        long drawLabel;
        /** The round's own {@code getElapsed()} read right after the age write (at the mint until then), seconds;
         *  NaN only for a tag minted on something that is no projectile. Flight since the draw =
         *  {@code getElapsed() - drawElapsed}. */
        float drawElapsed = Float.NaN;
        /** Damage events seen on this round (a tag is never consumed by a hit); the damage seam bumps it. */
        int hits;

        Tag(long evTick, int mount) {
            this.evTick = evTick;
            this.mount = mount;
            this.drawLabel = evTick;
        }
    }

    /** One row of the mount table. */
    private static final class Entry {
        final WeaponAPI weapon;
        final int ordinal;
        OwnAutofireStreamLaw.Scope scope = OwnAutofireStreamLaw.Scope.UNREAD;
        /** The weapon's group, read ONCE at the build; null = none. */
        WeaponGroupAPI group;
        int groupIndex = -1;
        boolean wrapperBound;
        /** The refire floor's last accepted tick; only ever rises. */
        long lastAcceptedTick = OwnAutofireStreamLaw.NO_TICK;
        /** This frame's arm (or its answered cue); cleared at the next peek. */
        Cue cue;
        /** Set by {@link #answer} when the vanilla verdict said fire; consumed by the next peek's sampler. */
        boolean wantFire;
        float silentSec;
        boolean silentReported;
        /** The held-silent limit of this silent spell (the law's second + the gun's interval); 0 = not read yet. */
        float silentLimitSec;
        boolean silentHeld;
        boolean disabledSeen;
        boolean stampDirty = true;
        String slotId = "-";
        String weaponId = "-";
        boolean usesAmmo;

        Entry(WeaponAPI weapon, int ordinal) {
            this.weapon = weapon;
            this.ordinal = ordinal;
        }

        /** A server round on this mount, or the vanilla verdict stopped saying fire: the silent spell ends. */
        void notSilent() {
            silentSec = 0f;
            silentReported = false;
            silentLimitSec = 0f;
        }
    }

    /** What the peek decided about one queued event, by identity. */
    private static final class Seen {
        boolean floorAccepted;
        int gen;
        Cue cue;
        boolean refusalCounted;
        /** The event was counted as left for the flip-window pair. */
        boolean preflipCounted;
        /** The last peek's verdict on the event, a {@link OwnStreamRoundLaw} {@code PEEK_*}: why it was or was not armed. */
        byte verdict;

        /** The event's cue fired the real gun: the entry is kept until the event drains, the round resets or the
         *  round sweep removes it ({@link OwnAutofireStreamLane#sweepGone}). */
        boolean answered() {
            return cue != null && cue.state == CueState.ANSWERED_TRUE;
        }
    }

    /** One open edge row: it prints when {@link OwnAutofireStreamLaw#EDGE_AFTER_SEC} of frame time has passed. */
    private static final class Edge {
        String kind;
        String detail;
        long frame;
        long label;
        float ageSec;
        long first = OwnAutofireStreamLaw.NO_TICK;
        long last = OwnAutofireStreamLaw.NO_TICK;
        int rounds;
    }

    private final PredictReconcileCombatPlugin plugin;

    // ---- latched switch state ---------------------------------------------------------------------------------------
    private int mode = ClientWireKnobs.OWN_STREAM_OFF;
    private boolean follow;
    private long onTick = OwnAutofireStreamLaw.NO_TICK;
    private long offTick = OwnAutofireStreamLaw.NO_TICK;
    /** A round reset ran with the switch not off: the first peek that reads a snapshot published after that reset
     *  stamps {@link #onTick} with its label, as a flip to on does. */
    private boolean onTickOwed;
    /** The published frame the reset behind {@link #onTickOwed} read (its label is the dead round's); null = none. */
    private ServerSnapshotFrame resetSnap;
    private long reAdmitsSeen;
    private long lastPeekTick = OwnAutofireStreamLaw.NO_TICK;
    /** The minute door print's clock ({@link #minuteDoor}): the snapshot
     *  label the next print is due at (one above {@link OwnAutofireStreamLaw#NO_TICK} = unarmed: the first
     *  labeled peek passes it) and the busy sum ({@link #busySum}) that pass and every later one saw. */
    private long doorDue = OwnAutofireStreamLaw.NO_TICK + 1;
    private long doorBusy;
    /** The label {@link #doorDue} was last armed at ({@link #doorArm});
     *  {@link OwnAutofireStreamLaw#NO_TICK} = never, and again after a round reset. */
    private long doorArmed = OwnAutofireStreamLaw.NO_TICK;
    private int peekSeq;

    // ---- the mount table --------------------------------------------------------------------------------------------
    private ShipAPI tableBody;
    private Entry[] entries;
    private IdentityHashMap<WeaponAPI, Entry> byWeapon;
    private WeaponGroupAPI[] groups;
    private boolean[] groupAuto;
    private int builtAtPeek;
    private boolean stampOwed;
    /** The last non-null own body seen, so a body swap reads as a respawn; dropped at a round wrap. */
    private ShipAPI lastBody;

    // ---- the edge sampler's baselines (valid while {@link #baselined}) ----------------------------------------------
    private boolean baselined;
    private boolean ventSeen;
    private boolean overloadSeen;
    private boolean holdFireSeen;
    private boolean phasedSeen;
    private boolean systemSeen;
    private WeaponGroupAPI selectedSeen;
    private final Edge[] openEdges = new Edge[OwnAutofireStreamLaw.EDGE_OPEN_MAX];
    private int openEdgeCount;

    // ---- the peek's memory ------------------------------------------------------------------------------------------
    /**
     * Every event the peek judged, by identity: the floor's verdict (decided once), the cue if one was armed and
     * the last verdict. An entry whose cue did not answer true lives until a later walk no longer meets its event,
     * until the table is cleared or until a peek outside {@code on}; one walk meets at most
     * {@link OwnAutofireStreamLaw#PEEK_WALK_MAX} events, so within a walk the map holds up to twice that many of
     * them (the last walk's and this one's, until the sweep at its end). An entry whose cue ANSWERED TRUE is kept
     * through all of those: {@link #answeredKept} of them, at most {@link OwnStreamRoundLaw#ANSWERED_MAX}.
     *
     * <p>WHO REMOVES A KEPT ONE, in every mode: the drain of its event
     * ({@link #offerOwnDischarge}); the round reset; and the round sweep ({@link #sweepGone}, on the
     * projectile-set sweep's cadence) once its event is past the age cap at the last peek label
     * ({@link OwnStreamRoundLaw#sweepAged}) and no native round of it still waits in {@link #born} (the sweep takes a
     * waiting round only when the engine no longer holds it). A re-admit removes none, here or there: the cue
     * fired the real gun before the blackout, and forgetting the verdict would arm the same queued event again,
     * forgetting the round would draw it a second time. So an event that leaves the queues
     * undrained holds its entry until the first sweep after it has aged out and its round is gone. AT THE CAP no
     * further cue is armed ({@link #answeredFull}): fail closed, the event is drawn as the server's copy. THE
     * DRAIN OF A SWEPT ENTRY'S EVENT, should it still come, finds no verdict, no cue and no round: with the
     * switch on the floor judges the event afresh, and at the sweep's peek label or a later one the draw refuses
     * it ({@code skip=stale}); with the switch off it is the pairing ledger's, as any event with no waiting round.
     */
    private final IdentityHashMap<ClientGameplayEdgeEvent, Seen> seen =
            new IdentityHashMap<ClientGameplayEdgeEvent, Seen>();
    /** The entries of {@link #seen} whose cue answered true, {@code 0..OwnStreamRoundLaw.ANSWERED_MAX}. */
    private int answeredKept;
    private int gen;
    private final ArrayList<ClientGameplayEdgeEvent> candidates = new ArrayList<ClientGameplayEdgeEvent>();
    /** The last event the floor judged outside the peek, and its verdict: a repeated ask replays it. */
    private ClientGameplayEdgeEvent lastAskedEvent;
    private boolean lastAskedAccepted;

    // ---- the flux pin -----------------------------------------------------------------------------------------------
    private long pinFramesSeen;
    private long lastPinTick = OwnAutofireStreamLaw.NO_TICK;

    // ---- the tag map ------------------------------------------------------------------------------------------------
    private final IdentityHashMap<Object, Tag> tags = new IdentityHashMap<Object, Tag>();
    /** The hit bracket around a tagged round's damage apply: the engine-level modifier
     *  and listener that read {@link #tags} by identity. */
    final OwnStreamHitBracket hitBracket;

    // ---- the door's counters (cumulative; the door row prints them) -------------------------------------------------
    long peeks;
    long tableBuilds;
    /** Events armed, each at its FIRST arm (an un-answered verdict forgotten at a table clear counts again). */
    long armed;
    long nativeTrue;
    long nativeForced;
    long refusedDisabled;
    long refusedAmmo;
    long refusedState;
    long refusedAim;
    /** Armed cues the kit-clock cooldown gate refused. */
    long refusedCooldown;
    /** Events the arm walk left un-armed for the flip-window pair, each counted once. */
    long peekPreflip;
    /** Events not armed because the answered-cue memory was full, each counted once. */
    long answeredFull;
    /** Faults inside the peek's meters; each also counts into {@link #faults}. */
    long meterFaults;
    long holds;
    /** Events the refire floor refused, each counted once. */
    long floor;
    long peekStale;
    long pinCovered;
    long tagFull;
    long tagDup;
    long tagsMinted;
    long tagsPruned;
    long walkCut;
    long wireRounds;
    long heldSilent;
    long faults;
    private boolean faultLogged;

    // ---- the draw side's counters (it increments them; the edge rows print them) -------------------------------------
    long preflip;
    long postflip;
    long nativeOrphan;
    long extraBirth;

    OwnAutofireStreamLane(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
        this.hitBracket = new OwnStreamHitBracket(plugin, this);
    }

    // ==== reads for the draw side and the damage seam ================================================================

    /** The switch value latched at this frame's peek: a {@link ClientWireKnobs} {@code OWN_STREAM_*}, {@code 0..2}. */
    int mode() {
        return mode;
    }

    /** The snapshot label at the last flip from off, or at the first snapshot published after a round reset that
     *  ran with the switch not off; {@link OwnAutofireStreamLaw#NO_TICK} = none (a reset clears it), or before the
     *  first snapshot. */
    long onTick() {
        return onTick;
    }

    /** The snapshot label at the last flip to off; {@link OwnAutofireStreamLaw#NO_TICK} = none (a round reset
     *  clears it). */
    long offTick() {
        return offTick;
    }

    /** Whether the peek has work with the switch off: the flip to off itself, an arm stamp or an open edge row. */
    boolean live() {
        return mode != ClientWireKnobs.OWN_STREAM_OFF || stampOwed || openEdgeCount > 0;
    }

    /** Whether own mount {@code mount} (any int) is stream-owned now: the table is the own body's, the mount is in
     *  scope and its wrapper has bound. False on every mount while the switch is off (nothing binds then). */
    boolean streamOwned(int mount) {
        return ownedEntry(mount) != null;
    }

    /**
     * The data-class predicate alone: whether own mount {@code mount} (any int) holds a gun
     * the stream may own ({@link OwnAutofireStreamLaw#scope}), wrapper or not, switch on or off. Read from the
     * mount table while it is bound to the own body; with the switch off (no table) the verdict is resolved on a
     * mount's first ask and cached per body, cleared with the table.
     */
    boolean inScope(int mount) {
        ShipAPI own = plugin.ownShip;
        if (own == null || mount < 0) {
            return false;
        }
        Entry[] es = entries;
        if (es != null && own == tableBody) {
            return mount < es.length && es[mount].scope.inScope();
        }
        return offScope(own, mount);
    }

    private boolean offScope(ShipAPI own, int mount) {
        try {
            byte[] cache = offScope;
            if (cache == null || own != offScopeBody) {
                List<WeaponAPI> all = own.getAllWeapons();
                cache = new byte[all == null ? 0 : all.size()];
                offScope = cache;
                offScopeBody = own;
            }
            if (mount >= cache.length) {
                return false;
            }
            if (cache[mount] == 0) {
                WeaponAPI w = own.getAllWeapons().get(mount);
                Entry probe = new Entry(w, mount);
                if (w != null) {
                    readEntry(probe, own, NO_GROUPS);
                }
                cache[mount] = (byte) (probe.scope.inScope() ? 1 : 2);
            }
            return cache[mount] == 1;
        } catch (Throwable t) {
            fault("offScope", t);
            return false;
        }
    }

    /**
     * The last peek's verdict on a queued event, a {@link OwnStreamRoundLaw} {@code PEEK_*}: armed, or why not (a second
     * cue of one mount in one frame, the flux pin, no tag room, past the age cap, the floor, left for the
     * flip-window pair, the answered-cue memory full).
     * {@link OwnStreamRoundLaw#PEEK_NONE} = the peek never judged it: it arrived after the peek, was ahead of the peek's
     * snapshot, or fell outside the walk.
     */
    byte peekVerdict(ClientGameplayEdgeEvent event) {
        Seen s = event == null ? null : seen.get(event);
        return s == null ? OwnStreamRoundLaw.PEEK_NONE : s.verdict;
    }

    /** The cue the peek armed for {@code event} (identity) while the peek's memory holds it: until a walk no longer
     *  meets the event or the table is cleared, and for a cue that answered true until its event drains or the
     *  round resets; null = never armed, or forgotten. */
    Cue cueFor(ClientGameplayEdgeEvent event) {
        Seen s = event == null ? null : seen.get(event);
        return s == null ? null : s.cue;
    }

    /**
     * The native birth's pairing: the cue whose arm answered true THIS frame on {@code weapon}'s mount, handed out
     * once (a second birth of the same answer gets null, so an extra round can never ride one cue).
     */
    Cue takeNativeBirth(WeaponAPI weapon) {
        Entry e = byWeapon == null || weapon == null ? null : byWeapon.get(weapon);
        Cue c = e == null ? null : e.cue;
        if (c == null || c.state != CueState.ANSWERED_TRUE || c.frame != plugin.advFrames || c.birthTaken) {
            return null;
        }
        c.birthTaken = true;
        return c;
    }

    // ==== the wrapper's two calls ====================================================================================

    /**
     * The autofire wrapper's bind, once per frame per gun while the switch is on: marks the gun's wrapper bound and
     * returns its mount ordinal iff the mount is stream-owned AND held this frame
     * ({@link OwnAutofireStreamLaw#autoOwned}: its group autofires and is not the selected one), else -1. A foreign
     * ship costs one identity compare. A fault is counted and binds -1: vanilla autofire is never broken.
     *
     * @return the own ship's mount ordinal {@code >= 0}, or -1 = the wrapper returns the vanilla verdict
     */
    int bindWrapper(ShipAPI ship, WeaponAPI weapon) {
        try {
            if (ship == null || ship != tableBody || ship != plugin.ownShip
                    || mode == ClientWireKnobs.OWN_STREAM_OFF) {
                return -1;
            }
            Entry e = byWeapon.get(weapon);
            if (e == null) {
                return -1;
            }
            if (!e.wrapperBound) {
                e.wrapperBound = true;
                dirty(e);
            }
            WeaponGroupAPI g = e.group;
            if (!e.scope.inScope() || g == null) {
                return -1;
            }
            return OwnAutofireStreamLaw.autoOwned(g.isAutofiring(), g == ship.getSelectedGroupAPI()) ? e.ordinal : -1;
        } catch (Throwable t) {
            fault("bind", t);
            return -1;
        }
    }

    /**
     * What the autofire wrapper returns for a held stream mount, in place of the vanilla verdict {@code v}.
     * <ul>
     * <li>{@code spawn}: always false. The hold stands and every server round is a drawn copy.</li>
     * <li>{@code on}, no armed cue: false = the hold (the engine asks again next frame).</li>
     * <li>{@code on}, an armed cue: the arm is ONE-SHOT. It is spent by this answer whatever the outcome, so the
     * later passes of one frame (a ship whose time multiplier is above 1 is advanced more than once a frame, and
     * each pass asks) read no arm. Then the pre-reads ({@link OwnAutofireStreamLaw#preRead}) and, after them, the
     * kit-clock cooldown gate ({@link OwnAutofireStreamLaw#cooldownRefuses}: more than half of the gun's own
     * interval still to run), all before any side effect: a refusal answers false with NO reset and leaves the cue
     * REFUSED with its token. All passing: the engine's own {@code forceIdle()}, then true. WHY the reset: a
     * cooldown that ends inside the gun's advance fires only on the NEXT call, so without it a cue landing in the
     * last frames of a cooldown would slip. WHY the gate: the reset lets the gun fire inside its own cooldown, and
     * the floor that spaces the cues counts the host's labels, not the kit's time.</li>
     * </ul>
     * Never throws: a fault answers false and is counted. A mount the table no longer holds for this weapon (it
     * moved between the bind and this call) gets {@code v} back, today's path.
     *
     * @param mount the ordinal {@link #bindWrapper} returned this frame, {@code >= 0}
     */
    boolean answer(int mount, WeaponAPI weapon, AutofireAIPlugin delegate, boolean v) {
        Cue c = null;
        try {
            Entry[] es = entries;
            Entry e = es != null && mount >= 0 && mount < es.length ? es[mount] : null;
            if (e == null || e.weapon != weapon || mode == ClientWireKnobs.OWN_STREAM_OFF) {
                return v;
            }
            if (v) {
                e.wantFire = true;
            }
            c = mode == ClientWireKnobs.OWN_STREAM_ON ? e.cue : null;
            if (c == null || c.state != CueState.ARMED) {
                c = null;
                holds++;
                return false;
            }
            ShipAPI ship = tableBody;
            FluxTrackerAPI flux = ship.getFluxTracker();
            boolean usesAmmo = weapon.usesAmmo();
            float bend = OwnAutofireStreamLaw.bendDeg(weapon.getCurrAngle(), c.event.aimFacingDeg());
            float cap = bendCap(weapon, delegate);
            c.bendDeg = bend;
            c.bendCap = cap;
            c.frame = plugin.advFrames;
            String why = OwnAutofireStreamLaw.preRead(weapon.isDisabled(), usesAmmo, usesAmmo ? weapon.getAmmo() : 1,
                    ship.isHoldFire(), ship.isHoldFireOneFrame(), ship.isPhased(),
                    flux == null || flux.isOverloadedOrVenting(), ship.getMaxFlux() - ship.getCurrFlux(),
                    weapon.getFluxCostToFire(), bend, cap);
            if (why != null) {
                refuse(c, why);
                return false;
            }
            boolean firing = weapon.isFiring();
            float cooldownLeft = weapon.getCooldownRemaining();
            if (OwnAutofireStreamLaw.cooldownRefuses(firing, cooldownLeft, weapon.getCooldown())) {
                refuse(c, OwnAutofireStreamLaw.WHY_COOLDOWN); // no reset: the event is drawn as the server's copy
                return false;
            }
            boolean notIdle = firing || cooldownLeft > 0f || weapon.getChargeLevel() > 0f;
            weapon.forceIdle();
            c.forced = notIdle;
            c.state = CueState.ANSWERED_TRUE;
            answeredKept++; // its entry in the peek's memory is kept from here until the event drains
            nativeTrue++;
            if (notIdle) {
                nativeForced++;
            }
            return true;
        } catch (Throwable t) {
            fault("answer", t);
            if (c != null && c.state == CueState.ARMED) {
                c.state = CueState.REFUSED; // spent: a faulting arm is never asked twice
                c.why = OwnAutofireStreamLaw.WHY_THREW;
                c.frame = plugin.advFrames;
            }
            return false;
        }
    }

    private void refuse(Cue c, String why) {
        c.state = CueState.REFUSED;
        c.why = why;
        if (OwnAutofireStreamLaw.WHY_DISABLED.equals(why)) {
            refusedDisabled++;
        } else if (OwnAutofireStreamLaw.WHY_AMMO.equals(why)) {
            refusedAmmo++;
        } else if (OwnAutofireStreamLaw.WHY_AIM.equals(why)) {
            refusedAim++;
        } else if (OwnAutofireStreamLaw.WHY_COOLDOWN.equals(why)) {
            refusedCooldown++;
        } else {
            refusedState++;
        }
    }

    /**
     * The bend cap's engine reads, once per answered cue: the gun's current spread, the collision radius of the
     * vanilla pick (its ship, else its missile; a public stand-in for the private apparent radius the vanilla
     * autofire grades with), the distance from the mount to the vanilla lead point, and the gun's extra AI arc. No
     * pick or no lead point = radius 0.
     */
    private static float bendCap(WeaponAPI weapon, AutofireAIPlugin delegate) {
        float radius = 0f;
        float distance = 1f;
        ShipAPI ship = delegate.getTargetShip();
        MissileAPI missile = ship == null ? delegate.getTargetMissile() : null;
        Vector2f lead = ship == null && missile == null ? null : delegate.getTarget();
        Vector2f at = lead == null ? null : weapon.getLocation();
        if (at != null) {
            radius = ship != null ? ship.getCollisionRadius() : missile.getCollisionRadius();
            float dx = lead.x - at.x;
            float dy = lead.y - at.y;
            distance = (float) Math.sqrt(dx * dx + dy * dy);
        }
        WeaponSpecAPI spec = weapon.getSpec();
        return OwnAutofireStreamLaw.bendCapDeg(weapon.getCurrSpread(), radius, distance,
                spec == null ? 0f : spec.getExtraArcForAI());
    }

    // ==== the peek ===================================================================================================

    /**
     * One frame's peek, before the player-ship controls and the engine advance. Called while the switch is on or
     * {@link #live()}; a fault is counted, never thrown.
     *
     * @param amount this frame's engine dt in seconds ({@code >= 0}; the edge rows and held-silent clocks run on it)
     */
    void peek(float amount) {
        try {
            peekBody(amount);
        } catch (Throwable t) {
            fault("peek", t);
        }
    }

    private void peekBody(float amount) {
        peeks++;
        peekSeq++;
        gen++;
        ServerSnapshotFrame snap = plugin.latestSnapshot;
        long snapTick = snap == null ? OwnAutofireStreamLaw.NO_TICK : snap.simTick();
        lastPeekTick = snapTick;
        int knob = ClientWireKnobs.ownStreamValue();
        // latched BEFORE the flip: an admit writes the switch off, so the peek that sees a re-admit has usually just
        // flipped to off, and the admit edge of a door that was on must still print
        boolean wasOn = mode != ClientWireKnobs.OWN_STREAM_OFF;
        if (knob != mode) {
            flip(knob, snapTick);
        }
        if (onTickOwed && snap != resetSnap) {
            // the first snapshot published since the round reset: the new round's flip to on
            onTickOwed = false;
            resetSnap = null;
            if (mode != ClientWireKnobs.OWN_STREAM_OFF) {
                onTick = snapTick;
            }
        }
        boolean on = mode != ClientWireKnobs.OWN_STREAM_OFF;
        boolean followNow = ClientWireKnobs.autofireFollow();
        if (followNow != follow) {
            follow = followNow; // the arm stamp carries both switches: re-stamp, and say when it moved
            dirtyAll();
            if (on) {
                edge(OwnAutofireStreamLaw.EDGE_KNOB_FLIP, "k=8 to=" + (followNow ? 1 : 0));
            }
        }
        PredictSession session = plugin.session;
        if (session != null) {
            long reAdmits = session.reAdmits();
            if (reAdmits != reAdmitsSeen) {
                // a re-admit: the world advanced across a blackout, so nothing bound or tagged before it is trusted
                reAdmitsSeen = reAdmits;
                clearTable();
                tags.clear();
                // born is NOT cleared here: a native round fired before the blackout still
                // waits for its event, and that event's answered-true verdict stays too. Forgetting the round would
                // let the event, drained after the re-admit, draw a second round (no waiting round, a true verdict,
                // the server's copy spawned inside the age cap). It leaves by its drain, the sweep, the cap, the reset.
                if (wasOn || on) {
                    edge(OwnAutofireStreamLaw.EDGE_ADMIT, null);
                }
            }
        }
        bindTable();
        samplePin();
        clearArms();
        float dt = amount > 0f ? amount : 0f;
        frameDt = dt;
        meters(on, dt);
        if (mode == ClientWireKnobs.OWN_STREAM_ON && tableBody != null && snap != null && session != null) {
            armWalk(snapTick, session.shipId());
        } else {
            dropUnanswered(); // nothing is armed outside on: only an answered-true verdict outlives the frame
        }
    }

    /**
     * The peek's meters (the edge sampler, the edge rows' clock, the arm stamp, the minute
     * door print), each under its own catch. WHY: under the peek's one catch a fault in a meter skipped the arm walk
     * behind it, and a persistent one left every held gun with no native shot for the rest of the match. A fault
     * is counted with its site named; the next meter and the arm walk run regardless.
     */
    private void meters(boolean on, float dt) {
        if (on) {
            try {
                sampleEdges(dt);
            } catch (Throwable t) {
                meterFault("meter-sampleEdges", t);
            }
        }
        try {
            closeEdges(dt);
        } catch (Throwable t) {
            meterFault("meter-closeEdges", t);
        }
        try {
            stamp();
        } catch (Throwable t) {
            meterFault("meter-stamp", t);
        }
        try {
            minuteDoor();
        } catch (Throwable t) {
            meterFault("meter-minuteDoor", t);
        }
    }

    /**
     * The door row once a minute of snapshot labels, only for a minute in
     * which a tag was minted or a hit bracket opened. WHY: the census counters ride the door row; this keeps them
     * in the log while the stream is busy. An idle frame is two long compares and builds nothing; a
     * frame with no label ({@link OwnAutofireStreamLaw#NO_TICK}, the lowest long) never reaches the due label and
     * re-arms nothing. A label BELOW the one the clock was last armed at re-arms
     * the minute AT that label and prints nothing. WHY: a round reset's first peek can still read the dead
     * round's published frame; the clock armed on that label stood a whole round above the new round's labels,
     * so rounds 2+ printed no minute row. The re-arm only moves the due label down, by the label's own dip; a
     * host stepping its labels gains no print rate a forward jump of one span a frame did not already have.
     */
    private void minuteDoor() {
        long tick = lastPeekTick;
        if (tick < doorDue) {
            if (tick < doorArmed && tick != OwnAutofireStreamLaw.NO_TICK) {
                doorArm(tick);
            }
            return;
        }
        doorArm(tick);
        long busy = busySum();
        if (busy != doorBusy) {
            doorBusy = busy;
            if (PilotWatchLog.rowsEnabled()) {
                PilotWatchLog.info(doorRow());
            }
        }
    }

    /** Arms the minute clock at {@code tick}: the next print is due a minute of
     *  labels on. */
    private void doorArm(long tick) {
        long span = 60L * ServerTickRate.ticksPerSecond();
        doorArmed = tick;
        doorDue = tick > Long.MAX_VALUE - span ? Long.MAX_VALUE : tick + span;
    }

    /** Tags minted plus hit brackets opened, every class (cumulative). */
    private long busySum() {
        return tagsMinted + hitBracket.capped + hitBracket.capless + hitBracket.mslLift;
    }

    private void meterFault(String site, Throwable t) {
        meterFaults++;
        fault(site, t);
    }

    /**
     * Every verdict but an answered-true one leaves the peek's memory (a
     * table clear, or a peek outside {@code on}). WHY the exception: a cue that fired the real gun must still be
     * known when the table comes back, or the same queued event is armed and fired a second time. The kept count
     * is re-derived here, so it cannot drift past a clear. Nothing but kept entries = one compare.
     */
    private void dropUnanswered() {
        if (seen.size() == answeredKept) {
            return;
        }
        int kept = 0;
        for (Iterator<Seen> it = seen.values().iterator(); it.hasNext(); ) {
            if (it.next().answered()) {
                kept++;
            } else {
                it.remove();
            }
        }
        answeredKept = kept;
    }

    /** The event's answered-true verdict leaves the peek's memory (its event drained, or the round sweep took its
     *  waiting round). False = it held none. */
    private boolean forgetDrained(ClientGameplayEdgeEvent event) {
        Seen s = seen.get(event);
        if (s != null && s.answered()) {
            seen.remove(event);
            answeredKept--;
            return true;
        }
        return false;
    }

    /** A change of the switch seen at the peek: the table is cleared and re-bound (every wrapper binds again); the
     *  tags are NOT cleared (a tagged round keeps its tag until it dies, whatever the switch reads). */
    private void flip(int knob, long snapTick) {
        int from = mode;
        mode = knob;
        if (from == ClientWireKnobs.OWN_STREAM_OFF) {
            onTick = snapTick;
        } else if (knob == ClientWireKnobs.OWN_STREAM_OFF) {
            offTick = snapTick;
        }
        clearTable();
        edge(OwnAutofireStreamLaw.EDGE_KNOB_FLIP, "k=9 from=" + from + " to=" + knob);
        PilotWatchLog.info(doorRow());
    }

    private void clearArms() {
        Entry[] es = entries;
        if (es == null) {
            return;
        }
        for (int i = 0; i < es.length; i++) {
            es[i].cue = null;
        }
    }

    /**
     * The arm walk, {@code on} only. Under the intake queue's own lock (the lock the drain and the net thread's
     * intake hold) it looks at no more than {@link OwnAutofireStreamLaw#PEEK_WALK_MAX} entries, the held-ahead
     * events first and then the intake queue (the drain's own order), and copies out the references that are own,
     * a weapon discharge, stamped AUTO by the server and due ({@code simTick <= snapTick}: the drain reads the same
     * clock later, so a cue due here is due at this frame's drain; an ahead event is never armed). Outside the
     * lock each copy on a stream-owned mount is judged in that order: the refire floor (once per event, by
     * identity), then for the mount's first accepted event the flip-window question, the age gate, the flux pin,
     * the tag room and the room left in the answered-cue memory. The first to pass all is armed; a mount is armed
     * at most once a frame, and an event whose cue already fired natively never again.
     *
     * <p>THE FLIP-WINDOW QUESTION: an event the pairing ledger would pair with a pending
     * local under the bound the drain passes ({@link OwnStreamRoundLaw#preflipBelow}, asked through
     * {@link FireLaneCoordinator#hasPairableLocal}) is NOT armed ({@link OwnStreamRoundLaw#PEEK_PREFLIP}). WHY: that local
     * is a round the kit fired on its own before the switch came on, and its event was in flight at the flip;
     * armed, the event would fire the real gun again and be consumed as a native round, leaving two rounds for one
     * server discharge. Left alone, the drain pairs the two. If the pair no longer forms at the drain the event is
     * drawn as the server's copy with {@link OwnStreamRoundLaw#WHY_PREFLIP}.
     *
     * @param snapTick the published snapshot's tick at the peek
     * @param ownId    the seat's own hull wire id ({@code > 0} for a hull holder; an observer's 0 matches no event)
     */
    private void armWalk(long snapTick, long ownId) {
        candidates.clear();
        int left;
        synchronized (plugin.edgeEventQueue) {
            left = collect(plugin.pendingAheadEvents, OwnAutofireStreamLaw.PEEK_WALK_MAX, snapTick, ownId);
            left = collect(plugin.edgeEventQueue, left, snapTick, ownId);
        }
        if (left < 0) {
            walkCut++;
        }
        ShipAPI ship = tableBody;
        long preflipBelow = OwnStreamRoundLaw.preflipBelow(onTick);
        // the arms this walk may still make: each can answer true this frame and must then find room to be kept
        int room = OwnStreamRoundLaw.ANSWERED_MAX - answeredKept;
        for (int i = 0, n = candidates.size(); i < n; i++) {
            ClientGameplayEdgeEvent event = candidates.get(i);
            Entry e = ownedEntry(event.mountIndex());
            if (e == null) {
                continue; // not the stream's mount: today's path, untouched
            }
            long tick = event.simTick();
            Seen s = seen.get(event);
            if (s == null) {
                s = new Seen();
                s.floorAccepted = floorFresh(e, tick, ship);
                seen.put(event, s);
            }
            s.gen = gen;
            if (!s.floorAccepted || e.cue != null) {
                s.verdict = s.floorAccepted ? OwnStreamRoundLaw.PEEK_SECOND : OwnStreamRoundLaw.PEEK_FLOOR;
                continue;
            }
            Cue prior = s.cue;
            if (prior != null && prior.state == CueState.ANSWERED_TRUE) {
                continue; // this event already fired the real gun
            }
            if (plugin.fireLanes.hasPairableLocal(tick, event.mountIndex(), preflipBelow)) {
                if (!s.preflipCounted) {
                    s.preflipCounted = true;
                    peekPreflip++;
                }
                s.verdict = OwnStreamRoundLaw.PEEK_PREFLIP;
                continue;
            }
            if (OwnAutofireStreamLaw.peekStale(snapTick, tick)) {
                if (!s.refusalCounted) {
                    s.refusalCounted = true;
                    peekStale++;
                }
                s.verdict = OwnStreamRoundLaw.PEEK_STALE;
                continue;
            }
            if (pinCovers(tick)) {
                if (!s.refusalCounted) {
                    s.refusalCounted = true;
                    pinCovered++;
                }
                s.verdict = OwnStreamRoundLaw.PEEK_PIN;
                continue;
            }
            if (!OwnAutofireStreamLaw.tagRoom(tags.size())) {
                if (!s.refusalCounted) {
                    s.refusalCounted = true;
                    tagFull++;
                }
                s.verdict = OwnStreamRoundLaw.PEEK_TAG;
                continue;
            }
            if (room <= 0) {
                if (!s.refusalCounted) {
                    s.refusalCounted = true;
                    answeredFull++;
                }
                s.verdict = OwnStreamRoundLaw.PEEK_KEPT_FULL; // fail closed: no arm whose true answer could not be kept
                continue;
            }
            room--;
            Cue c = prior != null ? prior : new Cue(event, e.ordinal);
            c.state = CueState.ARMED;
            c.why = null;
            c.forced = false;
            c.frame = -1L;
            s.cue = c;
            s.verdict = OwnStreamRoundLaw.PEEK_ARMED;
            e.cue = c;
            e.notSilent(); // a server round on this mount
            if (prior == null) {
                armed++;
            }
        }
        candidates.clear();
        if (seen.size() == answeredKept) {
            return; // nothing but kept entries
        }
        for (Iterator<Seen> it = seen.values().iterator(); it.hasNext(); ) {
            Seen s = it.next();
            // An un-met entry's event left the queues (drained or cleared) or fell outside the walk. An answered
            // one stays whatever the walk met: the walk is budgeted and reads the seat's current hull, so not
            // meeting an event is no proof that it drained.
            if (s.gen != gen && !s.answered()) {
                it.remove();
            }
        }
    }

    /** One queue's share of the walk. Returns the budget left ({@code >= 0}), or -1 when entries remained past it. */
    private int collect(ArrayDeque<ClientGameplayEdgeEvent> queue, int budget, long snapTick, long ownId) {
        if (budget < 0) {
            return budget;
        }
        for (ClientGameplayEdgeEvent event : queue) {
            if (budget == 0) {
                return -1;
            }
            budget--;
            if (event != null && event.auto() && event.kind() == ClientGameplayEdgeEvent.Kind.WEAPON_DISCHARGE
                    && event.entityId() == ownId && event.simTick() <= snapTick) {
                candidates.add(event);
            }
        }
        return budget;
    }

    private Entry ownedEntry(int mount) {
        Entry[] es = entries;
        if (es == null || mount < 0 || mount >= es.length || tableBody == null || tableBody != plugin.ownShip) {
            return null;
        }
        Entry e = es[mount];
        return e.wrapperBound && e.scope.inScope() ? e : null;
    }

    // ==== the refire floor ===========================================================================================

    /**
     * The refire floor's verdict on one own AUTO discharge: false = refused (not armed, not drawn, no flux; counted
     * {@link #floor} once). Decided ONCE per event identity: an event the peek judged replays the peek's verdict,
     * and a repeated ask of the last event replays too. An event on a mount the stream does not own is not the
     * floor's to judge and reads true. A fault refuses (fail closed) and is counted.
     *
     * @param ship the own body the caller is drawing on; a body the table is not bound to reads true
     */
    boolean admitFloor(ClientGameplayEdgeEvent event, ShipAPI ship) {
        try {
            if (event == null) {
                return false;
            }
            Entry e = ship != null && ship == tableBody ? ownedEntry(event.mountIndex()) : null;
            if (e == null) {
                return true;
            }
            Seen s = seen.get(event);
            if (s != null) {
                return s.floorAccepted;
            }
            if (event == lastAskedEvent) {
                return lastAskedAccepted;
            }
            boolean accepted = floorFresh(e, event.simTick(), ship);
            lastAskedEvent = event;
            lastAskedAccepted = accepted;
            return accepted;
        } catch (Throwable t) {
            fault("floor", t);
            return false;
        }
    }

    /** A first judgment: counts a refusal, records an acceptance. A fault in the gun's reads refuses. */
    private boolean floorFresh(Entry e, long evTick, ShipAPI ship) {
        int floorTicks;
        try {
            floorTicks = floorTicksOf(e, ship);
        } catch (Throwable t) {
            fault("floorTicks", t);
            floor++;
            return false;
        }
        if (OwnAutofireStreamLaw.floorRefuses(evTick, e.lastAcceptedTick, floorTicks)) {
            floor++;
            return false;
        }
        e.lastAcceptedTick = evTick;
        return true;
    }

    /** The mount's floor now: the gun's refire delay, its type's rate-of-fire multiplier, the ship's time
     *  multiplier and the server tick rate, read live (a stat mod moves the floor with the gun). */
    private static int floorTicksOf(Entry e, ShipAPI ship) {
        MutableShipStatsAPI stats = ship.getMutableStats();
        return OwnAutofireStreamLaw.floorTicks(e.weapon.getCooldown(), rofMultOf(e, stats),
                stats.getTimeMult().getModifiedValue(), ServerTickRate.ticksPerSecond());
    }

    /** The rate-of-fire multiplier of the mount's weapon type (1 for a type with none). */
    private static float rofMultOf(Entry e, MutableShipStatsAPI stats) {
        WeaponAPI.WeaponType type = e.weapon.getType();
        if (type == WeaponAPI.WeaponType.BALLISTIC) {
            return stats.getBallisticRoFMult().getModifiedValue();
        } else if (type == WeaponAPI.WeaponType.ENERGY) {
            return stats.getEnergyRoFMult().getModifiedValue();
        } else if (type == WeaponAPI.WeaponType.MISSILE) {
            return stats.getMissileRoFMult().getModifiedValue();
        }
        return 1f;
    }

    /**
     * The mount's held-silent limit, read ONCE a silent spell (at the flat second, never per frame): the law's
     * second plus the gun's own interval, from the floor's three reads; a faulting read = the flat second.
     * WHY: the flat second reported every healthy gun slower than 1 s once a cycle.
     */
    private float silentLimitOf(Entry e, ShipAPI ship) {
        if (e.silentLimitSec <= 0f) {
            float interval = 0f;
            try {
                MutableShipStatsAPI stats = ship.getMutableStats();
                interval = OwnAutofireStreamLaw.intervalSec(e.weapon.getCooldown(), rofMultOf(e, stats),
                        stats.getTimeMult().getModifiedValue());
            } catch (Throwable t) {
                fault("silentLimit", t);
            }
            e.silentLimitSec = OwnAutofireStreamLaw.heldSilentLimitSec(interval);
        }
        return e.silentLimitSec;
    }

    // ==== the flux pin ===============================================================================================

    /**
     * Notes an own-flux pin written since the last sample: the pin counter moved, so a pin (an absolute write of
     * the server's flux) landed at the plugin's last applied snapshot label. Called at each peek; the draw side
     * calls it at each drain.
     */
    void samplePin() {
        long count = plugin.ownFluxPinFrames();
        if (count != pinFramesSeen) {
            pinFramesSeen = count;
            lastPinTick = plugin.lastSnapshotSimTick;
        }
    }

    /** Whether the last pin already holds a round at {@code evTick} ({@link OwnAutofireStreamLaw#pinCovers}): such
     *  a cue is not armed, since the engine's deduct would count its cost a second time. */
    boolean pinCovers(long evTick) {
        return OwnAutofireStreamLaw.pinCovers(lastPinTick, evTick);
    }

    // ==== the tag map ================================================================================================

    /**
     * Tags one round of the stream. Null = not tagged: a null round, or the map is at
     * {@link OwnAutofireStreamLaw#MAX_TAGS} (counted {@link #tagFull}). A round already tagged keeps its first tag
     * (counted {@link #tagDup}).
     *
     * @param mount the own ship's mount ordinal
     */
    Tag mintTag(Object round, long evTick, int mount) {
        if (round == null) {
            return null;
        }
        Tag t = tags.get(round);
        if (t != null) {
            tagDup++;
            return t;
        }
        if (!OwnAutofireStreamLaw.tagRoom(tags.size())) {
            tagFull++;
            return null;
        }
        t = new Tag(evTick, mount);
        tags.put(round, t);
        tagsMinted++;
        return t;
    }

    /** The round's tag by IDENTITY, or null = not a round of the stream (or its tag was pruned with the round). */
    Tag tagOf(Object round) {
        return round == null ? null : tags.get(round);
    }

    /** The damage seam's idle test: one field read and one size test. */
    boolean tagsEmpty() {
        return tags.isEmpty();
    }

    /** Whether any round is tagged now: the damage seam's idle test read the other way (one field read and one
     *  size test). False = no hit this frame can be a stream round's. */
    boolean hasTags() {
        return !tags.isEmpty();
    }

    /**
     * Drops the tag of every round the engine no longer holds, on the projectile-set sweep's cadence and with its
     * keep rule: in play, or still listed by {@code getProjectiles()} (a pending-removal round the scan still sees
     * must keep its tag). The listed set is built only when a key is out of play. A fault is counted, never thrown.
     *
     * <p>THE WAITING ROUNDS AND THE KEPT VERDICTS leave here too, on the same cadence, keep
     * rule and listed set. WHY: an event that never drains would hold its native round and its answered-true
     * verdict until the round reset, and a full verdict memory arms nothing. A waiting round goes when the engine
     * no longer holds it by the keep rule AND its event is past the age cap at the last peek label
     * ({@link OwnStreamRoundLaw#sweepAged}); its event's kept verdict goes with it. A kept verdict with no waiting round
     * goes by the age test alone ({@link #sweepKept}). WHY the age test: the peek never arms an event that old and
     * the draw refuses it, so the event of a removed entry, should it still drain at that label or a later one,
     * draws nothing. No tag, nothing waiting and nothing kept = three tests.
     */
    void sweepGone(CombatEngineAPI engine) {
        if (engine == null || (tags.isEmpty() && bornCount == 0 && answeredKept == 0)) {
            return;
        }
        try {
            Set<Object> listed = null;
            for (Iterator<Object> it = tags.keySet().iterator(); it.hasNext(); ) {
                Object round = it.next();
                if (round instanceof CombatEntityAPI && engine.isEntityInPlay((CombatEntityAPI) round)) {
                    continue;
                }
                if (listed == null) {
                    listed = listedRounds(engine);
                }
                if (!listed.contains(round)) {
                    it.remove();
                    tagsPruned++;
                }
            }
            for (int i = bornCount - 1; i >= 0; i--) {
                Born b = born[i];
                if (!OwnStreamRoundLaw.sweepAged(lastPeekTick, b.event.simTick())
                        || (b.round != null && engine.isEntityInPlay(b.round))) {
                    continue; // its event can still be drawn, or the engine holds the round
                }
                if (listed == null) {
                    listed = listedRounds(engine);
                }
                if (listed.contains(b.round)) {
                    continue;
                }
                System.arraycopy(born, i + 1, born, i, --bornCount - i);
                born[bornCount] = null;
                bornSwept++;
                if (forgetDrained(b.event)) {
                    keptSwept++;
                }
            }
            if (answeredKept != 0) {
                sweepKept();
            }
        } catch (Throwable t) {
            fault("sweep", t);
        }
    }

    /** Every round {@code getProjectiles()} lists now, by identity (the keep rule's second half). */
    private static Set<Object> listedRounds(CombatEngineAPI engine) {
        Set<Object> listed = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        listed.addAll(engine.getProjectiles());
        return listed;
    }

    /**
     * The round sweep's pass over the kept answered-true verdicts: one whose event is past
     * the age cap at the last peek label and has no native round waiting leaves. A verdict whose round still
     * waits stays with it (the waiting round's own test decides for both).
     */
    private void sweepKept() {
        for (Iterator<Map.Entry<ClientGameplayEdgeEvent, Seen>> it = seen.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<ClientGameplayEdgeEvent, Seen> kept = it.next();
            if (kept.getValue().answered() && OwnStreamRoundLaw.sweepAged(lastPeekTick, kept.getKey().simTick())
                    && !waits(kept.getKey())) {
                it.remove();
                answeredKept--;
                keptSwept++;
            }
        }
    }

    /** Whether a native round of {@code event} waits for its drain. */
    private boolean waits(ClientGameplayEdgeEvent event) {
        for (int i = 0; i < bornCount; i++) {
            if (born[i].event == event) {
                return true;
            }
        }
        return false;
    }

    // ==== the mount table ============================================================================================

    /** Binds the table to the own body by IDENTITY: one compare a frame; a new body (first join, respawn, a
     *  re-point) or a cleared table rebuilds it. */
    private void bindTable() {
        ShipAPI own = plugin.ownShip;
        if (own == tableBody) {
            return;
        }
        if (own != null) {
            if (lastBody != null && lastBody != own && mode != ClientWireKnobs.OWN_STREAM_OFF) {
                edge(OwnAutofireStreamLaw.EDGE_RESPAWN, null);
            }
            lastBody = own;
        }
        clearTable();
        if (own != null) {
            build(own);
        }
    }

    private void clearTable() {
        tableBody = null;
        entries = null;
        byWeapon = null;
        groups = null;
        groupAuto = null;
        baselined = false;
        stampOwed = false;
        selectedSeen = null;
        dropUnanswered();
        lastAskedEvent = null;
        offScope = null;
        offScopeBody = null;
    }

    private void build(ShipAPI own) {
        tableBuilds++;
        Entry[] es = new Entry[0];
        IdentityHashMap<WeaponAPI, Entry> map = new IdentityHashMap<WeaponAPI, Entry>();
        WeaponGroupAPI[] gs = new WeaponGroupAPI[0];
        try {
            List<WeaponGroupAPI> groupList = own.getWeaponGroupsCopy();
            if (groupList != null) {
                gs = groupList.toArray(new WeaponGroupAPI[0]);
            }
            List<WeaponAPI> all = own.getAllWeapons();
            int n = all == null ? 0 : all.size();
            Entry[] fresh = new Entry[n];
            for (int i = 0; i < n; i++) {
                WeaponAPI w = all.get(i);
                Entry e = new Entry(w, i);
                if (w != null) {
                    readEntry(e, own, gs);
                    map.put(w, e);
                }
                fresh[i] = e;
            }
            es = fresh;
        } catch (Throwable t) {
            fault("build", t); // bound but empty: nothing is stream-owned on this body until the next build
            map.clear();
        }
        entries = es;
        byWeapon = map;
        groups = gs;
        groupAuto = new boolean[gs.length];
        tableBody = own;
        builtAtPeek = peekSeq;
        stampOwed = es.length > 0;
    }

    /** One weapon's scope, group and stamp facts. A fault leaves the weapon out of scope (counted). */
    private void readEntry(Entry e, ShipAPI own, WeaponGroupAPI[] gs) {
        WeaponAPI w = e.weapon;
        try {
            e.weaponId = token(w.getId());
            WeaponSlotAPI slot = w.getSlot();
            e.slotId = token(slot == null ? null : slot.getId());
            e.usesAmmo = w.usesAmmo();
            e.disabledSeen = w.isDisabled();
            WeaponGroupAPI g = own.getWeaponGroupFor(w);
            e.group = g;
            for (int i = 0; g != null && i < gs.length; i++) {
                if (gs[i] == g) {
                    e.groupIndex = i;
                    break;
                }
            }
            WeaponSpecAPI spec = w.getSpec();
            Object shot = spec == null ? null : spec.getProjectileSpec();
            if (!(spec instanceof ProjectileWeaponSpecAPI) || !(shot instanceof ProjectileSpecAPI)) {
                e.scope = OwnAutofireStreamLaw.Scope.NOT_A_GUN;
                return;
            }
            ProjectileSpecAPI proj = (ProjectileSpecAPI) shot;
            ProjectileSpawnType spawn = proj.getSpawnType();
            CollisionClass collision = proj.getCollisionClass();
            // the original onFire plugin, if any: a table read and a name test, nothing constructed
            boolean onFire = OwnAutofireStreamLaw.hasOnFire(ClientFireBirthSink.wrapsOriginal(proj),
                    proj.getOnFireClassName(), ClientOnFireAttachSweep.EMITTER);
            e.scope = OwnAutofireStreamLaw.scope(spec.getChargeTime(), spec.getBurstSize(),
                    w.getDerivedStats().getEmpPerShot(), ((ProjectileWeaponSpecAPI) spec).getBarrelModeString(),
                    spawn == null ? null : spawn.name(), collision == null ? null : collision.name(),
                    !OwnAutofireStreamLaw.blank(spec.getEveryFrameClassName()),
                    !OwnAutofireStreamLaw.blank(proj.getOnHitClassName()), onFire, proj.getBehaviorSpec() != null);
        } catch (Throwable t) {
            e.scope = OwnAutofireStreamLaw.Scope.UNREAD;
            fault("scope", t);
        }
    }

    // ==== the arm stamp ==============================================================================================

    private void dirty(Entry e) {
        e.stampDirty = true;
        stampOwed = true;
    }

    private void dirtyAll() {
        Entry[] es = entries;
        if (es == null) {
            return;
        }
        for (int i = 0; i < es.length; i++) {
            dirty(es[i]);
        }
    }

    /**
     * The arm stamp: one row per mount at the first peek AFTER a table build (the wrappers bind inside the engine
     * advance between the two), and again for a mount whose wrapper bound later, that was reported held silent, or
     * when the follow switch moved. Each row carries both switches and every scope clause's value.
     */
    private void stamp() {
        Entry[] es = entries;
        if (!stampOwed || es == null || peekSeq == builtAtPeek) {
            return;
        }
        stampOwed = false;
        for (int i = 0; i < es.length; i++) {
            Entry e = es[i];
            if (e.stampDirty) {
                e.stampDirty = false;
                PilotWatchLog.info(stampRow(e));
            }
        }
    }

    private String stampRow(Entry e) {
        OwnAutofireStreamLaw.Scope s = e.scope;
        StringBuilder b = new StringBuilder(320);
        b.append("own-stream arm k9=").append(mode).append(" k8=").append(follow ? 1 : 0)
                .append(" m=").append(e.ordinal).append(" slot=").append(e.slotId)
                .append(" weapon=").append(e.weaponId).append(" group=").append(e.groupIndex)
                .append(" scope=").append(s.inScope() ? 1 : 0).append(" fail=").append(s.failTokens());
        if (s.projectileGun) {
            int floorTicks;
            try {
                floorTicks = floorTicksOf(e, tableBody);
            } catch (Throwable t) {
                fault("stamp", t);
                floorTicks = -1;
            }
            b.append(" charge=").append(s.chargeTime).append(" burst=").append(s.burstSize)
                    .append(" emp=").append(s.empPerShot).append(" barrel=").append(token(s.barrelMode))
                    .append(" spawn=").append(token(s.spawnType)).append(" coll=").append(token(s.collisionClass))
                    .append(" everyFrame=").append(s.everyFrame ? 1 : 0).append(" onHit=").append(s.onHit ? 1 : 0)
                    .append(" onFire=").append(s.onFire ? 1 : 0).append(" fuse=").append(s.fuse ? 1 : 0)
                    .append(" usesAmmo=").append(e.usesAmmo ? 1 : 0).append(" anim=na")
                    .append(" ageCap=").append(OwnAutofireStreamLaw.AGE_CAP_LABELS)
                    .append(" floorTicks=").append(floorTicks);
        }
        b.append(" wrapper=").append(e.wrapperBound ? "bound" : "unwrapped")
                .append(" silentHeld=").append(e.silentHeld ? 1 : 0);
        return b.toString();
    }

    /** A game-data id as a bounded log token: at most 40 chars of {@code [A-Za-z0-9_.-]}, anything else {@code _};
     *  null or empty = {@code -}. */
    private static String token(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "-";
        }
        int n = Math.min(raw.length(), 40);
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            char ch = raw.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '.' || ch == '-';
            b.append(ok ? ch : '_');
        }
        return b.toString();
    }

    // ==== the edge rows ==============================================================================================

    /**
     * The edge sampler, switch on only: the own ship's state edges a server round stream bends around, each minted
     * as an edge row. The first pass after a table build only takes the baselines. Both directions mint for a
     * group's autofire flag, vent, overload, hold fire and a gun's disable (the row carries the new value);
     * {@code phaseOut} and {@code systemEnd} mint on the falling edge alone. A selection change mints
     * {@code select} when the group now selected autofires (its guns leave the hold) and {@code reselect} when the
     * group left autofires (its guns return to it). Also runs the held-silent clock of each stream-owned mount.
     */
    private void sampleEdges(float dt) {
        ShipAPI ship = tableBody;
        Entry[] es = entries;
        if (ship == null || es == null) {
            return;
        }
        FluxTrackerAPI flux = ship.getFluxTracker();
        boolean vent = flux != null && flux.isVenting();
        boolean overload = flux != null && flux.isOverloaded();
        boolean holdFire = ship.isHoldFire();
        boolean phased = ship.isPhased();
        ShipSystemAPI system = ship.getSystem();
        boolean systemOn = system != null && system.isActive();
        WeaponGroupAPI selected = ship.getSelectedGroupAPI();
        boolean first = !baselined;
        if (!first) {
            if (vent != ventSeen) {
                edge(OwnAutofireStreamLaw.EDGE_VENT, vent ? "v=1" : "v=0");
            }
            if (overload != overloadSeen) {
                edge(OwnAutofireStreamLaw.EDGE_OVERLOAD, overload ? "v=1" : "v=0");
            }
            if (holdFire != holdFireSeen) {
                edge(OwnAutofireStreamLaw.EDGE_HOLD_FIRE, holdFire ? "v=1" : "v=0");
            }
            if (phasedSeen && !phased) {
                edge(OwnAutofireStreamLaw.EDGE_PHASE_OUT, null);
            }
            if (systemSeen && !systemOn) {
                edge(OwnAutofireStreamLaw.EDGE_SYSTEM_END, null);
            }
            if (selected != selectedSeen) {
                if (selected != null && selected.isAutofiring()) {
                    edge(OwnAutofireStreamLaw.EDGE_SELECT, "g=" + groupIndexOf(selected));
                }
                if (selectedSeen != null && selectedSeen.isAutofiring()) {
                    edge(OwnAutofireStreamLaw.EDGE_RESELECT, "g=" + groupIndexOf(selectedSeen));
                }
            }
        }
        ventSeen = vent;
        overloadSeen = overload;
        holdFireSeen = holdFire;
        phasedSeen = phased;
        systemSeen = systemOn;
        selectedSeen = selected;
        WeaponGroupAPI[] gs = groups;
        for (int i = 0; i < gs.length; i++) {
            boolean auto = gs[i] != null && gs[i].isAutofiring();
            if (!first && auto != groupAuto[i]) {
                edge(OwnAutofireStreamLaw.EDGE_TOGGLE, "g=" + i + (auto ? " v=1" : " v=0"));
            }
            groupAuto[i] = auto;
        }
        for (int i = 0; i < es.length; i++) {
            Entry e = es[i];
            if (!e.scope.inScope()) {
                continue;
            }
            boolean disabled = e.weapon.isDisabled();
            if (!first && disabled != e.disabledSeen) {
                edge(OwnAutofireStreamLaw.EDGE_WEAPON_DISABLE, "m=" + e.ordinal + (disabled ? " v=1" : " v=0"));
            }
            e.disabledSeen = disabled;
            if (!e.wantFire) {
                e.notSilent();
                continue;
            }
            // held, and the vanilla verdict said fire in the last engine advance
            e.wantFire = false;
            e.silentSec += dt;
            if (!e.silentReported && e.silentSec >= OwnAutofireStreamLaw.HELD_SILENT_SEC
                    && OwnAutofireStreamLaw.heldSilent(e.silentSec, silentLimitOf(e, ship))) {
                e.silentReported = true;
                heldSilent++;
                if (!e.silentHeld) {
                    e.silentHeld = true;
                    dirty(e);
                }
                edge(OwnAutofireStreamLaw.EDGE_HELD_SILENT, "m=" + e.ordinal);
            }
        }
        baselined = true;
    }

    private int groupIndexOf(WeaponGroupAPI group) {
        WeaponGroupAPI[] gs = groups;
        for (int i = 0; gs != null && i < gs.length; i++) {
            if (gs[i] == group) {
                return i;
            }
        }
        return -1;
    }

    /** Opens one edge row at this frame and label; at {@link OwnAutofireStreamLaw#EDGE_OPEN_MAX} open rows the
     *  oldest prints early ({@code cut=1}). {@code detail} = fixed tokens and numbers only, or null. */
    private void edge(String kind, String detail) {
        if (openEdgeCount == openEdges.length) {
            printEdge(openEdges[0], true);
            System.arraycopy(openEdges, 1, openEdges, 0, --openEdgeCount);
        }
        Edge e = new Edge();
        e.kind = kind;
        e.detail = detail;
        e.frame = plugin.advFrames;
        e.label = lastPeekTick;
        openEdges[openEdgeCount++] = e;
    }

    private void closeEdges(float dt) {
        int kept = 0;
        for (int i = 0; i < openEdgeCount; i++) {
            Edge e = openEdges[i];
            e.ageSec += dt;
            if (e.ageSec >= OwnAutofireStreamLaw.EDGE_AFTER_SEC) {
                printEdge(e, false);
            } else {
                openEdges[kept++] = e;
            }
        }
        for (int i = kept; i < openEdgeCount; i++) {
            openEdges[i] = null;
        }
        openEdgeCount = kept;
    }

    private void flushEdges() {
        for (int i = 0; i < openEdgeCount; i++) {
            printEdge(openEdges[i], true);
            openEdges[i] = null;
        }
        openEdgeCount = 0;
    }

    private void printEdge(Edge e, boolean cut) {
        StringBuilder b = new StringBuilder(224);
        b.append("own-stream edge=").append(e.kind);
        if (e.detail != null) {
            b.append(' ').append(e.detail);
        }
        b.append(" frame=").append(e.frame).append(" label=").append(tick(e.label))
                .append(" first=").append(tick(e.first)).append(" last=").append(tick(e.last))
                .append(" rounds=").append(e.rounds);
        if (cut) {
            b.append(" cut=1");
        }
        b.append(" preflip=").append(preflip).append(" postflip=").append(postflip)
                .append(" native_orphan=").append(nativeOrphan).append(" extraBirth=").append(extraBirth);
        PilotWatchLog.info(b.toString());
    }

    private static String tick(long t) {
        return t == OwnAutofireStreamLaw.NO_TICK ? "-" : Long.toString(t);
    }

    /**
     * One own AUTO discharge off the wire, called by the draw side for each at the drain: every open edge row
     * takes it as a round after its edge (first, last, count), and its mount is not silent.
     */
    void noteWireRound(ClientGameplayEdgeEvent event) {
        if (event == null) {
            return;
        }
        wireRounds++;
        long tick = event.simTick();
        for (int i = 0; i < openEdgeCount; i++) {
            Edge e = openEdges[i];
            if (e.rounds++ == 0) {
                e.first = tick;
            }
            e.last = tick;
        }
        Entry[] es = entries;
        int mount = event.mountIndex();
        if (es != null && mount >= 0 && mount < es.length) {
            es[mount].notSilent();
        }
    }

    /** Whether the door has anything to report: it is live, or a tagged round is still alive. */
    private boolean wasLive() {
        return live() || !tags.isEmpty();
    }

    /**
     * The match's end. Prints the door row once iff the door was live: a
     * match that ends without a switch flip or a round wrap would otherwise never print its counters. Changes no
     * state and never throws (a fault is counted).
     */
    void logDoorAtTeardown() {
        try {
            if (wasLive()) {
                PilotWatchLog.info(doorRow());
            }
        } catch (Throwable t) {
            fault("teardown", t);
        }
    }

    /** The door's cumulative counters as one row of fixed tokens (printed at each switch flip, at each round wrap
     *  and at the match's end); the hit bracket's counters ride its tail ({@link OwnStreamHitBracket#tokens}),
     *  then the hull ledger's window-owner meters ({@link FoeHullReconcileLane#wireAckedWindowTokens}) and its
     *  stream-window run ({@link FoeHullReconcileLane#wireAckedStreamTokens}), then the census reads: cumulative
     *  counts other rows also print, repeated here so this one row grades a match. Expected 0:
     *  the draw side's {@code native_orphan} / {@code extraBirth}, the overflow guard's
     *  {@code rog_own_arm}, and {@code killed} = replica ships the local engine killed before the server did (remote
     *  + foe). Counted: the asteroid lane's {@code local_gone} / {@code remints}.
     *  Last, the age write's ray meters: {@code ray_unaged} = late rays left unaged ({@link #rayUnstretchedCount}),
     *  {@code ray_steps} = the own engine steps the late rays took ({@link #rayStepCount}), {@code ray_age_clamp} =
     *  age writes clamped at their kind's cap ({@link #ageClampCount}: a ballistic round over its cap, a ray only when
     *  it took every label written). None is ever negative. */
    String doorRow() {
        return "own-stream door k9=" + mode + " peeks=" + peeks + " builds=" + tableBuilds + " armed=" + armed
                + " native=" + nativeTrue + " forced=" + nativeForced + " disabled=" + refusedDisabled
                + " ammo=" + refusedAmmo + " refused=" + refusedState + " aim=" + refusedAim + " hold=" + holds
                + " floor=" + floor + " peekStale=" + peekStale + " pin=" + pinCovered + " tagFull=" + tagFull
                + " tagDup=" + tagDup + " walkCut=" + walkCut + " tags=" + tags.size() + " minted=" + tagsMinted
                + " pruned=" + tagsPruned + " wireRounds=" + wireRounds + " held_silent=" + heldSilent
                + " cooldown=" + refusedCooldown + " peekPreflip=" + peekPreflip + " kept=" + answeredKept
                + " keptFull=" + answeredFull + " meterFaults=" + meterFaults + " faults=" + faults
                + hitBracket.tokens() + plugin.hullLane.wireAckedWindowTokens()
                + plugin.hullLane.wireAckedStreamTokens()
                + " native_orphan=" + nativeOrphan + " extraBirth=" + extraBirth
                + " rog_own_arm=" + plugin.hullCap.rog.ownArm
                + " killed=" + (plugin.hullCap.localKillPrematureRemote + plugin.hullCap.localKillPrematureFoe)
                + " local_gone=" + plugin.asteroidLane.localGone + " remints=" + plugin.asteroidLane.remints
                + " ray_unaged=" + rayUnstretched + " ray_steps=" + raySteps + " ray_age_clamp=" + ageClamp;
    }

    // ==== the round: each server discharge drawn once ================================================================

    private static final WeaponGroupAPI[] NO_GROUPS = new WeaponGroupAPI[0];

    /** One native round born on a cue, kept until its event drains (the cue's facts are copied: the door's memory
     *  of a cue may be cleared before the event arrives). */
    private static final class Born {
        final ClientGameplayEdgeEvent event;
        final DamagingProjectileAPI round;
        final Tag tag;
        final float gapU;
        final boolean forced;
        final float bendDeg;
        final float bendCap;

        Born(Cue cue, DamagingProjectileAPI round, Tag tag, float gapU) {
            this.event = cue.event;
            this.round = round;
            this.tag = tag;
            this.gapU = gapU;
            this.forced = cue.forced;
            this.bendDeg = cue.bendDeg;
            this.bendCap = cue.bendCap;
        }
    }

    /**
     * Native rounds whose event has not drained yet, oldest first; at most {@link OwnStreamRoundLaw#BORN_MAX}.
     *
     * <p>WHO REMOVES ONE: the drain of its event, in every mode
     * ({@link #takeBorn}); the round reset, all of them at once ({@link #clearBorn}); and the round sweep
     * ({@link #sweepGone}) once the engine no longer holds its round AND its event is past the age cap at the
     * last peek label, its event's kept answered-true verdict leaving with it. A RE-ADMIT REMOVES NONE: the round
     * was fired before the blackout and its event can still drain after it; with the entry gone that drain would
     * find a true verdict and no round, and draw the server's copy beside the round already flying (the round's
     * tag does leave the tag table at a re-admit: the entry keeps its own reference). AT THE CAP the oldest is
     * evicted and counted ({@link #bornEvicted}). THE DRAIN OF A REMOVED ENTRY'S EVENT finds no round here. Swept:
     * its event was past the age cap at the sweep's peek label, so with the switch on a drain at that label or a
     * later one draws nothing ({@code skip=stale}, or {@code skip=floor}). Evicted: its verdict still answers
     * true, so with the switch on the gun left idle reads {@code skip=orphan}, and a gun still idle draws the
     * server's copy while the event is inside the age cap. With the switch off the event is the pairing ledger's
     * in both cases.
     */
    private final Born[] born = new Born[OwnStreamRoundLaw.BORN_MAX];
    private int bornCount;
    /** The plugin frame ordinal of the last drain pass this class sampled the flux pin in. */
    private long drainFrame = -1L;
    /** This frame's engine dt at the peek, seconds ({@code >= 0}); the round row prints its inverse. */
    private float frameDt;
    /** Set once the event in hand is the stream's: a fault after that point still reads "taken". */
    private boolean taken;
    /** Set once a round of the event in hand exists (its native round, a paired local, a drawn copy): a fault
     *  before that point, on a taken event, is a lost round and owes the {@code skip=threw} row. */
    private boolean roundExists;
    private boolean rowsOn;
    /** The switch-off scope cache ({@link #inScope}): 0 = unread, 1 = in scope, 2 = out; bound to one body. */
    private byte[] offScope;
    private ShipAPI offScopeBody;
    private final StringBuilder rowBuf = new StringBuilder(256);
    /** The round row's own budget. A field, not a constant, so a test can hand in its own clock. */
    OwnStreamRoundRowBudget roundBudget = new OwnStreamRoundRowBudget(System::nanoTime,
            OwnAutofireStreamLaw.ROUND_ROW_BUDGET_CHARS_PER_SEC, OwnAutofireStreamLaw.ROUND_ROW_BUCKET_DEPTH_CHARS);
    /** The last age write's two flags, for the row of the round it moved; long is never set (the write poses no
     *  ray end) and stays for the row's {@code long=} field. */
    private boolean wroteLong;
    private boolean wroteClamp;

    // ---- the round's counters (cumulative; one getter each) ---------------------------------------------------------
    private long natives;
    private long spawns;
    private long spawnSkips;
    private long stale;
    private long longRays;
    private long ageClamp;
    private long rayUnstretched;
    private long raySteps;
    private long fluxAdded;
    private long fluxSkipped;
    private long fluxRefused;
    private long fluxNativeDup;
    private long bornEvicted;
    private long bornSwept;
    private long keptSwept;
    private long drainThrew;

    /** Flip-window pairs: a round the kit fired on its own before the switch came on, paired with its event. */
    long preflipCount() {
        return preflip;
    }

    /** Own autofire events older than the last flip to off, met with the switch off. */
    long postflipCount() {
        return postflip;
    }

    /** Second rounds born on one true answer (must read 0). */
    long extraBirthCount() {
        return extraBirth;
    }

    /** True answers whose gun left idle with no round recorded (must read 0). */
    long nativeOrphanCount() {
        return nativeOrphan;
    }

    /** Native rounds whose event drained and took the age write. */
    long nativeCount() {
        return natives;
    }

    /** Server copies spawned. */
    long spawnCount() {
        return spawns;
    }

    /** Spawns the presenter returned nothing for (its token rode the row). */
    long spawnSkipCount() {
        return spawnSkips;
    }

    /** Wire rounds past the age cap: not drawn. */
    long staleCount() {
        return stale;
    }

    /** Rays the age write left longer than their spec's pulse length: always 0, the write poses no ray end. */
    long longCount() {
        return longRays;
    }

    /** Age writes clamped at the cap of their kind. */
    long ageClampCount() {
        return ageClamp;
    }

    /** Late rays left unaged: no reach of the engine's ray, no usable weapon range, a ray already fading or dealt,
     *  or an age that threw before its first step. */
    long rayUnstretchedCount() {
        return rayUnstretched;
    }

    /** The own engine steps the late rays took, summed: the labels their age writes booked ({@code >= 0}). */
    long rayStepCount() {
        return raySteps;
    }

    /** Events the refire floor refused, each once. */
    long floorCount() {
        return floor;
    }

    /** Armed cues the kit-clock cooldown gate refused (no reset ran; each event was drawn as the server's copy). */
    long cooldownRefusedCount() {
        return refusedCooldown;
    }

    /** Events the arm walk left un-armed for the flip-window pair, each once. */
    long peekPreflipCount() {
        return peekPreflip;
    }

    /** The answered-true cues the peek's memory keeps now, {@code 0..OwnStreamRoundLaw.ANSWERED_MAX}. */
    int answeredKeptCount() {
        return answeredKept;
    }

    /** Events not armed because the answered-cue memory was full, each once. */
    long answeredFullCount() {
        return answeredFull;
    }

    /** Faults inside the peek's meters (each also counted as a fault). */
    long meterFaultCount() {
        return meterFaults;
    }

    long fluxAddedCount() {
        return fluxAdded;
    }

    long fluxSkippedCount() {
        return fluxSkipped;
    }

    long fluxRefusedCount() {
        return fluxRefused;
    }

    /** Native rounds whose event sat at or below the last flux pin (must read 0). */
    long fluxNativeDupCount() {
        return fluxNativeDup;
    }

    long tagsMintedCount() {
        return tagsMinted;
    }

    /** Round rows the row budget refused. */
    long roundRowsDroppedCount() {
        return roundBudget.dropped();
    }

    /** Native rounds dropped from the waiting list at its cap before their event drained (must read 0). */
    long bornEvictedCount() {
        return bornEvicted;
    }

    /** Native rounds waiting for their event now, {@code 0..OwnStreamRoundLaw.BORN_MAX}. */
    int bornWaitingCount() {
        return bornCount;
    }

    /** Waiting native rounds the round sweep removed: out of play, their event past the age cap. */
    long bornSweptCount() {
        return bornSwept;
    }

    /** Kept answered-true verdicts the round sweep removed, with their waiting round or alone. */
    long keptSweptCount() {
        return keptSwept;
    }

    /** Taken events a fault consumed before any round of theirs existed (each owed one {@code skip=threw} row). */
    long drainThrewCount() {
        return drainThrew;
    }

    // ---- the birth ----------------------------------------------------------------------------------------------------

    /**
     * The birth sink's question for one own round the engine just fired, asked BEFORE the
     * pairing ledger is searched: is this the round of a server cue? Yes iff the round's gun answered true to an
     * armed cue this frame and no earlier round took that answer ({@link #takeNativeBirth}). Then the round IS
     * that server discharge: it is tagged here (draw label = the event's tick until the age write), its distance
     * to the wire muzzle is read now, before any rebase moves it, and it waits for its event to drain. A second
     * round on one answer takes no cue (counted {@link #extraBirthCount()}) and stays on the local path. Never
     * throws; with the switch not {@code on} it is two field tests.
     *
     * @param anchorX the round's sighting position, world su
     * @param anchorY the round's sighting position, world su
     * @return the cue's event (pair with it by identity), or null = not a cue's round: the ledger path, unchanged
     */
    ClientGameplayEdgeEvent takeNativeRound(DamagingProjectileAPI proj, float anchorX, float anchorY) {
        IdentityHashMap<WeaponAPI, Entry> map = byWeapon;
        if (map == null || mode != ClientWireKnobs.OWN_STREAM_ON || proj == null) {
            return null;
        }
        try {
            WeaponAPI weapon = proj.getWeapon();
            Cue c = takeNativeBirth(weapon);
            if (c == null) {
                Entry e = weapon == null ? null : map.get(weapon);
                Cue held = e == null ? null : e.cue;
                if (held != null && held.birthTaken && held.state == CueState.ANSWERED_TRUE
                        && held.frame == plugin.advFrames) {
                    extraBirth++;
                }
                return null;
            }
            ClientGameplayEdgeEvent event = c.event;
            float gapU = OwnStreamRoundLaw.muzzleGapU(anchorX, anchorY, event.muzzleX(), event.muzzleY(),
                    event.muzzleUsable());
            Tag tag = mintTag(proj, event.simTick(), c.mount);
            if (tag != null) {
                tag.drawElapsed = proj.getElapsed();
                plugin.dmgWitness.tagOwnStream(proj); // the birth sink recorded the discharge before this mint
            }
            addBorn(new Born(c, proj, tag, gapU));
            return event;
        } catch (Throwable t) {
            fault("birth", t);
            return null;
        }
    }

    private void addBorn(Born b) {
        if (bornCount == born.length) {
            System.arraycopy(born, 1, born, 0, --bornCount); // the oldest goes: its event never drained
            bornEvicted++;
        }
        born[bornCount++] = b;
    }

    private Born takeBorn(ClientGameplayEdgeEvent event) {
        for (int i = 0; i < bornCount; i++) {
            Born b = born[i];
            if (b.event == event) {
                System.arraycopy(born, i + 1, born, i, --bornCount - i);
                born[bornCount] = null;
                return b;
            }
        }
        return null;
    }

    private void clearBorn() {
        for (int i = 0; i < bornCount; i++) {
            born[i] = null;
        }
        bornCount = 0;
    }

    // ---- the drain ----------------------------------------------------------------------------------------------------

    /**
     * The event drain's offer of one OWN weapon discharge. True = the stream TOOK it: the
     * caller must not hand it to the pairing ledger (so it can never expire into an adopted second round). False =
     * not the stream's: the ledger path, unchanged.
     * <ul>
     * <li>Not stamped autofire by the server: false after one bit test.</li>
     * <li>A round the kit's gun already fired on this event's cue: the age write on that round, taken, whatever
     * the switch reads now (a round already born is never drawn a second time).</li>
     * <li>Switch off (the mode the peek latched, the one this frame's guns were answered under): false. Counted
     * {@link #postflipCount()} when the event is older than the last flip to off; one {@code src=local} row for a
     * mount in scope while rows can land at all.</li>
     * <li>Switch on, mount not stream-owned: false, with a {@code skip=scope} or {@code skip=unwrapped} row.</li>
     * <li>Switch on, stream-owned: TAKEN. The refire floor first (refused = no draw, no flux). Then a true answer
     * whose round never came: the gun left idle = an orphan (no spawn: a round exists somewhere; it is paired
     * with any pending local of the mount), still idle = spawn. Then the flip window: a pending local recorded at
     * or below the label of the flip to on ({@link OwnStreamRoundLaw#preflipBelow}) pairs as the ledger would. Else the
     * spawn ({@link #spawn}).</li>
     * </ul>
     * In every mode, on the way out, the drained event's answered-true verdict leaves the peek's memory.
     * Never throws: a fault is counted and answers "taken" iff the event had already become the stream's; a taken
     * event the fault left with no round of its own writes one {@code skip=threw} row ({@link #threwRow}).
     *
     * @param snapshotTick the drain's applied snapshot label (signed; the round's age is measured against it)
     */
    boolean offerOwnDischarge(ClientGameplayEdgeEvent event, long snapshotTick) {
        if (event == null || !event.auto()) {
            return false;
        }
        taken = false;
        roundExists = false;
        try {
            return drain(event, snapshotTick);
        } catch (Throwable t) {
            fault("drain", t);
            if (OwnStreamRoundLaw.threwRowOwed(taken, roundExists)) {
                threwRow(event, snapshotTick);
            }
            return taken;
        } finally {
            if (answeredKept != 0) {
                forgetDrained(event); // in every mode: a drained event can never be armed again
            }
        }
    }

    /**
     * The row of a taken event a fault consumed before any round of it existed: one
     * {@code skip=threw}, so every taken event still leaves a row, at the age the drain measured it. WHY its own
     * try: the offer never throws, and a fault in the row itself is one more counted fault.
     *
     * @param snapshotTick the drain's applied snapshot label (signed)
     */
    private void threwRow(ClientGameplayEdgeEvent event, long snapshotTick) {
        drainThrew++;
        try {
            skipRow(OwnStreamRoundLaw.SKIP_THREW, event, OwnAutofireStreamLaw.ageLabels(snapshotTick, event.simTick()), null,
                    null, null);
        } catch (Throwable t) {
            fault("threwRow", t);
        }
    }

    private boolean drain(ClientGameplayEdgeEvent event, long snapshotTick) {
        long evTick = event.simTick();
        int mount = event.mountIndex();
        boolean off = mode == ClientWireKnobs.OWN_STREAM_OFF;
        if (!off || openEdgeCount > 0) {
            noteWireRound(event); // every own autofire round, drawn or not: the edge rows and the silent clock
        }
        long age = OwnAutofireStreamLaw.ageLabels(snapshotTick, evTick);
        if (!off || bornCount != 0) {
            if (drainFrame != plugin.advFrames) {
                drainFrame = plugin.advFrames;
                samplePin(); // the head of this frame's drain pass: a pin written since the peek is seen here
            }
            Born b = bornCount == 0 ? null : takeBorn(event);
            if (b != null) {
                taken = true;
                roundExists = true;
                rowsOn = PilotWatchLog.rowsEnabled();
                drawNative(b, evTick, mount, age);
                return true;
            }
        }
        rowsOn = PilotWatchLog.rowsEnabled();
        if (off) {
            if (OwnStreamRoundLaw.postflip(evTick, offTick)) {
                postflip++;
            }
            if (rowsOn && inScope(mount)) {
                emitRound(OwnStreamRoundLaw.localRow(rowBuf, evTick, age, mount, afSnap(mount)));
            }
            return false;
        }
        Entry e = ownedEntry(mount);
        if (e == null) {
            if (rowsOn) {
                skipRow(OwnStreamRoundLaw.unownedSkip(inScope(mount)), event, age, null, null, null);
            }
            return false;
        }
        taken = true;
        ShipAPI own = tableBody;
        if (!admitFloor(event, own)) {
            skipRow(OwnStreamRoundLaw.SKIP_FLOOR, event, age, null, null, null);
            return true;
        }
        Cue c = cueFor(event);
        String why;
        if (c != null && c.state == CueState.ANSWERED_TRUE) {
            if (OwnStreamRoundLaw.leftIdle(e.weapon.isFiring(), e.weapon.getCooldownRemaining())) {
                // the gun fired on the answer but no round was recorded for the cue: never spawn a second one
                nativeOrphan++;
                roundExists = true;
                plugin.fireLanes.matchAuthDischargeTaken(event, Long.MAX_VALUE);
                skipRow(OwnStreamRoundLaw.SKIP_ORPHAN, event, age, c, null, null);
                return true;
            }
            why = OwnStreamRoundLaw.WHY_ENGINE_REFUSED;
        } else {
            why = OwnStreamRoundLaw.spawnWhy(mode == ClientWireKnobs.OWN_STREAM_SPAWN, peekVerdict(event),
                    c == null ? null : c.state, c == null ? null : c.why);
        }
        if (plugin.fireLanes.matchAuthDischargeTaken(event, OwnStreamRoundLaw.preflipBelow(onTick))) {
            preflip++;
            roundExists = true;
            if (rowsOn) {
                emitRound(OwnStreamRoundLaw.roundRow(rowBuf, OwnStreamRoundLaw.SRC_PREFLIP, null, evTick, age, mount, Float.NaN,
                        afSnap(mount), null, -1, Float.NaN, Float.NaN, OwnStreamRoundLaw.fps(frameDt), false, false, null));
            }
            return true;
        }
        spawn(event, e, c, own, snapshotTick, age, why);
        return true;
    }

    /**
     * The server's copy of one taken discharge, drawn in this frame. In order: an arm the engine never asked is
     * spent (it can no longer fire once its event is drawn); the shot's flux is paid, drawn or not
     * ({@link #payFlux}); a round past the age cap is not drawn ({@code stale}); no tag room = not drawn
     * ({@code tag}); then the presenter's own-stream spawn on the local weapon. A drawn round is tagged, joins the
     * presented-own set (the projectile scan skips it), is announced to the damage witness and takes the one age
     * write. The refire floor accepted this event when it judged it, so nothing more is noted there.
     *
     * @param why why no native shot drew this event, a {@link OwnStreamRoundLaw} {@code WHY_*} or a door refusal token
     */
    private void spawn(ClientGameplayEdgeEvent event, Entry e, Cue c, ShipAPI own, long snapshotTick, long age,
            String why) {
        long evTick = event.simTick();
        if (c != null) {
            if (c.state == CueState.ARMED) {
                c.state = CueState.REFUSED;
                c.why = OwnStreamRoundLaw.WHY_UNASKED;
            }
            if (e.cue == c) {
                e.cue = null;
            }
        }
        String flux = payFlux(own, e.weapon, evTick);
        if (OwnAutofireStreamLaw.stale(age)) {
            stale++;
            skipRow(OwnStreamRoundLaw.SKIP_STALE, event, age, c, why, flux);
            return;
        }
        if (!OwnAutofireStreamLaw.tagRoom(tags.size())) {
            tagFull++;
            skipRow(OwnStreamRoundLaw.SKIP_TAG, event, age, c, why, flux);
            return;
        }
        AuthoritativePresenter presenter = plugin.presenter;
        CombatEntityAPI round = presenter == null ? null : presenter.presentOwnStreamDischarge(event, own);
        if (round == null) {
            spawnSkips++;
            String token = presenter == null ? AuthoritativePresenter.STREAM_SKIP_BODY : presenter.ownStreamSkip();
            skipRow(token == null ? AuthoritativePresenter.STREAM_SKIP_NULL : token, event, age, c, why, flux);
            return;
        }
        spawns++;
        roundExists = true;
        Tag tag = mintTag(round, evTick, e.ordinal);
        plugin.fireLanes.presentedOwnProj.add(round);
        DamagingProjectileAPI p = round instanceof DamagingProjectileAPI ? (DamagingProjectileAPI) round : null;
        if (p != null) {
            if (tag != null) {
                tag.drawElapsed = p.getElapsed();
            }
            try {
                plugin.dmgWitness.onOwnDischarge(snapshotTick, p, own);
                // After the record above, so the flag finds the discharge
                if (tag != null) {
                    plugin.dmgWitness.tagOwnStream(p);
                }
            } catch (Throwable t) {
                fault("witness", t);
            }
        }
        ageWrite(round, p, event, age, tag, false);
        if (rowsOn) {
            emitRound(OwnStreamRoundLaw.roundRow(rowBuf, OwnStreamRoundLaw.SRC_SPAWN, null, evTick, age, e.ordinal,
                    presenter.ownStreamMuzzleXcheckU(), afSnap(e.ordinal), why, -1, bendOf(c), bendCapOf(c),
                    OwnStreamRoundLaw.fps(frameDt), wroteLong, wroteClamp, flux));
        }
    }

    /** A native round whose event has drained: the one age write, less the labels the round already flew on its
     *  own, then its row. Its flux was the engine's own deduct at the shot; an event at or below the last flux
     *  pin means the pin already held that cost too ({@code native-dup}, must read 0: the peek refuses to arm
     *  such a cue). */
    private void drawNative(Born b, long evTick, int mount, long age) {
        ageWrite(b.round, b.round, b.event, age, b.tag, true);
        natives++;
        boolean dup = pinCovers(evTick);
        if (dup) {
            fluxNativeDup++;
        }
        if (rowsOn) {
            emitRound(OwnStreamRoundLaw.roundRow(rowBuf, OwnStreamRoundLaw.SRC_NATIVE, null, evTick, age, mount, b.gapU,
                    afSnap(mount), null, b.forced ? 1 : 0, b.bendDeg, b.bendCap, OwnStreamRoundLaw.fps(frameDt), wroteLong,
                    wroteClamp, OwnStreamRoundLaw.nativeFlux(dup)));
        }
    }

    /**
     * The flux of one spawn-path event past the floor, drawn or not: the gun's own cost to fire through the
     * engine's soft add (the branch a real shot takes; it refuses past the ship's capacity and says so).
     * Skipped iff the last flux pin was written at or after the event's tick: the pin is the server's flux,
     * which already holds this shot. A cost that is negative or not finite is never added.
     *
     * @return {@link OwnStreamRoundLaw#FLUX_SKIPPED}, {@link OwnStreamRoundLaw#FLUX_ADDED} or {@link OwnStreamRoundLaw#FLUX_REFUSED}
     */
    private String payFlux(ShipAPI own, WeaponAPI weapon, long evTick) {
        if (pinCovers(evTick)) {
            fluxSkipped++;
            return OwnStreamRoundLaw.FLUX_SKIPPED;
        }
        try {
            FluxTrackerAPI tracker = own.getFluxTracker();
            float cost = weapon.getFluxCostToFire();
            if (tracker != null && OwnStreamRoundLaw.fluxCostUsable(cost) && tracker.increaseFlux(cost, false)) {
                fluxAdded++;
                return OwnStreamRoundLaw.FLUX_ADDED;
            }
        } catch (Throwable t) {
            fault("flux", t);
        }
        fluxRefused++;
        return OwnStreamRoundLaw.FLUX_REFUSED;
    }

    // ---- the one age write ----------------------------------------------------------------------------------------------

    /**
     * THE age write, the only one a stream round ever takes, for both kinds of round: the
     * server fired {@code age} snapshot labels before the drain's label, so the round is placed where it would be
     * by now. Runs after any rebase and before the engine's hit test of the frame.
     * <ul>
     * <li>RAY (a ray-spawned body), aged by the ray's OWN engine step,
     * {@code advance(1 / tps)} once a written label ({@link MovingRayAgeStep#age}). The kit writes neither ray end
     * and no clock: the engine seeds and accrues the ray's range clock, pulls the from end to its own cap, moves the
     * head and ages elapsed; the from end also moves by {@code dt x} the spawn's inherited velocity on every step.
     * The labels booked are the steps taken. A ray that took none (no reach of the engine's ray, no usable weapon
     * range, already fading or dealt) is left unaged and counted.</li>
     * <li>BALLISTIC: {@code loc += vel x written / tps}.</li>
     * </ul>
     * {@code applied = min(age, the cap of the kind)}: {@link OwnAutofireStreamLaw#AGE_CAP_LABELS} for a ray,
     * {@link OwnAutofireStreamLaw#catchUpCapLabels} for a ballistic round. {@code written} = the applied labels less
     * the round's own flight, below. Over the cap, a ballistic round is placed
     * AT the cap and counted clamped; a ray is counted clamped only when it took every written label (a ray cut short
     * by a range stop or a throw is not), and a ray's steps are summed ({@link #rayStepCount}).
     *
     * <p>TWO BOUNDS ON THE MOVE. A NATIVE round has flown on its own since the kit's gun
     * fired it, and its event can drain in a later frame than its birth: the write takes
     * {@code round(getElapsed() x tps)} labels off the applied ones, never below 0
     * ({@link OwnStreamRoundLaw#ageWritten}), so own flight plus the write stays within the cap. A spawned copy is born in
     * the frame of its write and takes the applied labels whole. A RAY's steps end early at either of two range
     * stops, each tested before every step ({@link OwnStreamRoundLaw#ageRay}): the engine's own fade, and the head's
     * travel reaching the round's own weapon range as the kit reads it; no usable range = no step, counted with the
     * other unaged rays. No wire speed or bearing sizes a ray's age.
     *
     * <p>Then the tag: draw label = the event's tick + the labels flown + the labels written, and the round's own
     * elapsed time as read now, after a ray's last step.
     *
     * @param p           the round as a projectile, or null when it is none (then it moves as a ballistic body)
     * @param age         the round's true age in labels, {@code >= 0}
     * @param nativeRound whether the kit's own gun fired the round: its own flight comes off the write
     */
    private void ageWrite(CombatEntityAPI round, DamagingProjectileAPI p, ClientGameplayEdgeEvent event, long age,
            Tag tag, boolean nativeRound) {
        int tps = ServerTickRate.ticksPerSecond();
        boolean ray = p != null && AimRebaseLane.isRaySpawnBody(p);
        long flown = nativeRound && p != null ? OwnStreamRoundLaw.flownLabels(p.getElapsed(), tps) : 0L;
        long written = OwnStreamRoundLaw.ageWritten(age, ray, tps, flown);
        boolean clamped = OwnStreamRoundLaw.ageClamped(age, ray, tps);
        if (written > 0L) {
            boolean moved;
            if (ray) {
                // the steps the ray took are the labels booked; clamped only when it took every label asked
                long asked = written;
                written = MovingRayAgeStep.age(p, asked, tps);
                raySteps += written;
                clamped = clamped && written == asked;
                moved = written > 0L;
                if (!moved) {
                    rayUnstretched++;
                }
            } else {
                moved = OwnStreamRoundLaw.advanceBallistic(round.getLocation(), round.getVelocity(), written, tps);
            }
            if (!moved) {
                written = 0L;
                clamped = false;
            }
        }
        if (clamped) {
            ageClamp++;
        }
        wroteLong = false;
        wroteClamp = clamped;
        if (tag != null) {
            tag.drawLabel = OwnStreamRoundLaw.drawLabelFlown(event.simTick(), flown, written);
            if (p != null) {
                tag.drawElapsed = p.getElapsed();
            }
        }
    }

    // ---- the round row --------------------------------------------------------------------------------------------------

    private int afSnap(int mount) {
        return OwnStreamRoundLaw.afSnap(plugin.fireLanes.serverAfMountMask, mount);
    }

    private static float bendOf(Cue c) {
        return c != null && c.frame >= 0L ? c.bendDeg : Float.NaN;
    }

    private static float bendCapOf(Cue c) {
        return c != null && c.frame >= 0L ? c.bendCap : Float.NaN;
    }

    private void skipRow(String skip, ClientGameplayEdgeEvent event, long age, Cue c, String why, String flux) {
        if (!rowsOn) {
            return;
        }
        int mount = event.mountIndex();
        emitRound(OwnStreamRoundLaw.roundRow(rowBuf, null, skip, event.simTick(), age, mount, Float.NaN, afSnap(mount), why,
                -1, bendOf(c), bendCapOf(c), OwnStreamRoundLaw.fps(frameDt), false, false, flux));
    }

    /**
     * One round row out, on the row family's OWN budget, charged before the shared log gate sees the row (which
     * still charges its own). A refused row is counted; while rows are being refused one census row a second
     * carries the count since the last census.
     */
    private void emitRound(StringBuilder row) {
        OwnStreamRoundRowBudget budget = roundBudget;
        if (budget.admit(row.length())) {
            PilotWatchLog.info(row.toString());
        }
        long owed = budget.censusOwed();
        if (owed > 0L) {
            PilotWatchLog.info(OwnStreamRoundLaw.CENSUS_PREFIX + owed + " droppedTotal=" + budget.dropped());
        }
    }

    // ==== round wrap =================================================================================================

    /**
     * A match reset: tags, table, arms, verdicts (the answered-true ones too), the pin label and BOTH flip labels
     * die with the round (the next round's labels are its own). Total with no session, no own ship and no engine.
     * While the door was live its open edge rows print as they stand and a {@code roundWrap} edge opens; a door
     * that never ran prints nothing.
     *
     * <p>THE FLIP LABELS: the drain's two windows read them, and a dead round's label must
     * not bound the new round's. With the switch not off the table is unbound from here until the next peek, so a
     * gun can fire on its own in between: the reset is the new round's flip to on, and the first peek that reads a
     * snapshot published AFTER the reset stamps the on label with it. WHY not the very next peek's label whatever
     * it is: the published frame is not cleared here, so until the new round's first snapshot lands that peek
     * would stamp the dead round's label again. Until the stamp the on label is none and no local pairs.
     */
    void resetRound() {
        boolean wasLive = wasLive();
        hitBracket.reset(); // a hit bracket still open closes with the round
        tags.clear();
        clearBorn(); // a native round of the dead round is never met by an event of the new one
        clearTable();
        seen.clear(); // the table clear keeps the answered-true verdicts; the round's end does not
        answeredKept = 0;
        lastBody = null;
        lastPinTick = OwnAutofireStreamLaw.NO_TICK;
        pinFramesSeen = plugin.ownFluxPinFrames(); // a pin of the dead round is not a pin of the new one
        onTick = OwnAutofireStreamLaw.NO_TICK;
        offTick = OwnAutofireStreamLaw.NO_TICK;
        doorDue = OwnAutofireStreamLaw.NO_TICK + 1; // the minute clock restarts with the round's labels
        doorArmed = OwnAutofireStreamLaw.NO_TICK;
        doorBusy = busySum(); // a live door prints its row below at the round's end: no minute print repeats it
        onTickOwed = mode != ClientWireKnobs.OWN_STREAM_OFF;
        resetSnap = onTickOwed ? plugin.latestSnapshot : null;
        if (wasLive) {
            flushEdges();
            PilotWatchLog.info(doorRow());
            if (mode != ClientWireKnobs.OWN_STREAM_OFF) {
                edge(OwnAutofireStreamLaw.EDGE_ROUND_WRAP, null);
            }
        }
    }

    private void fault(String site, Throwable t) {
        faults++;
        if (!faultLogged) {
            faultLogged = true;
            PilotWatchLog.info("own-stream fault site=" + site + " type=" + t.getClass().getSimpleName()
                    + " (the first; the door row carries the count)");
        }
    }
}
