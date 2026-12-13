package cc.starsector.server.bridge;

import static cc.starsector.server.bridge.EngineCombatBinding.asBoolean;
import static cc.starsector.server.bridge.EngineCombatBinding.numberAsFloat;

import cc.starsector.server.runtime.ServerConfig;
import cc.starsector.server.runtime.SimTickRate;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The mount-probe family of {@link PilotCommandApplier}, in its own file: the
 * fire-class resolver + its repoint snapshot, the readiness probe (press gate, futile-head
 * cooldown / in-burst reads, the declared-ray continuation-credit fence), the fire-lock probe
 * and drive-lock wire predicate, the declared-ray / arc / mount-ordinal reads, and the
 * adopt force-fire driver. WHY a carve: PCA had grown past its non-blank-line warn tier, and this
 * family is the one cohesive block of mount reads with no apply-path state of its own.
 * <p>Provenance: carved from {@code PilotCommandApplier} (PCA)
 * with every body verbatim. The only edits to the moved text: the
 * readiness probe's {@code PilotCommandApplier.this} qualifier now reads {@code MountProbeLane.this},
 * and the five members PCA still calls ({@link #fireLockReadsBound}, {@link #fireLockedNow},
 * {@link #selectedClassSGroupDischargeable}, {@link #groupOrdinalForMountOnShip},
 * {@link #selectedGroupOrdinalOnShip}) went from {@code private} to package-private. PCA keeps a
 * same-signature delegate for every public member, so {@link EngineCombatBinding} and the contract
 * rows reach this code unchanged.
 * <p>Handles: a handle only this family reads moved here (declaration + Builder copy, verbatim); a
 * handle both sides read is DUPLICATED (same declaration, same {@code this.x = b.x;} line), both
 * copies final reads of the same Builder field. PCA helpers the bodies call by bare name
 * ({@code invoke}, {@code shipForWireIdOrNull}, {@code weaponGroupsCopyOrNull},
 * {@code weaponGroupOrdinalForMount}) are same-named private delegates through {@code host}. Built
 * as the LAST statement of PCA's constructor; this constructor only copies handles (it never calls
 * into {@code host}); serve thread only, like PCA.
 */
final class MountProbeLane {

    private final PilotCommandApplier host;
    private final EngineCombatBinding binding;
    private final Object engine;
    private final EngineReflectionBinding reflection;

    // ---- handles this family reads (PCA's declarations verbatim: moved = family-only, the rest duplicated) ----
    private final Method fluxGetCurrFlux; // nullable: flux view unavailable
    private final Method fluxGetMaxFlux; // nullable: flux view unavailable
    private final Method fluxIsOverloaded; // nullable: flux view unavailable
    private final Method projSpecGetBurstDelay;
    private final Method projSpecGetBurstSize;
    private final Method projSpecGetRefireDelay;
    private final Class<?> projectileWeaponSpecApi;
    private final Method shipGetWeaponGroupFor; // nullable: mount->group resolve unavailable
    private final Method weaponGetAmmo; // nullable: weapon-mount view unavailable
    private final Method weaponGetFluxCostToFire; // nullable: readiness probe skips flux-headroom
    private final Method weaponGetLocation; // nullable: adopt-serve muzzle-ε read (fail-CLOSED)
    private final Method weaponGetProjectileSpeed; // nullable: mount projectileSpeed reads NaN (tier stays available)
    private final Method weaponIsDisabled; // nullable: weapon-mount view unavailable
    private final Method weaponSetForceFireOneFrame; // nullable: named-mount serve write (fail-CLOSED)
    private final Method weaponSpecIsBeam;
    private final Method weaponUsesAmmo; // nullable: weapon-mount view unavailable
    private final Method shipGetFluxTracker; // nullable: flux view unavailable
    private final Method fluxIsVenting; // nullable: flux view unavailable
    private final Method shipGetAllWeapons; // nullable: weapon-mount view unavailable
    private final Method weaponGetSpec;
    private final Method weaponSpecGetWeaponId;
    private final Method weaponGetCooldownRemaining; // nullable: weapon-mount view unavailable
    private final Method weaponIsFiring; // nullable: weapon-mount view unavailable
    private final Method weaponDistanceFromArc; // nullable: readiness probe skips the arc gate
    // WeaponAPI.isInBurst (resolved off getCooldownRemaining's declaring
    // interface — no binding-builder change); nullable = the futile-head belt stands down.
    private final Method weaponIsInBurst;
    private int futileProbeReadErrors; // Probe read throws (log once, then count)
    private final Constructor<?> vector2fCtor; // nullable: Vector2f(float,float) arg unavailable
    // Fire-lock reads (all-or-nothing; any null => no lock probe, no drive-lock predicate)
    private final Method fireLockGetSystem;
    private final Method fireLockGetTravelDrive;
    private final Method fireLockGetPhaseCloak;
    private final Method fireLockShouldBlockCommands;
    private final Method fireLockGetSpec;
    private final Method fireLockIsFiringAllowed;
    private final Method fireLockGetBlockedCommands;
    private final Object fireLockBlockedKey;
    private long fireLockReadErrors; // fire-lock reads that threw (fail-open: unlocked); first one logged
    /**
     * The fly-in travel-drive watch's capacity, in hulls. Package-visible;
     * {@link EngineCombatBinding#FLY_IN_WATCH_CAPACITY} re-exports it publicly.
     */
    static final int FLY_IN_WATCH_CAPACITY = 64;
    /**
     * The non-blocking predicate reads a PENDING fly-in id (registered, never read blocking) survives before it
     * expires: {@link FlyInTravelDriveWatch#BOUND_S} (15 s) at {@link SimTickRate#DEFAULT_TICKS_PER_SECOND} (60)
     * = 900 reads, because the fold reads {@link #driveLockWirePredicateOrNull} once per capture and the serve
     * captures once per sim tick (one step + one capture per publish). A serve at another tick rate moves the
     * bound in wall time (longer below 60 Hz, shorter above), which a safety bound tolerates: it only releases
     * a slot whose drive has not yet read blocking.
     * Package-visible; {@link EngineCombatBinding#FLY_IN_PENDING_READS} re-exports it publicly.
     */
    static final int FLY_IN_PENDING_READS =
            (int) (FlyInTravelDriveWatch.BOUND_S * SimTickRate.DEFAULT_TICKS_PER_SECOND);
    /**
     * The watch itself (law: {@link #noteFlyInHull}, {@link #driveLockWirePredicateOrNull}), parallel arrays over
     * the slots {@code [0, flyInCount)}: the root wire id, the engine body resolved ONCE at registration, the
     * state (false = PENDING, true = SEEN), the non-blocking read count while PENDING. A retired slot takes the
     * last slot's contents and the vacated last body is nulled, so no engine object is held past its retire or
     * {@link #clearFlyInWatch}. {@code flyInDrops} / {@code flyInUnresolved} count registrations refused by a
     * full watch / a null body: saturating, session-cumulative (the round clear leaves them), the first of
     * each logged once.
     */
    private final long[] flyInIds = new long[FLY_IN_WATCH_CAPACITY];
    private final Object[] flyInBodies = new Object[FLY_IN_WATCH_CAPACITY];
    private final boolean[] flyInSeen = new boolean[FLY_IN_WATCH_CAPACITY];
    private final int[] flyInPendingReads = new int[FLY_IN_WATCH_CAPACITY];
    private int flyInCount;
    private int flyInDrops;
    private int flyInUnresolved;
    private final Method shipGetWeaponGroupsCopy; // nullable: group/autofire mirror unavailable
    private final Method shipGetSelectedGroupAPI; // nullable: group mirror unavailable
    private final Method weaponGroupIsAutofiring; // nullable: the discharge AUTO bit stays clear
    /** Throws of the discharge AUTO read (saturating; the first logged; no round-line token). */
    private int groupAutofireReadErrors;
    /**
     * {@code ProjectileWeaponSpecAPI.getChargeTime()} (public API),
     * resolved off the bound
     * {@code projectileWeaponSpecApi} class like {@link #resolveWeaponIsInBurst}; null = the pad's
     * eligibility reads unreadable (-1). {@code declPadReadErrors} counts the pad's read throws
     * (the first one logged; the count gates the log, no round-line token).
     *
     */
    private final Method projSpecGetChargeTime;
    private int declPadReadErrors;
    /**
     * The splitting-launcher reads behind {@link #mirvLaunchSpeedOrNull}, resolved once off the bound
     * {@code WeaponAPI.getSpec()} handle; null (any piece unresolvable) = every mount answers NaN, the
     * not-a-splitting-launcher answer. {@code mirvSpecReadErrors} counts the per-mount read throws (the
     * first one logged; saturating; no round-line token).
     *
     */
    private final MirvSpecReads mirvSpecReads;

    /**
     * The charge-cadence ledger for every weapon this lane serves: an INSTANCE, not a static holder,
     * because a test JVM builds many bindings while production builds one lane per server JVM (a
     * static would share entries across unrelated bindings). Born empty with the lane, it lives
     * across every round of the JVM: a round restart clears it on its first tick (the tick count
     * restarts). Sim thread only (it has no lock). Its slack runs in the mode {@link #chargeBlockGateOn}
     * reads at construction (a counting shadow by default, or the gate).
     */
    private final ChargeCadenceLedger chargeLedger;

    /** Read names whose fail-open fault has been logged (one row per read name per JVM). */
    private static final java.util.Set<String> CHARGE_LEDGER_FAULTS_LOGGED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private int mirvSpecReadErrors;

    /**
     * Built by {@link PilotCommandApplier#PilotCommandApplier} as its LAST act, off the same
     * {@link EngineCombatBinding.Builder}: the handle lines below are PCA's constructor lines
     * verbatim (same null policy, so a fake binding's dark-lane contract holds here too).
     */
    MountProbeLane(PilotCommandApplier host, EngineCombatBinding binding, EngineCombatBinding.Builder b) {
        this.host = Objects.requireNonNull(host, "host");
        this.binding = Objects.requireNonNull(binding, "binding");
        this.engine = binding.engine;
        this.reflection = binding.reflection;
        this.fluxGetCurrFlux = b.fluxGetCurrFlux;
        this.fluxGetMaxFlux = b.fluxGetMaxFlux;
        this.fluxIsOverloaded = b.fluxIsOverloaded;
        this.projSpecGetBurstDelay = b.projSpecGetBurstDelay;
        this.projSpecGetBurstSize = b.projSpecGetBurstSize;
        this.projSpecGetRefireDelay = b.projSpecGetRefireDelay;
        this.projectileWeaponSpecApi = b.projectileWeaponSpecApi;
        this.shipGetWeaponGroupFor = b.shipGetWeaponGroupFor;
        this.weaponGetAmmo = b.weaponGetAmmo;
        this.weaponGetFluxCostToFire = b.weaponGetFluxCostToFire;
        this.weaponGetLocation = b.weaponGetLocation;
        this.weaponGetProjectileSpeed = b.weaponGetProjectileSpeed;
        this.weaponIsDisabled = b.weaponIsDisabled;
        this.weaponSetForceFireOneFrame = b.weaponSetForceFireOneFrame;
        this.weaponSpecIsBeam = b.weaponSpecIsBeam;
        this.weaponUsesAmmo = b.weaponUsesAmmo;
        this.shipGetFluxTracker = b.shipGetFluxTracker;
        this.fluxIsVenting = b.fluxIsVenting;
        this.shipGetAllWeapons = b.shipGetAllWeapons;
        this.weaponGetSpec = b.weaponGetSpec;
        this.weaponSpecGetWeaponId = b.weaponSpecGetWeaponId;
        this.weaponGetCooldownRemaining = b.weaponGetCooldownRemaining;
        this.weaponIsFiring = b.weaponIsFiring;
        this.weaponDistanceFromArc = b.weaponDistanceFromArc;
        this.weaponIsInBurst = resolveWeaponIsInBurst(b.weaponGetCooldownRemaining);
        this.fireLockGetSystem = b.fireLockGetSystem;
        this.fireLockGetTravelDrive = b.fireLockGetTravelDrive;
        this.fireLockGetPhaseCloak = b.fireLockGetPhaseCloak;
        this.fireLockShouldBlockCommands = b.fireLockShouldBlockCommands;
        this.fireLockGetSpec = b.fireLockGetSpec;
        this.fireLockIsFiringAllowed = b.fireLockIsFiringAllowed;
        this.fireLockGetBlockedCommands = b.fireLockGetBlockedCommands;
        this.fireLockBlockedKey = b.fireLockBlockedKey;
        this.shipGetWeaponGroupsCopy = b.shipGetWeaponGroupsCopy;
        this.shipGetSelectedGroupAPI = b.shipGetSelectedGroupAPI;
        this.weaponGroupIsAutofiring = b.weaponGroupIsAutofiring;
        this.vector2fCtor = b.vector2fCtor;
        this.projSpecGetChargeTime = resolveProjSpecGetChargeTime(b.projectileWeaponSpecApi);
        this.mirvSpecReads = resolveMirvSpecReads(b.weaponGetSpec);
        // The hop track's settings resolve and print once per JVM; a later construction's call does nothing.
        cc.starsector.server.runtime.AdoptServeRegistry.loadHopTrackSettings();
        // LAST: the ledger's reads use the handle copies above.
        this.chargeLedger = new ChargeCadenceLedger(ChargeCadenceLedger.FORGIVENESS_SECONDS,
                ChargeCadenceLedger.DEFAULT_GRACE_SECONDS, chargeBlockGateOn(), new LedgerReads(b.weaponIsFiring));
    }

    /**
     * Production class oracle:
     * a per-ship {@link PilotApplyState.FireClassResolver} classifying mounts/groups from BASE
     * spec reads only — {@code WeaponAPI.getSpec()} → {@code WeaponSpecAPI.isBeam()/getWeaponId()}
     * + {@code ProjectileWeaponSpecAPI} burstSize/refireDelay/burstDelay (getter names
     * bytecode-verified against the API jar) — NEVER the live stat-modified
     * {@code getCooldown()}. Answers cache lazily for the hull's TENURE on its wire id — a
     * {@code seat_variant_repoint} swaps the roster under the SAME id, so the serve loop
     * rebinds a FRESH resolver + resets the demote trio at both repoint edges (
     * demotes live separately in the apply state); an unresolvable read answers H
     * UNCACHED — conservative and self-healing (a ship not yet in the wire map classifies once
     * it arrives). Every reflective throw is caught to H: the resolver must never kill a serve
     * tick. Group law: S only when EVERY member weapon is S (mixed groups ride held).
     */
    public PilotApplyState.FireClassResolver fireClassResolverForShip(final long shipId,
            final double rateMax,
            final Map<String, cc.starsector.server.runtime.FireClassLaw.FireClass> overrides) {
        Objects.requireNonNull(overrides, "overrides");
        return new PilotApplyState.FireClassResolver() {
            private final java.util.HashMap<Integer, Boolean> mountCache = new java.util.HashMap<>();
            private final java.util.HashMap<Integer, Boolean> groupCache = new java.util.HashMap<>();

            @Override
            public boolean mountIsClassS(int mountIndex) {
                Boolean cached = mountCache.get(mountIndex);
                if (cached != null) {
                    return cached;
                }
                Boolean classified = classifyMountOrNull(shipForWireIdOrNull(shipId), mountIndex);
                if (classified == null) {
                    return false; // unresolvable — H now, re-tries next query
                }
                mountCache.put(mountIndex, classified);
                return classified;
            }

            @Override
            public boolean groupIsClassS(int groupOrdinal) {
                Boolean cached = groupCache.get(groupOrdinal);
                if (cached != null) {
                    return cached;
                }
                Boolean classified = classifyGroupOrNull(shipForWireIdOrNull(shipId), groupOrdinal);
                if (classified == null) {
                    return false;
                }
                groupCache.put(groupOrdinal, classified);
                return classified;
            }

            /** Mount→group memo — the intake gate asks per S-decl under a
             *  hold (~1/tick), and the uncached resolve is 3 reflective reads + a
             *  getWeaponGroupsCopy list alloc on the sim thread; the mapping is stable for the
             *  hull's tenure (a repoint rebinds a fresh resolver, the groupCache idiom). −1
             *  (unresolvable) is NOT memoized — it re-tries next query. */
            private final java.util.HashMap<Integer, Integer> groupOfMount = new java.util.HashMap<>();

            @Override
            public int groupForMount(int mountIndex) {
                Integer cached = groupOfMount.get(mountIndex);
                if (cached != null) {
                    return cached;
                }
                int group = weaponGroupOrdinalForMount(shipId, mountIndex);
                if (group >= 0) {
                    groupOfMount.put(mountIndex, group);
                }
                return group;
            }

            /** The pad-eligibility memo, per hull tenure (the {@code groupOfMount}
             *  idiom: a repoint mints a fresh resolver). A DEFINITE answer (eligible group or -1)
             *  caches; an unresolved ship or an unreadable fact returns -1 UNCACHED.
             * */
            private final java.util.HashMap<Integer, Integer> declPadGroupOfMount = new java.util.HashMap<>();

            @Override
            public int declPadGroupForMount(int mountIndex) {
                Integer cached = declPadGroupOfMount.get(mountIndex);
                if (cached != null) {
                    return cached;
                }
                Object ship = shipForWireIdOrNull(shipId);
                if (ship == null) {
                    return -1;
                }
                Integer verdict = declPadGroupOrNull(ship, mountIndex);
                if (verdict == null) {
                    return -1;
                }
                declPadGroupOfMount.put(mountIndex, verdict);
                return verdict;
            }

            /** The splitting-launcher launch-speed memo, per hull tenure (the {@code declPadGroupOfMount}
             *  idiom: a repoint mints a fresh resolver). A DEFINITE answer caches: the launch speed of a
             *  mount whose weapon launches a splitting missile, or NaN for any other mount, an EMPTY
             *  ordinal included (the intake's range check bounds the map at DeclaredShotPad.MOUNT_INDEX_MAX
             *  keys). An unresolved ship or a throwing read answers NaN UNCACHED (re-tried next query). A
             *  repeat query on an answered mount is one map lookup, never a spec read, so a per-declaration
             *  caller pays no reflection. */
            private final java.util.HashMap<Integer, Float> mirvLaunchSpeedOfMount = new java.util.HashMap<>();

            @Override
            public float mirvLaunchSpeedForMount(int mountIndex) {
                Float cached = mirvLaunchSpeedOfMount.get(mountIndex);
                if (cached != null) {
                    return cached;
                }
                Object ship = shipForWireIdOrNull(shipId);
                if (ship == null) {
                    return Float.NaN;
                }
                Float verdict = mirvLaunchSpeedOrNull(ship, mountIndex);
                if (verdict == null) {
                    return Float.NaN;
                }
                mirvLaunchSpeedOfMount.put(mountIndex, verdict);
                return verdict;
            }

            private Boolean classifyMountOrNull(Object ship, int mountIndex) {
                if (ship == null || mountIndex < 0 || shipGetAllWeapons == null) {
                    return null;
                }
                try {
                    Object raw = invoke(shipGetAllWeapons, ship, "ShipAPI.getAllWeapons");
                    if (!(raw instanceof List<?> weapons) || mountIndex >= weapons.size()) {
                        return null;
                    }
                    return classifyWeaponClassSOrNull(weapons.get(mountIndex), rateMax, overrides);
                } catch (Throwable t) {
                    return null; // read failed — H, never a serve kill
                }
            }

            private Boolean classifyGroupOrNull(Object ship, int groupOrdinal) {
                if (ship == null || groupOrdinal < 0 || shipGetAllWeapons == null) {
                    return null;
                }
                try {
                    Object raw = invoke(shipGetAllWeapons, ship, "ShipAPI.getAllWeapons");
                    if (!(raw instanceof List<?> weapons)) {
                        return null;
                    }
                    boolean anyMember = false;
                    for (int mount = 0; mount < weapons.size(); mount++) {
                        if (groupOrdinalForMountOnShip(ship, mount) != groupOrdinal) {
                            continue;
                        }
                        anyMember = true;
                        Boolean memberS = classifyWeaponClassSOrNull(weapons.get(mount), rateMax, overrides);
                        if (memberS == null) {
                            return null; // one unreadable member ⇒ group unresolvable ⇒ H uncached
                        }
                        if (!memberS) {
                            return false; // mixed group rides held (group law)
                        }
                    }
                    // Empty/unknown ordinal classifies H for the hull's tenure — no weapons
                    // appear under an ordinal mid-tenure (a repoint rebinds a fresh resolver),
                    // so caching is safe.
                    return anyMember;
                } catch (Throwable t) {
                    return null;
                }
            }

        };
    }

    /**
     * The production {@link PilotApplyState.MountReadinessProbe} — LIVE
     * WeaponAPI reads (deliberately unlike the BASE-spec-only {@link #fireClassResolverForShip}:
     * readiness is a per-tick live question), cache-free so hull-tenure repoints need no rebind
     * (every call re-looks the wire id up). Installed once per apply state by the serve loop.
     */
    public PilotApplyState.MountReadinessProbe mountReadinessProbeForShip(final long shipId) {
        // An anonymous class (not a lambda) so the probe also carries
        // the futile-head belt's cooldown + in-burst reads.
        return new PilotApplyState.MountReadinessProbe() {
            @Override
            public boolean mountDischargeableNow(int mountIndex, float aimWorldX, float aimWorldY) {
                return MountProbeLane.this.mountDischargeableNow(
                        shipForWireIdOrNull(shipId), mountIndex, aimWorldX, aimWorldY);
            }

            @Override
            public float mountCooldownRemainingSec(int mountIndex) {
                return mountCooldownRemainingSecNow(shipForWireIdOrNull(shipId), mountIndex);
            }

            @Override
            public boolean mountInBurstOrFiring(int mountIndex) {
                return mountInBurstNow(shipForWireIdOrNull(shipId), mountIndex);
            }

            @Override
            public boolean declaredRayInArc(int mountIndex, float muzzleX, float muzzleY, float bearingDeg) {
                return declaredRayInArcNow(shipForWireIdOrNull(shipId), mountIndex,
                        muzzleX, muzzleY, bearingDeg);
            }

            /** The charge gate's live answer: see {@link MountProbeLane#mountChargePaidNow(Object, int)}. */
            @Override
            public boolean mountChargePaidNow(int mountIndex) {
                return MountProbeLane.this.mountChargePaidNow(shipForWireIdOrNull(shipId), mountIndex);
            }
        };
    }

    /**
     * The production {@link PilotApplyState.FireLockProbe}
     * (D2), in the {@link #mountReadinessProbeForShip} idiom — cache-free, the hull re-resolved by
     * wire id on EVERY call (a captured ship would read a dead hull after a remount), so one
     * install per apply state covers every hull tenure on this wire id. A null hull (unmounted,
     * dead, between tenures) answers unlocked. Returns null (no probe — today's adopt path
     * verbatim) when the fire-lock reads are unbound (fake bindings).
     */
    public PilotApplyState.FireLockProbe fireLockProbeForShip(final long shipId) {
        if (!fireLockReadsBound()) {
            return null;
        }
        return () -> fireLockedNow(shipForWireIdOrNull(shipId));
    }

    /**
     * The travel-drive wire-bit source (D3,
     * {@code ShipFluxSnapshot.FLAG_DRIVE_LOCK}) — over the {@code ownedShipIds} hulls PLUS the watched
     * mid-match fly-in hulls ({@link #noteFlyInHull}), true for
     * a wire id iff vanilla's travel-drive click clause holds.
     * NOT the ship system and NOT the phase cloak (the client runs those locks locally at
     * zero latency; echoing them back would hold its trigger one round-trip late). Null when the
     * reads are unbound (the watch is then not read: registrations sit PENDING until the round clear)
     * or no owned or watched hull's drive blocks — the common case allocates no predicate
     * and costs the fold no per-ship test (the publish reads this once, on the sim
     * thread). The predicate tests fold entity ids, which equal the owned hulls' wire ids and a
     * watched hull's root wire id (both > 0); a hull both owned and watched may sit in it twice,
     * harmless for a membership test.
     * <p>The watch, per read, per watched id, on the body held
     * since registration (no wire-id resolve): blocking = SEEN and the id answers true; not blocking =
     * a SEEN id RETIRES at once (one drive, one window: a later blocking read never sets it again), a
     * PENDING id (never read blocking) stays and counts the read, retiring (expired) on its
     * {@link #FLY_IN_PENDING_READS}-th. A SEEN id has no time bound (a mod drive that stays on keeps
     * the bit while the server's drive blocks). A read that throws reads not blocking (counted in
     * {@link #fireLockReadErrors()}). No alive test (this lane binds no alive read): a dead hull's body
     * is held until its drive reads clear, its PENDING bound, or the round clear.
     * <p>Cost with N watched ids (N at most {@link #FLY_IN_WATCH_CAPACITY}): N reflective
     * {@code getTravelDrive()} + {@code shouldBlockCommands()} pairs per read ({@code getSpec()} +
     * {@code isFiringAllowed()} only while a drive blocks); an empty watch adds one int test and no
     * allocation; with ids each reflective {@code invoke} allocates its varargs array (2 per watched id
     * per read, 4 while its drive blocks) beside the {@code locked} array the owned hulls use (the
     * drive-lock row of the threading contract).
     * Reset: {@link #clearFlyInWatch} at the round wrap; between wraps the two retire rules and the
     * capacity bound the watch.
     */
    public java.util.function.LongPredicate driveLockWirePredicateOrNull() {
        if (!fireLockReadsBound()) {
            return null;
        }
        long[] locked = null;
        int count = 0;
        for (Long wireId : binding.ownedShipIds) {
            Object ship = wireId == null ? null : shipForWireIdOrNull(wireId);
            if (ship == null || !travelDriveBlocksFiring(ship)) {
                continue;
            }
            if (locked == null) {
                locked = new long[4];
            } else if (count == locked.length) {
                locked = java.util.Arrays.copyOf(locked, count * 2);
            }
            locked[count++] = wireId;
        }
        if (flyInCount != 0) {
            int i = 0;
            while (i < flyInCount) {
                if (travelDriveBlocksFiring(flyInBodies[i])) {
                    flyInSeen[i] = true;
                    if (locked == null) {
                        locked = new long[4];
                    } else if (count == locked.length) {
                        locked = java.util.Arrays.copyOf(locked, count * 2);
                    }
                    locked[count++] = flyInIds[i++];
                } else if (flyInSeen[i] || ++flyInPendingReads[i] >= FLY_IN_PENDING_READS) {
                    retireFlyIn(i); // the last slot moved into i: test i again
                } else {
                    i++;
                }
            }
        }
        if (count == 0) {
            return null;
        }
        final long[] ids = locked;
        final int n = count;
        return entityId -> {
            for (int i = 0; i < n; i++) {
                if (ids[i] == entityId) {
                    return true;
                }
            }
            return false;
        };
    }

    /**
     * Register a mid-match fly-in hull with the travel-drive watch, so
     * {@link #driveLockWirePredicateOrNull} answers its wire id while its travel drive blocks firing.
     * {@code wireId} = the hull's ROOT wire id, the fold entity id of its flux record (> 0: the caller
     * registers only a positive root id; the watch does not re-check it). {@code stableId} = the hull's
     * roster stable id, used only to take the body and never logged. The body is resolved FIRST, once, by
     * {@link EngineCombatBinding#flyInBodyOrNull} (so a live roster's hand-off entry is consumed whatever
     * follows) and held. A null body registers nothing: counted ({@link #flyInWatchUnresolved}), the first
     * one logged with the wire id only. A full watch drops the new id: counted ({@link #flyInWatchDrops}),
     * the first drop logged; that hull carries no drive-lock bit, as with no watch. Registration reads
     * nothing; the reads happen in the predicate. Serve (sim) thread only, like the class.
     */
    public void noteFlyInHull(long wireId, String stableId) {
        Object body = binding.flyInBodyOrNull(wireId, stableId);
        if (body == null) {
            if (flyInUnresolved == 0) {
                System.out.println("fly-in drive watch: body unresolved (hull not watched; further misses counted"
                        + " only) wire=" + wireId);
            }
            if (flyInUnresolved != Integer.MAX_VALUE) {
                flyInUnresolved++;
            }
            return;
        }
        if (flyInCount == FLY_IN_WATCH_CAPACITY) {
            if (flyInDrops == 0) {
                System.out.println("fly-in drive watch FULL (hull dropped: no drive-lock bit; further drops counted"
                        + " only) wire=" + wireId + " capacity=" + FLY_IN_WATCH_CAPACITY);
            }
            if (flyInDrops != Integer.MAX_VALUE) {
                flyInDrops++;
            }
            return;
        }
        flyInIds[flyInCount] = wireId;
        flyInBodies[flyInCount] = body;
        flyInSeen[flyInCount] = false;
        flyInPendingReads[flyInCount] = 0;
        flyInCount++;
    }

    /**
     * Empty the fly-in watch at the round wrap
     * ({@link EngineCombatBinding#clearOwnedBodyRound}): it holds the outgoing round's engine bodies, and
     * wire ids recur across rounds. Every held body is released; the two counters survive.
     */
    void clearFlyInWatch() {
        java.util.Arrays.fill(flyInBodies, 0, flyInCount, null);
        flyInCount = 0;
    }

    /** Fly-in registrations dropped by a full watch since this binding was built (saturating). */
    public int flyInWatchDrops() {
        return flyInDrops;
    }

    /** Fly-in registrations whose body resolved null since this binding was built (saturating). */
    public int flyInWatchUnresolved() {
        return flyInUnresolved;
    }

    /** Retire watch slot {@code slot}: the last slot moves into it and the vacated last body is released. */
    private void retireFlyIn(int slot) {
        int last = --flyInCount;
        flyInIds[slot] = flyInIds[last];
        flyInBodies[slot] = flyInBodies[last];
        flyInSeen[slot] = flyInSeen[last];
        flyInPendingReads[slot] = flyInPendingReads[last];
        flyInBodies[last] = null;
    }

    boolean fireLockReadsBound() {
        return fireLockGetSystem != null && fireLockGetTravelDrive != null && fireLockGetPhaseCloak != null
                && fireLockShouldBlockCommands != null && fireLockGetSpec != null
                && fireLockIsFiringAllowed != null && fireLockGetBlockedCommands != null
                && fireLockBlockedKey != null;
    }

    /**
     * The UNION of the two refusals a human trigger passes — (a) the command
     * filter's refusal set holds the internal USE_SELECTED_GROUP (catches
     * API / hullmod blocks too), (b) vanilla's click gate for the ship system, the travel drive and
     * the phase cloak. A read that throws answers unlocked (counted, first one logged): a failed
     * read never silences a ship.
     */
    boolean fireLockedNow(Object ship) {
        if (ship == null) {
            return false;
        }
        try {
            if (fireLockGetBlockedCommands.invoke(ship) instanceof java.util.Collection<?> blocked
                    && blocked.contains(fireLockBlockedKey)) {
                return true;
            }
            return systemBlocksFiring(fireLockGetSystem.invoke(ship))
                    || systemBlocksFiring(fireLockGetTravelDrive.invoke(ship))
                    || systemBlocksFiring(fireLockGetPhaseCloak.invoke(ship));
        } catch (ReflectiveOperationException | RuntimeException e) {
            noteFireLockReadError(e);
            return false;
        }
    }

    /** The travel-drive clause alone (a hull with no drive — e.g. a drone — is false). */
    private boolean travelDriveBlocksFiring(Object ship) {
        try {
            return systemBlocksFiring(fireLockGetTravelDrive.invoke(ship));
        } catch (ReflectiveOperationException | RuntimeException e) {
            noteFireLockReadError(e);
            return false;
        }
    }

    /** Vanilla's click clause for one system: non-null, shouldBlockCommands(), !getSpec().isFiringAllowed(). */
    private boolean systemBlocksFiring(Object system) throws ReflectiveOperationException {
        if (system == null || !Boolean.TRUE.equals(fireLockShouldBlockCommands.invoke(system))) {
            return false;
        }
        Object spec = fireLockGetSpec.invoke(system);
        return spec != null && Boolean.FALSE.equals(fireLockIsFiringAllowed.invoke(spec));
    }

    /**
     * fire-lock reads that threw since this binding was built
     * (fail-open: each read answered unlocked) — SESSION-cumulative: the binding outlives a
     * round, so a later round's line re-prints an earlier round's throws. Round lines print it as
     * {@code fire_lock_read_errors=}; reader = the arena rig's R-LOCK INFO row (> 0 means a
     * failed R-LOCK is the READ, not the gate). Delete with {@code fire_lock_waits=}.
     */
    public int fireLockReadErrors() {
        return (int) Math.min(Integer.MAX_VALUE, fireLockReadErrors);
    }

    private void noteFireLockReadError(Exception e) {
        fireLockReadErrors++;
        if (fireLockReadErrors == 1L) {
            System.out.println("fire-lock read FAILED (tolerated: reads unlocked, further throws counted only) "
                    + e.getClass().getSimpleName());
        }
    }

    /** First credit-fence read throw logged (fail-closed; refusals count on the round line). */
    private boolean creditFenceReadErrorLogged;

    /**
     * The continuation-credit spend's stateless fence —
     * mount ordinal in range + the DECLARED muzzle within {@link PilotApplyState#ADOPT_MUZZLE_EPS}
     * of the weapon's LIVE location (the serve fence's own muzzle-eps, same constant)
     * + the DECLARED ray inside the weapon's live arc within
     * {@link PilotApplyState#ADOPT_ARC_TOL_DEG}, through {@link #declaredRayArcDistDeg} (the
     * serve fence's own far-point read, shared so the two can never drift). Fail-CLOSED: a
     * null ship/seam/weapon, an unreadable or non-finite location, a non-finite ray or arc
     * read, or a throw answers false (the decl
     * then falls through to the LOUD serve-time fence).
     */
    private boolean declaredRayInArcNow(Object ship, int mountIndex,
            float muzzleX, float muzzleY, float bearingDeg) {
        if (ship == null || shipGetAllWeapons == null || weaponDistanceFromArc == null
                || weaponGetLocation == null
                || vector2fCtor == null || !Float.isFinite(muzzleX) || !Float.isFinite(muzzleY)
                || !Float.isFinite(bearingDeg)) {
            return false;
        }
        try {
            Object raw = shipGetAllWeapons.invoke(ship);
            if (!(raw instanceof List<?> weapons) || mountIndex < 0 || mountIndex >= weapons.size()) {
                return false;
            }
            Object weapon = weapons.get(mountIndex);
            if (weapon == null) {
                return false;
            }
            // Muzzle fence: muzzle-eps against the LIVE weapon location, the serve
            // fence's own ADOPT_MUZZLE_EPS (one number) — without it a patched client picks any
            // muzzle whose far point lands in the arc. Fail-CLOSED on an unreadable location.
            Object mountLoc = weaponGetLocation.invoke(weapon);
            float dx = muzzleX - vectorComponentOrNaN(mountLoc, true);
            float dy = muzzleY - vectorComponentOrNaN(mountLoc, false);
            if (!Float.isFinite(dx) || !Float.isFinite(dy)
                    || dx * dx + dy * dy > PilotApplyState.ADOPT_MUZZLE_EPS * PilotApplyState.ADOPT_MUZZLE_EPS) {
                return false;
            }
            float arcDist = declaredRayArcDistDeg(weapon, muzzleX, muzzleY, bearingDeg);
            return Float.isFinite(arcDist) && arcDist <= PilotApplyState.ADOPT_ARC_TOL_DEG;
        } catch (Throwable t) {
            if (!creditFenceReadErrorLogged) {
                creditFenceReadErrorLogged = true;
                System.out.println("pilot-fire-decl credit-fence read-error err="
                        + t.getClass().getSimpleName()
                        + " (fail-closed: refusal counted in credit_fence_refused; logged once)");
            }
            return false;
        }
    }

    /**
     * The bearing read shared by the adopt serve fence and the continuation-credit fence: a far
     * point down the DECLARED ray ({@code muzzle + 1000·û(bearing)}) through the engine's own
     * {@code distanceFromArc} (the weaponsThatWouldBeFiredAtPoint read), so the answer
     * is angular off-arc degrees; a bearing outside the bound whose home is
     * {@link cc.starsector.server.runtime.AdoptServeRegistry#declaredBearingInBound} answers
     * positive infinity instead, so both fences refuse it (the adopt law as off-arc, the credit
     * fence as not finite).
     */
    private float declaredRayArcDistDeg(Object weapon, float muzzleX, float muzzleY, float bearingDeg)
            throws ReflectiveOperationException {
        // Refused BEFORE any trigonometry, never repaired. The far
        // point below is built in double radians while the engine turns a facing into a direction in
        // float radians without normalising it, so past the bound the line tested here would not be the
        // line the engine flies. NaN and both infinities are out of bound too.
        if (!cc.starsector.server.runtime.AdoptServeRegistry.declaredBearingInBound(bearingDeg)) {
            return Float.POSITIVE_INFINITY;
        }
        double brgRad = Math.toRadians(bearingDeg);
        Object farPoint = vector2fCtor.newInstance(
                muzzleX + (float) (1000.0 * Math.cos(brgRad)),
                muzzleY + (float) (1000.0 * Math.sin(brgRad)));
        return numberAsFloat(weaponDistanceFromArc.invoke(weapon, farPoint), "distanceFromArc");
    }

    /**
     * Resolve {@code WeaponAPI.isInBurst()} off the interface that declares
     * the binding's {@code getCooldownRemaining} handle (it IS WeaponAPI in production —
     * {@code RealEngineCombatBindingFactory}); null when the view is unbound or the method is
     * absent (logged once) — the futile belt then stands down.
     */
    private static Method resolveWeaponIsInBurst(Method cooldownHandle) {
        if (cooldownHandle == null) {
            return null;
        }
        try {
            return cooldownHandle.getDeclaringClass().getMethod("isInBurst");
        } catch (Throwable t) {
            System.out.println("pilot-fire-decl futile-belt off reason=isInBurst-unresolved err="
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The charge gate's production answer for one mount: may its declared shot be pre-paid now?
     * The weapon resolves exactly as {@link #mountDischargeableNow} resolves it (a null ship, a bad
     * index, an unbound handle or a non-list weapon read answers TRUE), then
     * {@link ChargeCadenceLedger#chargePaid} answers. A throw here answers TRUE and logs once per JVM:
     * a broken seam never wedges an honest player.
     */
    private boolean mountChargePaidNow(Object ship, int mountIndex) {
        if (ship == null || mountIndex < 0 || shipGetAllWeapons == null
                || weaponGetCooldownRemaining == null || weaponIsFiring == null) {
            return true;
        }
        try {
            Object raw = shipGetAllWeapons.invoke(ship);
            if (!(raw instanceof List<?> weapons) || mountIndex >= weapons.size()) {
                return true;
            }
            return chargeLedger.chargePaid(weapons.get(mountIndex));
        } catch (Throwable t) {
            chargeLedgerFault("gate-weapon", t);
            return true;
        }
    }

    /**
     * The ledger's once-a-step tick: the serve's step calls it BEFORE its apply loop, so before any
     * charge gate read, pre-pay or ray post of the step; sim thread only.
     */
    void chargeLedgerTick(long simTick, float stepAmount) {
        chargeLedger.tick(simTick, stepAmount);
    }

    /** The ledger's cumulative round-line tokens (they start with a space): see {@link ChargeCadenceLedger#tokens}. */
    String chargeLedgerTokens() {
        return chargeLedger.tokens();
    }

    /**
     * The charge ledger's slack mode, read once per lane at construction: {@code shadow} (the default)
     * computes and counts the slack while the credit alone gates, so no fire decision moves; {@code gate}
     * ANDs the slack into the charge gate. An unknown value THROWS naming the key, so a typo fails the
     * boot instead of silently picking a mode.
     */
    static boolean chargeBlockGateOn() {
        String mode = ServerConfig.resolve(
                "cc.server.chargeBlockGate", "CC_SERVER_CHARGE_BLOCK_GATE", "server.chargeBlockGate", "shadow");
        return switch (mode) {
            case "shadow" -> false;
            case "gate" -> true;
            default -> throw new IllegalArgumentException(
                    "cc.server.chargeBlockGate must be 'shadow' or 'gate'; got '" + mode + "'");
        };
    }

    /** One bounded row per read name per JVM (the read name + the exception's SimpleName, its cause's for a wrapped one). */
    private static void chargeLedgerFault(String read, Throwable t) {
        if (CHARGE_LEDGER_FAULTS_LOGGED.add(read)) {
            Throwable shown = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null
                    ? t.getCause() : t;
            System.out.println("charge-ledger read-fault read=" + read + " err=" + shown.getClass().getSimpleName()
                    + " fail=open logged=once");
        }
    }

    /**
     * The charge-cadence ledger's live engine reads ({@link ChargeCadenceLedger.Reads}), through the
     * public combat API. The extra handles resolve ONCE, off the interface that declares the
     * binding's {@code isFiring} handle (WeaponAPI in production): {@code getShip} / {@code getType}
     * there, {@code getMutableStats} / {@code isAlive} / {@code isHulk} on its ship type, the three
     * RoF mults + {@code getTimeMult} on the stats type, {@code getModifiedValue} on the stat type,
     * then {@code isForceNoFireOneFrame} on the weapon type and {@code getState} on the return type of
     * the binding's ship {@code getSystem} handle (looked up last, so an earlier miss stays the one row).
     * A null base leaves them quietly null; a failed lookup on a present base logs ONE row.
     *
     * <p>Fail direction (the ledger's law: a broken seam OPENS the gate AND counts): every read but
     * {@code burstSize} THROWS on a failure, so the ledger drops that weapon's entry (full credit)
     * and counts {@code chg_faults}; {@code rof} / {@code timeMult} also log one row per read name
     * per JVM. No read answers a guess: a mult read as 1 NARROWS the gate for an honest player under
     * an RoF or time-mult buff, a broken {@code isFiring} read as idle credits a machine that may be
     * firing, and a chargeTime read as "nothing to gate" opens it uncounted.
     *{@code burstSize} answers 1: it only
     * sizes the serve-frame correction.
     *
     * <p>{@code fireBlocked} fails the OPPOSITE way: it THROWS on an unresolved handle, a reflective
     * failure, a null ship or flux tracker, a non-boolean flag or a non-enum system state, and the
     * ledger answers NOT blocked and counts {@code chg_block_faults}; it never drops the entry. A null
     * system is no system: not blocked, no fault. It reads only the states that ABORT a running
     * chargeup: the ship overloaded or venting, the weapon disabled, a ship system's forced idle. The
     * states that KEEP the chargeup are out of the read (phase / cloak, the bare force-no-fire flag,
     * flux short, no ammo): they stay the credit's idle gap, the slack crediting their steps like any
     * idle step.
     *
     * <p>The forced idle has no getter ({@code forceIdle} is a void command), so it reads as the
     * weapon's force-no-fire flag AND its ship's system in state {@code IN}: vanilla's one
     * {@code forceIdle} caller sets the flag beside it in that state, while a system that sets the flag
     * ALONE keeps the chargeup (Lidar Array in ACTIVE / OUT, Fragment Volley in ACTIVE), so neither the
     * flag alone nor the state alone reads blocked.
     * The flag lives one frame yet is up at the ledger's read:
     * the ship's advance runs its weapons (whose advance clears the flag first) BEFORE its system,
     * whose advance steps its state and then runs the script that sets the flag for that state, and
     * the serve reads the ledger before the next engine frame.
     *
     *
     *
     * <p>The RoF mult mirrors the engine weapon's own pick: the weapon's spec type selects the
     * ballistic / energy / missile mult off its ship's stats, any other type reads 1.
     *
     *
     */
    private final class LedgerReads implements ChargeCadenceLedger.Reads {
        private final Method weaponGetShip;
        private final Method weaponGetType;
        private final Method shipGetMutableStats;
        private final Method shipIsAlive;
        private final Method shipIsHulk;
        private final Method statsBallisticRof;
        private final Method statsEnergyRof;
        private final Method statsMissileRof;
        private final Method statsTimeMult;
        private final Method statGetModifiedValue;
        private final Method weaponIsForceNoFire;
        private final Method systemGetState;
        private String firstMiss;
        private String firstMissErr;

        LedgerReads(Method isFiringHandle) {
            Class<?> weaponApi = isFiringHandle == null ? null : isFiringHandle.getDeclaringClass();
            weaponGetShip = look(weaponApi, "getShip");
            weaponGetType = look(weaponApi, "getType");
            Class<?> shipApi = returnTypeOrNull(weaponGetShip);
            shipGetMutableStats = look(shipApi, "getMutableStats");
            shipIsAlive = look(shipApi, "isAlive");
            shipIsHulk = look(shipApi, "isHulk");
            Class<?> statsApi = returnTypeOrNull(shipGetMutableStats);
            statsBallisticRof = look(statsApi, "getBallisticRoFMult");
            statsEnergyRof = look(statsApi, "getEnergyRoFMult");
            statsMissileRof = look(statsApi, "getMissileRoFMult");
            statsTimeMult = look(statsApi, "getTimeMult");
            statGetModifiedValue = look(returnTypeOrNull(statsTimeMult), "getModifiedValue");
            weaponIsForceNoFire = look(weaponApi, "isForceNoFireOneFrame");
            systemGetState = look(returnTypeOrNull(fireLockGetSystem), "getState");
            if (firstMiss != null) {
                System.out.println("charge-ledger reads-unresolved first=" + firstMiss + " err=" + firstMissErr
                        + " fail=open");
            }
        }

        private Method look(Class<?> owner, String name) {
            if (owner == null) {
                return null;
            }
            try {
                return owner.getMethod(name);
            } catch (Throwable t) {
                if (firstMiss == null) {
                    firstMiss = name;
                    firstMissErr = t.getClass().getSimpleName();
                }
                return null;
            }
        }

        private Class<?> returnTypeOrNull(Method m) {
            return m == null ? null : m.getReturnType();
        }

        private boolean readBoolean(Method handle, Object target, String read) {
            if (handle == null) {
                throw new IllegalStateException(read + "-unresolved");
            }
            Object raw;
            try {
                raw = handle.invoke(target);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(read + "-threw", e);
            }
            if (raw instanceof Boolean b) {
                return b;
            }
            throw new IllegalStateException(read + "-non-boolean");
        }

        /** A stat's modified value; non-finite or {@code <= 0} reads 1. An unresolved handle or a non-number THROWS. */
        private float statMult(Method stat, Object stats, String read) throws ReflectiveOperationException {
            if (stat == null || statGetModifiedValue == null) {
                throw new IllegalStateException(read + "-stat-unresolved");
            }
            if (!(statGetModifiedValue.invoke(stat.invoke(stats)) instanceof Number n)) {
                throw new IllegalStateException(read + "-non-number");
            }
            float f = n.floatValue();
            return f > 0f && Float.isFinite(f) ? f : 1f;
        }

        @Override
        public boolean firing(Object weapon) {
            return readBoolean(weaponIsFiring, weapon, "isFiring");
        }

        @Override
        public float chargeTime(Object weapon) {
            return WeaponChargeupPreAdvance.liveChargeTimeOrThrow(weapon);
        }

        @Override
        public float rof(Object weapon) {
            if (weaponGetShip == null || weaponGetType == null || shipGetMutableStats == null) {
                throw new IllegalStateException("rof-unresolved");
            }
            try {
                if (!(weaponGetType.invoke(weapon) instanceof Enum<?> type)) {
                    throw new IllegalStateException("rof-type-non-enum");
                }
                Method mult;
                switch (type.name()) {
                    case "BALLISTIC" -> mult = statsBallisticRof;
                    case "ENERGY" -> mult = statsEnergyRof;
                    case "MISSILE" -> mult = statsMissileRof;
                    default -> {
                        return 1f; // the engine's default branch: any other type fires at mult 1
                    }
                }
                return statMult(mult, shipGetMutableStats.invoke(weaponGetShip.invoke(weapon)), "rof");
            } catch (Throwable t) {
                chargeLedgerFault("rof", t);
                throw new IllegalStateException("rof-unreadable", t);
            }
        }

        @Override
        public float timeMult(Object ship) {
            if (shipGetMutableStats == null) {
                throw new IllegalStateException("timeMult-unresolved");
            }
            try {
                return statMult(statsTimeMult, shipGetMutableStats.invoke(ship), "timeMult");
            } catch (Throwable t) {
                chargeLedgerFault("timeMult", t);
                throw new IllegalStateException("timeMult-unreadable", t);
            }
        }

        @Override
        public boolean alive(Object ship) {
            return readBoolean(shipIsAlive, ship, "isAlive") && !readBoolean(shipIsHulk, ship, "isHulk");
        }

        /**
         * The weapon's own engine refuses its trigger on the step about to run, for a state that aborts
         * a running chargeup (the class doc's list). Every handle is checked first, so one unresolved
         * handle faults every read, never only the reads that reach it; the flag is read before the
         * system, so the common read costs no system call.
         */
        @Override
        public boolean fireBlocked(Object weapon) {
            if (weaponGetShip == null || shipGetFluxTracker == null || fluxIsOverloaded == null
                    || fluxIsVenting == null || weaponIsDisabled == null || weaponIsForceNoFire == null
                    || fireLockGetSystem == null || systemGetState == null) {
                throw new IllegalStateException("fireBlocked-unresolved");
            }
            Object ship = readNonNull(weaponGetShip, weapon, "getShip");
            Object tracker = readNonNull(shipGetFluxTracker, ship, "getFluxTracker");
            if (readBoolean(fluxIsOverloaded, tracker, "isOverloaded")
                    || readBoolean(fluxIsVenting, tracker, "isVenting")
                    || readBoolean(weaponIsDisabled, weapon, "isDisabled")) {
                return true;
            }
            if (!readBoolean(weaponIsForceNoFire, weapon, "isForceNoFireOneFrame")) {
                return false;
            }
            Object system = readObject(fireLockGetSystem, ship, "getSystem");
            if (system == null) {
                return false; // no ship system, so no forced idle: not a fault
            }
            if (!(readObject(systemGetState, system, "getState") instanceof Enum<?> state)) {
                throw new IllegalStateException("getState-non-enum");
            }
            return "IN".equals(state.name());
        }

        /** One reflective read; a reflective failure THROWS (the calling read's fail direction applies). */
        private Object readObject(Method handle, Object target, String read) {
            try {
                return handle.invoke(target);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(read + "-threw", e);
            }
        }

        private Object readNonNull(Method handle, Object target, String read) {
            Object value = readObject(handle, target, read);
            if (value == null) {
                throw new IllegalStateException(read + "-null");
            }
            return value;
        }

        @Override
        public boolean birthSeen(Object ship, int mountIndex) {
            return !cc.starsector.server.runtime.FireBirthSink.enabled()
                    || !cc.starsector.server.runtime.AdoptServeRegistry.pendingFor(ship, mountIndex);
        }

        @Override
        public int burstSize(Object weapon) {
            if (weaponGetSpec == null || projectileWeaponSpecApi == null || projSpecGetBurstSize == null) {
                return 1;
            }
            try {
                Object spec = weaponGetSpec.invoke(weapon);
                if (!projectileWeaponSpecApi.isInstance(spec)) {
                    return 1;
                }
                return projSpecGetBurstSize.invoke(spec) instanceof Integer n ? Math.max(1, n) : 1;
            } catch (Throwable t) {
                chargeLedgerFault("burstSize", t);
                return 1;
            }
        }
    }

    /** The live weapon at this mount ordinal, or null. */
    private Object weaponAtMountOrNull(Object ship, int mountIndex) throws ReflectiveOperationException {
        if (ship == null || mountIndex < 0 || shipGetAllWeapons == null) {
            return null;
        }
        Object raw = shipGetAllWeapons.invoke(ship);
        if (!(raw instanceof List<?> weapons) || mountIndex >= weapons.size()) {
            return null;
        }
        return weapons.get(mountIndex);
    }

    /**
     * Live {@code getCooldownRemaining()} seconds at this mount, NaN on any
     * unreadable seam (fail-open: the futile belt never fires). A missing isInBurst handle
     * also answers NaN — without the burst read the cooldown sawtooth in a burst gap
     * would look like a clock.
     */
    private float mountCooldownRemainingSecNow(Object ship, int mountIndex) {
        if (weaponGetCooldownRemaining == null || weaponIsInBurst == null) {
            return Float.NaN;
        }
        try {
            Object weapon = weaponAtMountOrNull(ship, mountIndex);
            if (weapon == null) {
                return Float.NaN;
            }
            return numberAsFloat(weaponGetCooldownRemaining.invoke(weapon), "getCooldownRemaining");
        } catch (Throwable t) {
            noteFutileProbeReadError(t);
            return Float.NaN;
        }
    }

    /**
     * Live {@code WeaponAPI.isInBurst()} at this mount. NOT
     * {@code isFiring()}: that reads the tracker's non-idle state,
     * which stays true through the whole CHARGEDOWN — exactly the orphan's 8.75 s window — so
     * it would disarm the belt where it is needed; {@code isInBurst}
     * is true only while burst shots are still due. Unreadable =
     * true (stand down: never call a head futile on a failed read).
     */
    private boolean mountInBurstNow(Object ship, int mountIndex) {
        if (weaponIsInBurst == null) {
            return true;
        }
        try {
            Object weapon = weaponAtMountOrNull(ship, mountIndex);
            if (weapon == null) {
                return true;
            }
            return !Boolean.FALSE.equals(asBoolean(weaponIsInBurst.invoke(weapon)));
        } catch (Throwable t) {
            noteFutileProbeReadError(t);
            return true;
        }
    }

    /** Count a probe read throw; log the first. */
    private void noteFutileProbeReadError(Throwable t) {
        futileProbeReadErrors++;
        if (futileProbeReadErrors == 1) {
            System.out.println("pilot-fire-decl futile-probe read-error n=1 err="
                    + t.getClass().getSimpleName() + " (fail-open; further errors counted only)");
        }
    }

    /**
     * Whether the weapon at this mount ordinal could BEGIN a discharge if FIRE were pressed this
     * tick — the engine's own press gate, mirrored read-only (trigger dispatch;
     * weapon pre-gates ammo/disabled; tracker
     * — a press in CHARGEDOWN starts nothing and {@code isFiring()} is
     * true through CHARGEUP/ACTIVE/CHARGEDOWN; flux hard cap + overload/vent;
     * the arc gate — the group dispatch fires a member
     * only when the aim point is in its LIVE arc, {@code weaponsThatWouldBeFiredAtPoint}
     * + {@code distanceFromArc==0}, so an
     * out-of-arc named mount is refused via {@code WeaponAPI.distanceFromArc(aim) > 0} — a live
     * per-tick read, NEVER static hull-arc data: recorded forensics showed static arcs
     * mis-verdict swept aims). Every unreadable seam ANSWERS TRUE (press — the
     * pre-probe path): the gate may only withhold a press it can prove futile, so a degraded
     * view can never silence a ship. Skipped edge gates (forceDisabled / forceNoFireOneFrame /
     * NO_MANUAL_FIRE / phase-cloak-charging) fail toward pressing too — the engine still
     * refuses the discharge; the strobe collapse only needs the dominant blockers.
     */
    /** W3-M measure: arc-branch refusals (aggregate across seats), throttled log. */
    private int fireArcRefusals;

    private boolean mountDischargeableNow(Object ship, int mountIndex,
            float aimWorldX, float aimWorldY) {
        if (ship == null || mountIndex < 0 || shipGetAllWeapons == null
                || weaponGetCooldownRemaining == null || weaponIsFiring == null) {
            return true;
        }
        try {
            Object raw = shipGetAllWeapons.invoke(ship);
            if (!(raw instanceof List<?> weapons) || mountIndex >= weapons.size()) {
                return true;
            }
            Object weapon = weapons.get(mountIndex);
            if (weaponDistanceFromArc != null && vector2fCtor != null
                    && Float.isFinite(aimWorldX) && Float.isFinite(aimWorldY)) {
                Object aimPoint = vector2fCtor.newInstance(aimWorldX, aimWorldY);
                float arcDist = numberAsFloat(
                        weaponDistanceFromArc.invoke(weapon, aimPoint), "distanceFromArc");
                if (!Float.isNaN(arcDist) && arcDist > 0f) {
                    // The engine's own dispatch refuses this mount at this aim —
                    // pressing would only strobe the group's in-arc mounts (the strobe tails a recorded run showed).
                    // W3-M MEASURE (bounded, ≤1 line/5s sustained): rank-1 vs
                    // rank-3/4 disambiguation for the ridden-drone pressless-expiry class —
                    // arc-refusals ≈ expired ⇒ the pre-adjudicated escalation
                    // is the fix lane; ≈0 ⇒ look at mask convergence/targets.
                    fireArcRefusals++;
                    if (fireArcRefusals == 1 || fireArcRefusals % 300 == 0) {
                        System.out.println("fire-press arc-refusal n=" + fireArcRefusals
                                + " mount=" + mountIndex + " arcDist=" + arcDist);
                    }
                    return false;
                }
            }
            if (numberAsFloat(weaponGetCooldownRemaining.invoke(weapon), "getCooldownRemaining") > 0f) {
                return false; // CHARGEDOWN — the one state where a press starts nothing
            }
            if (Boolean.TRUE.equals(asBoolean(weaponIsFiring.invoke(weapon)))) {
                return false; // CHARGEUP/ACTIVE/burst — cycle committed; a re-press only strobes the group
            }
            if (weaponIsDisabled != null
                    && Boolean.TRUE.equals(asBoolean(weaponIsDisabled.invoke(weapon)))) {
                return false;
            }
            if (weaponUsesAmmo != null && weaponGetAmmo != null
                    && Boolean.TRUE.equals(asBoolean(weaponUsesAmmo.invoke(weapon)))
                    && numberAsFloat(weaponGetAmmo.invoke(weapon), "getAmmo") <= 0f) {
                return false;
            }
            if (shipGetFluxTracker != null) {
                Object tracker = shipGetFluxTracker.invoke(ship);
                if (tracker != null) {
                    if (fluxIsOverloaded != null
                            && Boolean.TRUE.equals(asBoolean(fluxIsOverloaded.invoke(tracker)))) {
                        return false;
                    }
                    if (fluxIsVenting != null
                            && Boolean.TRUE.equals(asBoolean(fluxIsVenting.invoke(tracker)))) {
                        return false;
                    }
                    if (weaponGetFluxCostToFire != null && fluxGetCurrFlux != null
                            && fluxGetMaxFlux != null) {
                        float cost = numberAsFloat(
                                weaponGetFluxCostToFire.invoke(weapon), "getFluxCostToFire");
                        float curr = numberAsFloat(fluxGetCurrFlux.invoke(tracker), "getCurrFlux");
                        float max = numberAsFloat(fluxGetMaxFlux.invoke(tracker), "getMaxFlux");
                        if (!Float.isNaN(cost) && !Float.isNaN(curr) && !Float.isNaN(max)
                                && max - curr < cost) {
                            return false; // flux hard cap: the engine refuses the shot
                        }
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            return true; // unreadable = press — never silence a ship on a failed read
        }
    }

    /**
     * Whether ANY member mount of this (server-space) weapon group
     * could begin a discharge this tick at the pilot's carried aim — the decl-recency belt's
     * decl-capability oracle ({@link PilotApplyState#noteClassSHeldTick}). Reuses the
     * press gate verbatim ({@link #mountDischargeableNow}: live cooldown/isFiring/disabled/
     * ammo/overload/vent/flux-headroom + the live-arc term), so the belt's verdict of
     * "this silence is unexplained" is exactly the engine's own "a press now would discharge".
     * Called only on held-trigger ticks of the held-excluded routed shape (empty FIFO,
     * selected group class-S — by that gate every member is non-demoted class-S, so plain
     * group membership is the only filter) and short-circuits on the first capable mount.
     * {@code false} (freeze) is answered ONLY on positive proof: ≥1 member mount was
     * enumerated and EVERY one refused. Anything less — unbound seams, an unreadable weapons
     * list, zero enumerable members (a live read contradicting the resolver's class-S verdict,
     * e.g. a fake/degraded world) — answers {@code true} (capable): the belt then keeps its
     * original reach, fail-open toward the loud held revert, never toward a frozen
     * fail-safe.
     */
    boolean selectedClassSGroupDischargeable(Object ship, int groupOrdinal,
            float aimWorldX, float aimWorldY) {
        if (ship == null || groupOrdinal < 0 || shipGetAllWeapons == null
                || shipGetWeaponGroupFor == null || shipGetWeaponGroupsCopy == null) {
            return true; // unreadable = capable — the belt keeps its original reach
        }
        try {
            Object raw = shipGetAllWeapons.invoke(ship);
            if (!(raw instanceof List<?> weapons)) {
                return true;
            }
            boolean memberFound = false;
            for (int mount = 0; mount < weapons.size(); mount++) {
                if (groupOrdinalForMountOnShip(ship, mount) != groupOrdinal) {
                    continue;
                }
                memberFound = true;
                if (mountDischargeableNow(ship, mount, aimWorldX, aimWorldY)) {
                    return true;
                }
            }
            return !memberFound;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * The production {@link PilotApplyState.MountFireDriver} — the OPTION-A
     * adopt serve (a scoped force-fire exception). Cache-free
     * per-call wire-id lookup like {@link #mountReadinessProbeForShip}; the driver holds the
     * seat's wire id and nothing else. Fake bindings leave the seams unbound, so every
     * ray head rejects {@code adopt-seam} LOUD — the adopt lane is fail-CLOSED end to end,
     * deliberately unlike the press path's fail-open law (a guessed press only wastes a press;
     * a guessed FORCED fire would be a server-minted shot the client never committed).
     */
    public PilotApplyState.MountFireDriver mountFireDriverForShip(final long shipId) {
        return new SeatFireDriver(shipId);
    }

    /**
     * The production driver as a named class, because the
     * seam has two forms and a lambda carries one. The form without track values serves with
     * none (arrival not known, echo 0, the age cap alone); either way the posted ray names its
     * seat. {@code shipId} is the seat's wire id, above 0 for a hull holder.
     */
    private final class SeatFireDriver implements PilotApplyState.MountFireDriver {
        private final long shipId;

        SeatFireDriver(long shipId) {
            this.shipId = shipId;
        }

        @Override
        public String forceFireNamedMount(long simTick,
                cc.starsector.server.runtime.FireDischargeDeclaration head) {
            return forceFireNamedMount(simTick, head, -1L, 0, Long.MIN_VALUE);
        }

        @Override
        public String forceFireNamedMount(long simTick,
                cc.starsector.server.runtime.FireDischargeDeclaration head,
                long arrivalTick, int echoMaxTicks, long oldestTick) {
            return adoptForceFireNamedMount(shipForWireIdOrNull(shipId), simTick, head,
                    shipId, arrivalTick, echoMaxTicks, oldestTick);
        }
    }

    /**
     * Validate + serve one ray-carrying declaration by force-firing its NAMED mount
     * ({@code WeaponAPI.setForceFireOneFrame(true)} — engine consume is one-shot self-clearing
     * with ammo/cooldown/flux gates preserved, so S1
     * resource authority survives for flux / ammo / cooldown; an engine-refused force-fire leaves
     * the head pending for the ε-clock retry. The chargeup is pre-paid below and its rate is held
     * by {@link ChargeCadenceLedger}: a pre-paid chargeup must be covered by idle time the weapon's
     * own machine spent, so a declared stream cannot skip chargeups).
     * Returns {@code null} = force-fire issued + ray posted to
     * {@link cc.starsector.server.runtime.AdoptServeRegistry} for the in-callback newborn
     * re-pose; else the LOUD reject reason ({@code adopt-range/adopt-eps/adopt-arc/adopt-speed/
     * adopt-seam}) — fail-CLOSED including every unreadable seam.
     * The tick-based per-mount rate cap ({@code adopt-rate}) is RETIRED — the
     * engine's own cooldown gate on a force-fire (the engine's force-fire consume keeps
     * {@code getCooldownRemaining} authority) plus the readiness probe ARE the physical REFIRE
     * floor (the chargeup is pre-paid, so its rate is the {@link ChargeCadenceLedger}'s); a spec-derived tick cap sat ABOVE the live floor under ROF stat mults (Accelerated
     * Ammo Feeder 2× · armoredweapons S-mod 1.1× ⇒ 55-tick volleys vs a 60-tick cap) and
     * dropped REAL volleys LOUD ({@code adopt_rejects=52(adopt-rate:52)}), the
     * HVEL desync seed.
     * The ray is posted with {@code seatWireId} (the seat's
     * wire id, above 0 for a hull holder) and the caller's three track values, which only the
     * birth's hop gate reads; none of the four moves this method's verdict.
     */
    private String adoptForceFireNamedMount(Object ship, long simTick,
            cc.starsector.server.runtime.FireDischargeDeclaration head,
            long seatWireId, long arrivalTick, int echoMaxTicks, long oldestTick) {
        if (ship == null || shipGetAllWeapons == null || weaponGetLocation == null
                || weaponSetForceFireOneFrame == null || weaponDistanceFromArc == null
                || vector2fCtor == null) {
            return "adopt-seam";
        }
        try {
            Object raw = shipGetAllWeapons.invoke(ship);
            if (!(raw instanceof List<?> weapons)) {
                return "adopt-seam";
            }
            int mount = head.mountIndex();
            if (mount < 0 || mount >= weapons.size()) {
                return "adopt-range";
            }
            Object weapon = weapons.get(mount);
            Object mountLoc = weaponGetLocation.invoke(weapon);
            float wx = vectorComponentOrNaN(mountLoc, true);
            float wy = vectorComponentOrNaN(mountLoc, false);
            // Bearing check rides the engine's own arc predicate: a far point down the DECLARED
            // ray (muzzle + 1000·û(bearing)) through distanceFromArc — the
            // weaponsThatWouldBeFiredAtPoint read, so tolerance is angular off-arc degrees.
            // One shared helper with the credit fence (never two reads).
            float arcDist = declaredRayArcDistDeg(weapon, head.muzzleX(), head.muzzleY(),
                    head.bearingDeg());
            // Fold: the mount's stat-modified muzzle speed — the exact value the
            // engine's ballistic spawn composes with shooter velocity (the GPEE-v2 read idiom
            // above). Unbound handle / non-finite read stays NaN ⇒ adopt-seam (fail-CLOSED).
            float specSpeed = Float.NaN;
            if (weaponGetProjectileSpeed != null) {
                Object specSpeedRaw = weaponGetProjectileSpeed.invoke(weapon);
                if (specSpeedRaw instanceof Number n && Float.isFinite(n.floatValue())) {
                    specSpeed = n.floatValue();
                }
            }
            boolean projectileSpec = adoptProjectileSpecReadable(weapon);
            String reason = PilotApplyState.adoptValidationFailure(mount, weapons.size(),
                    Float.isNaN(wx) ? Float.NaN : head.muzzleX() - wx,
                    Float.isNaN(wy) ? Float.NaN : head.muzzleY() - wy,
                    arcDist, head.speed(), specSpeed, projectileSpec);
            if (reason != null) {
                return reason;
            }
            weaponSetForceFireOneFrame.invoke(weapon, Boolean.TRUE);
            // Chargeup pre-pay: the client already RAN this
            // weapon's chargeup before it declared — pre-pay it on the engine's own state machine
            // so the forced fire discharges on this advance like a chargeup-0 gun (a live test
            // measured +16-19 ticks for a 0.25-s gun vs +4-5 for chargeup-0). Fail-closed inside:
            // UNBOUND = one loud row and the lane behaves as before; never throws. A positive pre-pay
            // is booked on the charge-cadence ledger BEFORE the ray post below (the next tick's birth
            // read sees the post); onPrepaid never throws.
            float paid = WeaponChargeupPreAdvance.preAdvance(weapon, weaponGetSpec, head.shipId(), mount);
            if (paid > 0f) {
                chargeLedger.onPrepaid(weapon, ship, mount, paid);
            }
            // PDCL v5: the posted ray is the SHIP-frame launch ray (fired
            // bearing + relative launch speed) — the emitter composes the newborn's velocity as
            // serverShipVel + speed·û(bearing). The sub-floor server recompose is
            // RETIRED: the client owns the degenerate-read recompose, and a Salamander's honest
            // relative speed IS 50.0 (float noise below the old floor would have re-posed it at
            // |shipVel + 400·û|).
            cc.starsector.server.runtime.AdoptServeRegistry.post(ship, mount,
                    head.muzzleX(), head.muzzleY(), head.bearingDeg(), head.speed(), simTick,
                    seatWireId, head.clientTick(), arrivalTick, echoMaxTicks, oldestTick);
            return null;
        } catch (Throwable t) {
            return "adopt-seam"; // fail-CLOSED: an unreadable seam never serves a forced shot
        }
    }

    /**
     * class-S fence input: whether this mount's spec reads as a
     * PROJECTILE weapon spec — beam / non-projectile specs (outside the class-S fence) and
     * every unreadable seam answer false ⇒ {@code adopt-seam}. This read used to also derive
     * the tick-based per-mount rate cap ({@code 0.5 · tps · refireDelay}); that cap is RETIRED
     * (it ignored live ROF stat mults and rejected real volleys — the engine's cooldown
     * gate is the floor), so only the fence half survives.
     */
    private boolean adoptProjectileSpecReadable(Object weapon) {
        try {
            if (weaponGetSpec == null || weaponSpecIsBeam == null || projectileWeaponSpecApi == null) {
                return false;
            }
            Object spec = weaponGetSpec.invoke(weapon);
            return spec != null && weaponSpecIsBeam.invoke(spec) instanceof Boolean beam && !beam
                    && projectileWeaponSpecApi.isInstance(spec);
        } catch (Throwable t) {
            return false;
        }
    }

    private Method vectorGetX; // lazy: resolved from the first weapon-location object
    private Method vectorGetY; // (ReadableVector2f.getX/getY — lwjgl is not a compile-time dep here)

    private float vectorComponentOrNaN(Object vec, boolean xAxis) {
        if (vec == null) {
            return Float.NaN;
        }
        try {
            if (vectorGetX == null || vectorGetY == null) {
                vectorGetX = vec.getClass().getMethod("getX");
                vectorGetY = vec.getClass().getMethod("getY");
            }
            Object raw = (xAxis ? vectorGetX : vectorGetY).invoke(vec);
            return raw instanceof Number n ? n.floatValue() : Float.NaN;
        } catch (Throwable t) {
            return Float.NaN; // NaN rides to adoptValidationFailure ⇒ adopt-seam (fail-CLOSED)
        }
    }

    /**
     * Single classification read (BASE spec only, never live stats — law javadoc at
     * {@link #fireClassResolverForShip}): the S/H verdict for one weapon, or null when a seam
     * is unbound or a read fails (callers treat null as H-uncached / '?' in the snapshot).
     * Outer so the repoint snapshot classifies UNCACHED through the exact
     * predicate the resolver caches.
     */
    private Boolean classifyWeaponClassSOrNull(Object weapon, double rateMax,
            Map<String, cc.starsector.server.runtime.FireClassLaw.FireClass> overrides)
            throws Exception {
        if (weapon == null || weaponGetSpec == null || weaponSpecIsBeam == null
                || weaponSpecGetWeaponId == null || projectileWeaponSpecApi == null
                || projSpecGetRefireDelay == null || projSpecGetBurstSize == null
                || projSpecGetBurstDelay == null) {
            return null;
        }
        Object spec = weaponGetSpec.invoke(weapon);
        if (spec == null) {
            return null;
        }
        Object weaponIdRaw = weaponSpecGetWeaponId.invoke(spec);
        String weaponId = weaponIdRaw instanceof String id ? id : null;
        Object beamRaw = weaponSpecIsBeam.invoke(spec);
        if (!(beamRaw instanceof Boolean beam)) {
            return null;
        }
        // Non-beam, non-projectile spec (unexpected sibling) rides INF ⇒ H fail-safe;
        // an override still wins inside classify() — including over the beam exclusion.
        double rate = Double.POSITIVE_INFINITY;
        if (!beam && projectileWeaponSpecApi.isInstance(spec)) {
            Object burstRaw = projSpecGetBurstSize.invoke(spec);
            Object refireRaw = projSpecGetRefireDelay.invoke(spec);
            Object burstDelayRaw = projSpecGetBurstDelay.invoke(spec);
            if (!(burstRaw instanceof Integer burst) || !(refireRaw instanceof Float refire)
                    || !(burstDelayRaw instanceof Float burstDelay)) {
                return null;
            }
            rate = cc.starsector.server.runtime.FireClassLaw.sustainedRate(
                    burst, refire, burstDelay);
        }
        return cc.starsector.server.runtime.FireClassLaw.classify(
                weaponId, beam, rate, rateMax, overrides)
                == cc.starsector.server.runtime.FireClassLaw.FireClass.S;
    }

    /**
     * Repoint probe: one-line UNCACHED class snapshot
     * of the hull behind this wire id — {@code m<ordinal>=<weaponId>:g<group>:<S|H|?>} per
     * mount plus the live selected-group ordinal. Forensics read it against the client's decl
     * stream: a post-rebind flood on a mount whose snapshot verdict is honest-S means the
     * CLIENT's ordinal maps a DIFFERENT weapon (mount-ordinal skew), not a stale server
     * verdict. Deliberately bypasses the resolver: at the round-wrap repoint edge the fresh
     * hull first exists at the next stepped tick, and reading through the fresh resolver
     * there would warm its caches with the DYING hull's verdicts — the very staleness this bypass
     * removes. Read-fails degrade to '?' fields; the snapshot never kills the repoint path.
     */
    public String fireClassSnapshotForShip(long shipId, double rateMax,
            Map<String, cc.starsector.server.runtime.FireClassLaw.FireClass> overrides) {
        Object ship = shipForWireIdOrNull(shipId);
        if (ship == null || shipGetAllWeapons == null) {
            return "ship=unresolved";
        }
        try {
            Object raw = invoke(shipGetAllWeapons, ship, "ShipAPI.getAllWeapons");
            if (!(raw instanceof List<?> weapons)) {
                return "weapons=unreadable";
            }
            StringBuilder line = new StringBuilder("sel=g")
                    .append(selectedGroupOrdinalOnShip(ship));
            for (int mount = 0; mount < weapons.size(); mount++) {
                String weaponId = "?";
                String cls = "?";
                try {
                    Object spec = weaponGetSpec == null ? null
                            : weaponGetSpec.invoke(weapons.get(mount));
                    Object idRaw = spec == null || weaponSpecGetWeaponId == null ? null
                            : weaponSpecGetWeaponId.invoke(spec);
                    if (idRaw instanceof String id) {
                        weaponId = id;
                    }
                    Boolean s = classifyWeaponClassSOrNull(weapons.get(mount), rateMax, overrides);
                    cls = s == null ? "?" : (s ? "S" : "H");
                } catch (Throwable t) {
                    // '?' stands — one unreadable mount never drops the whole snapshot
                }
                line.append(" m").append(mount).append('=').append(weaponId)
                        .append(":g").append(groupOrdinalForMountOnShip(ship, mount))
                        .append(':').append(cls);
            }
            return line.toString();
        } catch (Throwable t) {
            return "snapshot=failed";
        }
    }

    /**
     * The {@link DeclaredShotPad} eligibility read behind
     * {@code declPadGroupForMount}: the mount's SERVER group ordinal iff the mount sits in a weapon
     * group (a system-slot weapon has none ⇒ -1), the group is not ALTERNATING (the existing
     * dwell-advance handles, {@link EngineReflectionBinding#groupIsAlternatingOrNull}), EVERY
     * member carries the declared mount's weapon id, and that weapon's BASE spec is non-beam,
     * a {@code ProjectileWeaponSpecAPI} with burst size {@code <= 1} and chargeup 0 (members
     * share the id, so one spec read decides for all). -1 = definitely ineligible (cacheable);
     * null = a handle unbound or a read failed (uncached; every throw counted, the first logged).
     *
     */
    private Integer declPadGroupOrNull(Object ship, int mountIndex) {
        if (ship == null || mountIndex < 0 || shipGetAllWeapons == null || shipGetWeaponGroupFor == null
                || shipGetWeaponGroupsCopy == null || weaponGetSpec == null || weaponSpecIsBeam == null
                || weaponSpecGetWeaponId == null || projectileWeaponSpecApi == null
                || projSpecGetBurstSize == null || projSpecGetChargeTime == null) {
            return null;
        }
        try {
            Object rawWeapons = invoke(shipGetAllWeapons, ship, "ShipAPI.getAllWeapons");
            if (!(rawWeapons instanceof List<?> weapons)) {
                return null;
            }
            // An index past the RESOLVED ship's roster is a
            // definite -1 (the list is fixed for the hull's tenure; a repoint mints a fresh resolver), so
            // the caller caches it and a spammed [size, 256) index costs one getAllWeapons read.
            if (mountIndex >= weapons.size()) {
                return -1;
            }
            Object group = invoke(shipGetWeaponGroupFor, ship, "ShipAPI.getWeaponGroupFor",
                    weapons.get(mountIndex));
            if (group == null) {
                return -1; // no weapon group (a system-slot weapon) — definite
            }
            List<?> groups = weaponGroupsCopyOrNull(ship);
            int ordinal = groups == null ? -1 : groups.indexOf(group);
            Boolean alternating = reflection.groupIsAlternatingOrNull(group);
            if (ordinal < 0 || alternating == null) {
                return null;
            }
            if (alternating) {
                return -1;
            }
            Object spec = weaponGetSpec.invoke(weapons.get(mountIndex));
            Object idRaw = spec == null ? null : weaponSpecGetWeaponId.invoke(spec);
            Object beamRaw = spec == null ? null : weaponSpecIsBeam.invoke(spec);
            if (!(idRaw instanceof String weaponId) || !(beamRaw instanceof Boolean beam)) {
                return null;
            }
            if (beam || !projectileWeaponSpecApi.isInstance(spec)) {
                return -1;
            }
            Object burstRaw = projSpecGetBurstSize.invoke(spec);
            Object chargeRaw = projSpecGetChargeTime.invoke(spec);
            if (!(burstRaw instanceof Integer burst) || !(chargeRaw instanceof Float charge)) {
                return null;
            }
            if (burst > 1 || charge != 0f) {
                return -1;
            }
            for (int mount = 0; mount < weapons.size(); mount++) {
                Object member = weapons.get(mount);
                if (mount == mountIndex || !group.equals(
                        invoke(shipGetWeaponGroupFor, ship, "ShipAPI.getWeaponGroupFor", member))) {
                    continue;
                }
                Object memberSpec = weaponGetSpec.invoke(member);
                Object memberId = memberSpec == null ? null : weaponSpecGetWeaponId.invoke(memberSpec);
                if (!(memberId instanceof String)) {
                    return null;
                }
                if (!weaponId.equals(memberId)) {
                    return -1; // mixed group: the group press would fire a weapon the client never declared
                }
            }
            return ordinal;
        } catch (Throwable t) {
            declPadReadErrors++;
            if (declPadReadErrors == 1) {
                System.out.println("pilot-decl-pad eligibility read-error n=1 err="
                        + t.getClass().getSimpleName() + " (fail-closed -1; further errors counted only)");
            }
            return null;
        }
    }

    /** Resolve {@code getChargeTime} off the bound projectile spec API; null when absent. */
    private static Method resolveProjSpecGetChargeTime(Class<?> projectileWeaponSpecApi) {
        if (projectileWeaponSpecApi == null) {
            return null;
        }
        try {
            return projectileWeaponSpecApi.getMethod("getChargeTime");
        } catch (Throwable t) {
            System.out.println("pilot-decl-pad off reason=getChargeTime-unresolved err="
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The handle set of the splitting-launcher read: {@code WeaponSpecAPI.getProjectileSpec()}, the
     * {@code MissileSpecAPI} interface with its {@code getLaunchSpeed()}, {@code getBehaviorJSON()} and
     * {@code getTypeString()}, and the behavior object's {@code optString(String, String)}. All public API.
     *
     */
    private record MirvSpecReads(Method specGetProjectileSpec, Class<?> missileSpecApi, Method getLaunchSpeed,
            Method getBehaviorJSON, Method getTypeString, Method behaviorOptString) {
    }

    /**
     * Resolve the splitting-launcher handle set off the bound {@code WeaponAPI.getSpec()} (its return type is
     * {@code WeaponSpecAPI}; the missile spec interface loads from that type's loader); null when the getter is
     * unbound or any piece is absent (logged once here: every mount then answers NaN).
     *
     */
    private static MirvSpecReads resolveMirvSpecReads(Method weaponGetSpec) {
        if (weaponGetSpec == null) {
            return null;
        }
        try {
            Class<?> weaponSpecApi = weaponGetSpec.getReturnType();
            Class<?> missileSpecApi = Class.forName("com.fs.starfarer.api.loading.MissileSpecAPI", false,
                    weaponSpecApi.getClassLoader());
            Method getBehaviorJSON = missileSpecApi.getMethod("getBehaviorJSON");
            return new MirvSpecReads(weaponSpecApi.getMethod("getProjectileSpec"), missileSpecApi,
                    missileSpecApi.getMethod("getLaunchSpeed"), getBehaviorJSON,
                    missileSpecApi.getMethod("getTypeString"),
                    getBehaviorJSON.getReturnType().getMethod("optString", String.class, String.class));
        } catch (Throwable t) {
            System.out.println("pilot-fire-decl mirv-spec off reason=handle-unresolved err="
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The BASE launch speed of the missile this mount's weapon launches, when that missile SPLITS: its
     * behavior params name a non-empty {@code projectileSpec} (the warhead) or {@code emptySpec} (the husk),
     * or its type string is {@code MIRV}. The engine launches such a missile at ship velocity + launch speed
     * along its facing, and no stat modifies the launch speed, so the spec value is the live one.
     * NaN = a definite "not a splitting launcher" (a gun, a beam, a non-splitting missile, no weapon at that
     * ordinal, or no handle set); null = no definite answer (a read threw: counted, the first logged).
     *
     */
    private Float mirvLaunchSpeedOrNull(Object ship, int mountIndex) {
        MirvSpecReads reads = mirvSpecReads;
        if (reads == null) {
            return Float.NaN;
        }
        try {
            Object weapon = weaponAtMountOrNull(ship, mountIndex);
            if (weapon == null) {
                // No weapon at that ordinal = a DEFINITE "not a splitting launcher" for this hull tenure, so
                // the memo caches it. WHY: the split-child test runs before lane-class,
                // so ANY in-range ordinal a client declares reaches this read, and an uncached answer would
                // cost one reflective getAllWeapons per declaration on the sim thread.
                return Float.NaN;
            }
            return mirvLaunchSpeedOfWeaponSpec(reads, weaponGetSpec.invoke(weapon));
        } catch (Throwable t) {
            noteMirvSpecReadError(t);
            return null;
        }
    }

    /**
     * The spec half of {@link #mirvLaunchSpeedOrNull}: a weapon spec's launched missile spec, its splitting
     * test and its launch speed; NaN when the spec launches no missile or the missile does not split.
     *
     */
    private static float mirvLaunchSpeedOfWeaponSpec(MirvSpecReads reads, Object weaponSpec)
            throws ReflectiveOperationException {
        Object missileSpec = weaponSpec == null ? null : reads.specGetProjectileSpec().invoke(weaponSpec);
        if (!reads.missileSpecApi().isInstance(missileSpec)) {
            return Float.NaN;
        }
        Object behavior = reads.getBehaviorJSON().invoke(missileSpec);
        boolean splits = behavior != null
                && (namesSpec(reads, behavior, "projectileSpec") || namesSpec(reads, behavior, "emptySpec"));
        if (!splits) {
            splits = "MIRV".equals(reads.getTypeString().invoke(missileSpec));
        }
        return splits ? ((Number) reads.getLaunchSpeed().invoke(missileSpec)).floatValue() : Float.NaN;
    }

    /** Does the behavior object name a non-empty spec id under {@code key}? */
    private static boolean namesSpec(MirvSpecReads reads, Object behavior, String key)
            throws ReflectiveOperationException {
        return reads.behaviorOptString().invoke(behavior, key, null) instanceof String id && !id.isEmpty();
    }

    /** Count a splitting-launcher read throw (saturating); log the first. */
    private void noteMirvSpecReadError(Throwable t) {
        if (mirvSpecReadErrors < Integer.MAX_VALUE) {
            mirvSpecReadErrors++;
        }
        if (mirvSpecReadErrors == 1) {
            System.out.println("pilot-fire-decl mirv-spec read-error n=1 err="
                    + t.getClass().getSimpleName() + " (NaN, uncached; further errors counted only)");
        }
    }

    /** Mount ordinal → owning group ordinal on a resolved ship; -1 = unresolvable (legacy pairing). */
    int groupOrdinalForMountOnShip(Object ship, int mountIndex) {
        Object group = owningGroupOrNull(ship, mountIndex);
        if (group == null) {
            return -1;
        }
        List<?> groups = weaponGroupsCopyOrNull(ship);
        return groups == null ? -1 : groups.indexOf(group);
    }

    /**
     * The group object owning {@code mountIndex} on a resolved ship (the engine answers the FIRST group
     * listing the mount's weapon), or null: unbound seams (every fake binding), a non-list weapon read, a
     * bounds miss, an ungrouped weapon. A failing reflective read throws, as it always did. Its body is the
     * former head of {@link #groupOrdinalForMountOnShip}, unchanged, shared so the discharge read below
     * resolves the very same group.
     */
    private Object owningGroupOrNull(Object ship, int mountIndex) {
        if (mountIndex < 0 || shipGetAllWeapons == null || shipGetWeaponGroupFor == null
                || shipGetWeaponGroupsCopy == null) {
            return null;
        }
        Object rawWeapons = invoke(shipGetAllWeapons, ship, "ShipAPI.getAllWeapons");
        if (!(rawWeapons instanceof List<?>)) {
            return null;
        }
        List<?> weapons = (List<?>) rawWeapons;
        if (mountIndex >= weapons.size()) {
            return null; // bounds miss (V4 parity fault or stale declaration) — legacy pairing
        }
        return invoke(shipGetWeaponGroupFor, ship, "ShipAPI.getWeaponGroupFor", weapons.get(mountIndex));
    }

    /**
     * The AUTO flag of {@link #groupOrdinalAndAutofireForMountOnShip}'s packed answer: bit 30, far above any
     * group ordinal (a hull carries a handful of groups), so a flagged answer stays non-negative and -1 stays
     * the one unresolved value. The runtime's discharge dispatch decodes it with a constant of the same value.
     */
    static final int GROUP_AUTOFIRING_BIT = 1 << 30;

    /**
     * The post-step discharge dispatch's ONE group read: the owning-group ordinal exactly as
     * {@link #groupOrdinalForMountOnShip} answers it (same reads in the same order, same -1 law, a failing
     * ordinal read still throws), plus {@link #GROUP_AUTOFIRING_BIT} when that SAME group object answers
     * {@code isAutofiring()} at this read. Range: -1 (unresolvable), else an ordinal in
     * {@code [0, groupCount)} with the bit optionally set.
     * <p>WHY read live and not memoised per hull tenure: the engine shrinks a hull's group list inside a
     * tenure (a permanent weapon malfunction drops the weapon from its group and removes a group it
     * empties, so every later group's ordinal shifts; a hull split clears the list), so a memoised ordinal
     * could disagree with this live one.
     * The autofire half rides the group object the ordinal read
     * already resolved: one more reflective call, no allocation. It fails soft: an unbound handle (every
     * fake binding) or a throwing read leaves the bit clear, the throw counted and its first logged.
     *
     */
    int groupOrdinalAndAutofireForMountOnShip(Object ship, int mountIndex) {
        Object group = owningGroupOrNull(ship, mountIndex);
        if (group == null) {
            return -1;
        }
        List<?> groups = weaponGroupsCopyOrNull(ship);
        int ordinal = groups == null ? -1 : groups.indexOf(group);
        if (ordinal < 0) {
            return -1;
        }
        return groupAutofiringOrFalse(group) ? ordinal | GROUP_AUTOFIRING_BIT : ordinal;
    }

    /**
     * The group's live {@code isAutofiring()}; false when the handle is unbound or the read throws (counted
     * saturating, the first logged with its cause's class name only).
     */
    private boolean groupAutofiringOrFalse(Object group) {
        if (weaponGroupIsAutofiring == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(invoke(weaponGroupIsAutofiring, group, "WeaponGroupAPI.isAutofiring"));
        } catch (EngineCombatBinding.EngineBindingException e) {
            if (groupAutofireReadErrors < Integer.MAX_VALUE) {
                groupAutofireReadErrors++;
            }
            if (groupAutofireReadErrors == 1) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                System.out.println("pilot-discharge group-autofire read-error n=1 err="
                        + cause.getClass().getSimpleName() + " (AUTO clear; further errors counted only)");
            }
            return false;
        }
    }
    /** The hull's current selected-group ordinal, or -1 (nothing selected / seams unbound). */
    int selectedGroupOrdinalOnShip(Object ship) {
        if (shipGetSelectedGroupAPI == null) {
            return -1;
        }
        List<?> groups = weaponGroupsCopyOrNull(ship);
        if (groups == null) {
            return -1;
        }
        return groups.indexOf(invoke(shipGetSelectedGroupAPI, ship, "ShipAPI.getSelectedGroupAPI"));
    }

    // ---- PCA helpers the moved bodies call by their old bare names (delegates through host, not copies) ----

    private Object invoke(Method m, Object target, String label, Object... args) {
        return host.invoke(m, target, label, args);
    }

    private Object shipForWireIdOrNull(long shipId) {
        return host.shipForWireIdOrNull(shipId);
    }

    private List<?> weaponGroupsCopyOrNull(Object ship) {
        return host.weaponGroupsCopyOrNull(ship);
    }

    private int weaponGroupOrdinalForMount(long shipId, int mountIndex) {
        return host.weaponGroupOrdinalForMount(shipId, mountIndex);
    }
}
