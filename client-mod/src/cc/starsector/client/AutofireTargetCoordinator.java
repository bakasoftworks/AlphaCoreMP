package cc.starsector.client;

import cc.starsector.client.net.ClientGameplayEdgeEvent;
import cc.starsector.server.runtime.AutofireFollowBlock;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;

import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The client half of the autofire-TARGET sync lane: per-mount
 * intake of {@code AUTOFIRE_TARGET} gameplay edge events (GPEE v9, kind 7) for the OWN
 * ship, served to the {@link AutofireTargetAiPlugin} designation-bracket wrappers that
 * {@link CcClientModPlugin#pickWeaponAutofireAI} installs on every weapon.
 *
 * <p>Why: the client's LOCAL autofire pick diverges from
 * the server's on the same engaged cluster — strict pairs &gt;45° were 15/15 DIFFERENT
 * ship — so own autofire guns visibly aim at a neighbor of the ship the authoritative sim
 * is shooting. This lane substitutes the server's pick at the vanilla plugin's own
 * designation seam (see the wrapper class doc); fire/hold logic stays vanilla.
 *
 * <p>Laws: fail-closed resolve — a targetWireId that does not resolve in
 * {@code plugin.remoteEntities} keeps the LOCAL pick and counts
 * ({@code skip_unknown}); the resolved {@link ShipAPI} is NEVER cached (re-resolved per
 * apply, so a {@code respawnRemote} body swap can't serve a stale hull). A held pick
 * expires {@link #staleTicks()} after its last (re-)emit — the server keepalives every
 * ~60 ticks, so expiry ≈ 2–3 lost keepalives — and on clock anomaly (snapshot tick behind
 * the pick's tick) expiry fails OPEN to the vanilla pick (the {@code OwnFireLockLaw}
 * rewound-clock law). Mount ordinal = the ship's {@code getAllWeapons()} index — the SAME
 * space the server's {@code AutofireTargetLane} emits (identical across
 * repoints). Single-threaded: all calls ride the combat/render thread (intake from the
 * plugin's drain, queries from weapon advance inside the same engine frame).
 *
 * <p>-- the autofire FOLLOW (the server-delivered follow knob,
 * {@link ClientWireKnobs#autofireFollow()}, on): the reverse direction. The wrappers record each own autofire gun's
 * call (target, fire) from their {@code shouldFire} ({@link #recordFollow}), and the plugin's
 * {@code captureOwnCommands} turns the calls recorded since its last pass into ONE immutable
 * {@link AutofireFollowBlock} ({@link #publishFollow}). The follow table is game-thread only too: the record runs in
 * weapon advance, the publish in the plugin's advance, both on that same thread.
 */
final class AutofireTargetCoordinator {

    private final PredictReconcileCombatPlugin plugin;

    private static final class MountPick {
        long targetWireId; // 0 until first set — never a legal wire id, so the first set counts as an apply
        long lastSeenTick;
    }

    /** Own-ship mount ordinal → the server's held pick (absent = no live pick, vanilla rules). */
    private final Map<Integer, MountPick> pickByMount = new HashMap<Integer, MountPick>();

    /** Latest applied snapshot tick (the expiry clock) — fed once per drain, before any intake. */
    private long nowTick = Long.MIN_VALUE;

    // B3 meter fields (cumulative like the sibling eventReplay counters; emitted on the
    // predict_event_rebase_ meter line — appended-fields law).
    int applies;      // predict_event_rebase_autofire_target_applies (pick-SET transitions accepted)
    int skipUnknown;  // ..._skip_unknown (unresolvable targetWireId — local pick kept)
    int staleExpired; // ..._stale_expired (keepalive silence / clock anomaly — reverted to local)
    /**
     * -- the mount DOMAIN check at intake: an ordinal outside the own body's
     * {@code getAllWeapons()} list ({@link FireLaneCoordinator#ownMountDomain}) names no mount and is refused +
     * counted, so {@link #pickByMount} holds at most one pick per own mount; with no own body every pick is refused +
     * counted (the ~60-tick keepalive re-offers). The first out-of-domain refusal writes one INFO row; both counts
     * ride the discharge-reconcile meter line ({@code autofire_mount_refused}, {@code autofire_mount_null_own_refused}).
     */
    int mountRefused;
    int mountNullOwnRefused;
    private boolean mountRefusedLogged;

    /** Per-ship-identity mount-ordinal cache (fresh hulls are fresh objects; dropped with the picks). */
    private ShipAPI ordinalShip;
    private IdentityHashMap<WeaponAPI, Integer> ordinalByWeapon;

    /** The follow table's mount domain: a block row's mount is one unsigned byte. */
    private static final int FOLLOW_MOUNTS = 256;
    /** A follow slot that yields no row: no target, or a ship / fighter with no wire id that fits a positive i32. */
    private static final int FOLLOW_NO_ROW = 0;
    private static final int[] NO_ROWS = new int[0];

    /**
     * -- the autofire-follow table, per own mount {@code 0..255} (the
     * {@code getAllWeapons()} index): the publish epoch of the mount's latest call ({@code 0} = none since the last
     * clear), its target REFERENCE, the row kind that target resolved to ({@link #FOLLOW_NO_ROW}, or an
     * {@link AutofireFollowBlock} kind {@code 1..3}), the row id ({@code 1..Integer.MAX_VALUE}, {@code 0} for kind 3)
     * and the delegate's fire verdict. Allocated at the first record (the knob on), cleared but never re-allocated by
     * {@link #dropPicks}: a knob-off session never allocates it, and a record allocates nothing but a target change's
     * ship resolve (its iterator).
     */
    private long[] followStamp;
    private Object[] followTarget;
    private int[] followKind;
    private int[] followId;
    private boolean[] followFire;
    /** The publish's scratch rows, {@link AutofireFollowBlock#MAX_ROWS} each (exact-length copies only on a change). */
    private int[] followRowMount;
    private int[] followRowKindFire;
    private int[] followRowId;
    /** The highest mount recorded since the last clear ({@code -1} = none): the publish walks {@code 0..} it. */
    private int followHighMount = -1;
    /** The current publish epoch ({@code >= 1}): a record stamps it, each publish advances it by one. */
    private long followEpoch = 1L;
    /** The last block a live publish returned, re-returned while its rows are unchanged; null after any other pass. */
    private AutofireFollowBlock followLast;

    // The follow counts (cumulative like the sibling counters above; one meter line exports them: followMeterLine).
    int followFaults;      // a bind / record / publish fault caught: that gun records nothing, that pass publishes NONE
    int followShipNoId;    // a ship / fighter target that resolved to no id in 1..Integer.MAX_VALUE: no row (once a resolve)
    int followMountOver;   // a bound mount past 255: no row (once a record)
    int followRowsDropped; // targeted guns past AutofireFollowBlock.MAX_ROWS in one publish: those rows dropped
    private boolean followFaultLogged;

    AutofireTargetCoordinator(PredictReconcileCombatPlugin plugin) {
        this.plugin = plugin;
    }

    /** Expiry clock feed — first line of the edge-event lane's {@code drainEdgeEvents} ({@code EdgeEventLane}), so intake below
     *  always sees a live clock (picks only arrive via that drain). */
    void onSnapshotTick(long snapshotTick) {
        nowTick = snapshotTick;
    }

    /**
     * Intake one OWN-ship {@code AUTOFIRE_TARGET} event (the route site already discriminated
     * {@code entityId == session.shipId()}; other seats' lanes are ignored there).
     * {@link ClientGameplayEdgeEvent#TARGET_NONE} clears the mount's pick (revert to local);
     * an unresolvable id is skipped fail-closed; a resolvable one stores/refreshes the pick.
     */
    void onAutofireTarget(ClientGameplayEdgeEvent event) {
        int mount = event.mountIndex();
        long id = event.targetWireId();
        if (id == ClientGameplayEdgeEvent.TARGET_NONE) {
            pickByMount.remove(Integer.valueOf(mount));
            return;
        }
        // The mount DOMAIN check, before the resolve and the put.
        int domain = FireLaneCoordinator.ownMountDomain(plugin.ownShip);
        if (domain < 0) {
            mountNullOwnRefused++; // no own body to check the ordinal against; the keepalive re-offers
            return;
        }
        if (mount < 0 || mount >= domain) {
            refuseMount(mount, domain);
            return;
        }
        PredictReconcileCombatPlugin.RemoteEntity re =
                plugin.remoteEntities.get(Long.valueOf(id));
        if (re == null || re.ship == null) {
            skipUnknown++; // fail-closed: keep the local pick; the ~60-tick keepalive re-offers
            return;
        }
        MountPick pick = pickByMount.get(Integer.valueOf(mount));
        if (pick == null) {
            pick = new MountPick();
            pickByMount.put(Integer.valueOf(mount), pick);
        }
        if (pick.targetWireId != id) {
            applies++;
        }
        pick.targetWireId = id;
        pick.lastSeenTick = event.simTick();
    }

    /**
     * -- an out-of-domain ordinal: counted, no pick held; the first one
     * writes one INFO row (a hull swap whose pick lands a frame before the fresh own body can show it lawfully).
     */
    private void refuseMount(int mount, int domain) {
        mountRefused++;
        if (!mountRefusedLogged) {
            mountRefusedLogged = true;
            PilotWatchLog.info("predict autofire-target mount refused: mount=" + mount + " own_weapons=" + domain
                    + " (no pick held; later refusals are counted on the discharge-reconcile line)");
        }
    }

    /**
     * The wrapper's per-advance query: the server-picked target SHIP for {@code (ship, weapon)},
     * or {@code null} = no live pick (wrapper passes through to the vanilla delegate verbatim).
     * Non-own ships, dead sessions, unknown mounts, expired picks and unresolvable ids all
     * return {@code null} — every failure mode lands on vanilla behavior.
     */
    ShipAPI livePickFor(ShipAPI ship, WeaponAPI weapon) {
        if (pickByMount.isEmpty() || ship == null || ship != plugin.ownShip
                || plugin.session == null) {
            return null;
        }
        Integer mount = mountOrdinal(ship, weapon);
        if (mount == null) {
            return null;
        }
        MountPick pick = pickByMount.get(mount);
        if (pick == null) {
            return null;
        }
        if (nowTick < pick.lastSeenTick || nowTick - pick.lastSeenTick > staleTicks()) {
            pickByMount.remove(mount);
            staleExpired++;
            return null;
        }
        PredictReconcileCombatPlugin.RemoteEntity re =
                plugin.remoteEntities.get(Long.valueOf(pick.targetWireId));
        return re == null ? null : re.ship; // resolve per apply — never cached (repoint-safe)
    }

    /**
     * The own-burst-gate row's read door, called ONCE per frame from
     * the wrapper's {@code advance()}: the OWN ship's mount ordinal of {@code weapon} under
     * {@link #livePickFor}'s own + live-session gate, or -1 = not metered (non-own: one identity compare).
     */
    int ownMountOrdinal(ShipAPI ship, WeaponAPI weapon) {
        if (ship == null || ship != plugin.ownShip || plugin.session == null) {
            return -1;
        }
        Integer mount = mountOrdinal(ship, weapon);
        return mount == null ? -1 : mount.intValue();
    }

    /** The same row's meter (the fire lanes' {@code burstPhase}) and clock ({@code lastSnapshotSimTick}). */
    OwnBurstPhaseMeter burstMeter() {
        return plugin.fireLanes.burstPhase;
    }

    long snapshotTick() {
        return plugin.lastSnapshotSimTick;
    }

    /**
     * Drop every held pick + the ordinal cache + the follow table's calls and target references (its arrays are
     * kept). Called at {@code finishMatchReset}
     * (round-local state) and at each own body swap: the own respawn's re-field and the own mount lane's two adopts
     * (fresh weapons at the SAME wire id — the
     * {@code OwnFireLockLaw} sub-4 hazard; the fresh hull's weapons re-enter the pick hook, so
     * wrappers re-mint free). Meters deliberately survive (cumulative, sibling-counter law), the follow counts too.
     */
    void dropPicks() {
        pickByMount.clear();
        ordinalShip = null;
        ordinalByWeapon = null;
        if (followStamp != null) {
            Arrays.fill(followStamp, 0L); // an old hull's call never rides the next publish
            Arrays.fill(followTarget, null);
            Arrays.fill(followKind, FOLLOW_NO_ROW);
        }
        followHighMount = -1;
        followLast = null;
    }

    /**
     * -- one own autofire gun's call, from the wrapper's {@code shouldFire}
     * AFTER the delegate's one call ({@code fire} = its verdict, which this never changes), only for a gun bound THIS
     * frame ({@code mount} = {@link #ownMountOrdinal}; {@code -1} records nothing). The target = the delegate's
     * missile, else its ship (the decision witness's order); kind + id re-resolve only when that REFERENCE changes (a
     * ship resolve is a linear scan that allocates an iterator), and a missile that resolved unlinked re-tries its one
     * map read at each record. The mount is stamped with the current publish epoch, so the next publish carries this
     * call (the latest one, when a gun is called twice before it) and no later publish does. Never throws: a fault
     * is counted ({@link #followFault}) and leaves the mount without a call this epoch.
     */
    void recordFollow(int mount, AutofireAIPlugin delegate, boolean fire) {
        if (mount < 0) {
            return;
        }
        try {
            if (mount >= FOLLOW_MOUNTS) {
                followMountOver++; // past one unsigned byte: no row
                return;
            }
            if (followStamp == null) {
                followStamp = new long[FOLLOW_MOUNTS];
                followTarget = new Object[FOLLOW_MOUNTS];
                followKind = new int[FOLLOW_MOUNTS];
                followId = new int[FOLLOW_MOUNTS];
                followFire = new boolean[FOLLOW_MOUNTS];
                followRowMount = new int[AutofireFollowBlock.MAX_ROWS];
                followRowKindFire = new int[AutofireFollowBlock.MAX_ROWS];
                followRowId = new int[AutofireFollowBlock.MAX_ROWS];
            }
            MissileAPI missile = delegate.getTargetMissile();
            ShipAPI ship = delegate.getTargetShip();
            Object target = missile != null ? missile : ship;
            if (target != followTarget[mount]) {
                resolveFollow(mount, missile, ship);
                followTarget[mount] = target;
            } else if (followKind[mount] == AutofireFollowBlock.KIND_MISSILE_UNKNOWN) {
                resolveFollow(mount, missile, ship); // a puppet may have linked since the pick
            }
            followFire[mount] = fire;
            followStamp[mount] = followEpoch;
            if (mount > followHighMount) {
                followHighMount = mount;
            }
        } catch (Throwable t) {
            followFault("record", t);
        }
    }

    /** The row a target resolves to, into the mount's slot: a missile = kind 2 with its puppet's wire id, or kind 3
     *  (id 0) when unlinked ({@code -1}) or past a positive i32 (never a truncation); a ship or fighter = kind 1 with
     *  its wire id, or NO row (counted) when unmapped ({@code TARGET_NONE}) or past a positive i32; none = no row. */
    private void resolveFollow(int mount, MissileAPI missile, ShipAPI ship) {
        int kind = FOLLOW_NO_ROW;
        int id = 0;
        if (missile != null) {
            long wire = plugin.missileLane.wireIdFor(missile);
            if (wire >= 1L && wire <= Integer.MAX_VALUE) {
                kind = AutofireFollowBlock.KIND_MISSILE;
                id = (int) wire;
            } else {
                kind = AutofireFollowBlock.KIND_MISSILE_UNKNOWN;
            }
        } else if (ship != null) {
            long wire = plugin.wireIdForLocalShip(ship);
            if (wire >= 1L && wire <= Integer.MAX_VALUE) {
                kind = AutofireFollowBlock.KIND_SHIP;
                id = (int) wire;
            } else {
                followShipNoId++; // no row: the server's gun stays free
            }
        }
        followKind[mount] = kind;
        followId[mount] = id;
    }

    /**
     * -- the autofire-follow publish, ONCE a {@code captureOwnCommands} pass (the
     * caller writes the returned reference into its one volatile). {@code live} = the follow knob is on AND the pass
     * sampled a flown own body: the rows = the mounts stamped THIS epoch that hold a row, ascending, the first
     * {@link AutofireFollowBlock#MAX_ROWS} (the rest dropped + counted), as one immutable block (zero rows = the
     * present-and-empty block: every gun none). A block whose rows equal the last one's is re-returned, so an
     * unchanged pass allocates nothing; a changed pass allocates the block ({@code of} copies the three exact-length
     * arrays built here: up to seven objects). Not live = {@link AutofireFollowBlock#NONE}, nothing built (the slots keep
     * their resolved targets; only {@link #dropPicks} clears them). Either way the epoch advances, so a call rides at
     * most one publish and a gun with no call since the last pass has no row. Never throws: a fault is counted and returns NONE.
     */
    AutofireFollowBlock publishFollow(boolean live) {
        long epoch = followEpoch;
        followEpoch = epoch + 1L;
        if (!live) {
            followLast = null;
            return AutofireFollowBlock.NONE;
        }
        try {
            int n = 0;
            int over = 0;
            for (int m = 0; m <= followHighMount; m++) {
                if (followStamp[m] != epoch || followKind[m] == FOLLOW_NO_ROW) {
                    continue;
                }
                if (n == AutofireFollowBlock.MAX_ROWS) {
                    over++;
                    continue;
                }
                followRowMount[n] = m;
                followRowKindFire[n] = followKind[m] | (followFire[m] ? AutofireFollowBlock.KF_FIRE : 0);
                followRowId[n] = followId[m];
                n++;
            }
            followRowsDropped += over;
            AutofireFollowBlock last = followLast;
            if (last != null && sameFollowRows(last, n)) {
                return last;
            }
            AutofireFollowBlock block = n == 0
                    ? AutofireFollowBlock.of(NO_ROWS, NO_ROWS, NO_ROWS)
                    : AutofireFollowBlock.of(Arrays.copyOf(followRowMount, n), Arrays.copyOf(followRowKindFire, n),
                            Arrays.copyOf(followRowId, n));
            followLast = block;
            return block;
        } catch (Throwable t) {
            followLast = null;
            followFault("publish", t);
            return AutofireFollowBlock.NONE;
        }
    }

    /** Whether {@code last} holds exactly the first {@code n} scratch rows (mount, kind, fire, id). */
    private boolean sameFollowRows(AutofireFollowBlock last, int n) {
        if (!last.present() || last.count() != n) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            int kf = followRowKindFire[i];
            if (last.mount(i) != followRowMount[i] || last.kind(i) != (kf & AutofireFollowBlock.KF_KIND_MASK)
                    || last.fire(i) != ((kf & AutofireFollowBlock.KF_FIRE) != 0) || last.id(i) != followRowId[i]) {
                return false;
            }
        }
        return true;
    }

    /** -- a follow fault: counted; the first one writes ONE INFO row of bounded
     *  tokens (the site word and the throwable's simple class name, never its message). */
    void followFault(String site, Throwable t) {
        followFaults++;
        if (!followFaultLogged) {
            followFaultLogged = true;
            PilotWatchLog.info("predict autofire-follow fault: site=" + site + " err=" + t.getClass().getSimpleName()
                    + " (that gun records nothing or that pass publishes none; later faults are counted)");
        }
    }

    /** -- the four follow counts as ONE meter line, as a value (the wrapper
     *  smoke reads its real tokens). Built whatever the follow switch, so a flight with it off reads zeros rather
     *  than nothing; {@code where} = the caller's bounded flush token. */
    String followMeterLine(String where) {
        return "predict autofire-follow [" + where + "]:"
                + " autofire_follow_faults=" + followFaults
                + " autofire_follow_ship_no_id=" + followShipNoId
                + " autofire_follow_mount_over=" + followMountOver
                + " autofire_follow_rows_dropped=" + followRowsDropped;
    }

    /** {@link #followMeterLine} as one INFO row: one string a call, for a meter flush, never a frame. */
    void logFollowMeter(String where) {
        PilotWatchLog.info(followMeterLine(where));
    }

    /** Keepalive-silence bound: 2.5 × the WELCOME-seeded tick rate (~150 ticks @60) — the
     *  {@code DischargeReconcileLaw} rate idiom; tolerates 1–2 dropped keepalives. */
    private static long staleTicks() {
        return Math.max(1L, Math.round(2.5 * ServerTickRate.ticksPerSecond()));
    }

    /** Mount ordinal by {@code getAllWeapons()} index, cached per ship IDENTITY (the server
     *  lane's IdentityHashMap idiom) — unknown weapon (module/fighter path) = {@code null}. */
    private Integer mountOrdinal(ShipAPI ship, WeaponAPI weapon) {
        if (ordinalShip != ship || ordinalByWeapon == null) {
            IdentityHashMap<WeaponAPI, Integer> fresh =
                    new IdentityHashMap<WeaponAPI, Integer>();
            List<WeaponAPI> all = ship.getAllWeapons();
            if (all != null) {
                for (int i = 0; i < all.size(); i++) {
                    fresh.put(all.get(i), Integer.valueOf(i));
                }
            }
            ordinalByWeapon = fresh;
            ordinalShip = ship;
        }
        return ordinalByWeapon.get(weapon);
    }
}
