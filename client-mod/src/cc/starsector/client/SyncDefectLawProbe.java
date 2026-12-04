package cc.starsector.client;

import java.util.Set;

/**
 * The PUBLIC selftest bridge over the package-private sync-defect laws
 * ({@link SwarmSpriteGate#wantsHide}, {@link DwellerHullLaw#isDwellerHull},
 * {@link WeaponRedisableBackstop}); the selftest tree lives in another package and compiles
 * against the jar. Game-free by construction (no engine type crosses); never called in-game.
 */
public final class SyncDefectLawProbe {

    private final WeaponRedisableBackstop backstop = new WeaponRedisableBackstop();

    public boolean swarmWantsHide(Set<String> hullTags, String baseHullId) {
        return SwarmSpriteGate.wantsHide(hullTags, baseHullId);
    }

    // ---- /switchteams: the team-perspective law ({@link TeamPerspectiveLaw}) ----

    public boolean teamIsCombatSide(int abs) {
        return TeamPerspectiveLaw.isCombatSide(abs);
    }

    public int teamRelSide(int abs, int ownAbs) {
        return TeamPerspectiveLaw.relSide(abs, ownAbs);
    }

    public int teamLocalOwner(int abs, int ownAbs, int sideAuthority) {
        return TeamPerspectiveLaw.localOwner(abs, ownAbs, sideAuthority);
    }

    public int teamOwnChangeOrNeg(int liveOwnAbs, int ownAbs) {
        return TeamPerspectiveLaw.ownTeamChangeOrNeg(liveOwnAbs, ownAbs);
    }

    /** The bounded re-owner retry predicate. */
    public boolean teamReownPending(boolean threw, int owner, int wantOwner) {
        return TeamPerspectiveLaw.reownPending(threw, owner, wantOwner);
    }

    public boolean isDwellerHull(Set<String> hullTags, String baseHullId) {
        return DwellerHullLaw.isDwellerHull(hullTags, baseHullId);
    }

    // ---- the construction-carrier size law ({@link ConstructionCarrierScaleLaw}) ----

    /** Which vanilla {@code launchSwarm} branch a {@code wireMax / localMax} ratio names (0 = unknown, 1..4 = frigate..capital). */
    public int constructionCarrierScaleClass(float hpRatio) {
        return ConstructionCarrierScaleLaw.carrierScaleClass(hpRatio);
    }

    public float constructionCarrierCollisionMult(int scaleClass) {
        return ConstructionCarrierScaleLaw.carrierCollisionMult(scaleClass);
    }

    public float constructionCarrierRadiusMult(int scaleClass) {
        return ConstructionCarrierScaleLaw.carrierRadiusMult(scaleClass);
    }

    public long backstopHoldTicks() {
        return WeaponRedisableBackstop.HOLD_TICKS;
    }

    public boolean backstopAllow(Object hull, int mountIndex, long simTick) {
        return backstop.allowDisable(hull, mountIndex, simTick);
    }

    /** Wire CLEAR edge on the mount, then a disable on the same tick — must apply. */
    public boolean backstopClearThenAllow(Object hull, int mountIndex, long simTick) {
        backstop.onWireClear(hull, mountIndex);
        return backstop.allowDisable(hull, mountIndex, simTick);
    }

    public long backstopped() {
        return backstop.backstopped();
    }

    public boolean backstopConfessOnce() {
        return backstop.confessOnce();
    }

    /** D2: the fragment-carrier replica-branch admission law. */
    public boolean fragmentCarrierPresentable(boolean treatedReplica, boolean swarmPresent, int activeMembers) {
        return FragmentCarrierPresentLaw.presentable(treatedReplica, swarmPresent, activeMembers);
    }

    /** D2: the everyFrame wrapper the client sweep installs for a vanilla effect class (null = none). */
    public String everyFrameWrapperFor(String vanillaClass) {
        return ClientEveryFrameEffectSwap.wrapperFor(vanillaClass);
    }

    /** D2: whether a vanilla effect class is on the audited-DORMANT (left vanilla) list. */
    public boolean everyFrameAuditedDormant(String vanillaClass) {
        return ClientEveryFrameEffectSwap.auditedDormant(vanillaClass);
    }

    /** The onHit wrapper the sweep writes into a projectile spec for a vanilla class (null = none). */
    public String onHitWrapperFor(String vanillaClass) {
        return ClientEveryFrameEffectSwap.onHitWrapperFor(vanillaClass);
    }

    /** The fresh-instance onHit decision (birth latch first, source treatment fallback). */
    public boolean onHitReplica(boolean latched, boolean sourceTreatedReplica) {
        return ReplicaEffectLatchLaw.onHitReplica(latched, sourceTreatedReplica);
    }

    /** Is a projectile custom-data value the replica birth latch? */
    public boolean boltReplica(Object customValue) {
        return ReplicaEffectLatchLaw.boltReplica(customValue);
    }

    /** Is a carrier swarm's {@code custom2} the replica latch? */
    public boolean swarmReplica(Object custom2) {
        return ReplicaEffectLatchLaw.swarmReplica(custom2);
    }

    public Object swarmLatch() {
        return ReplicaEffectLatchLaw.SWARM_LATCH;
    }

    /** The own-hull invariant's verdict name ({@code OK|MISMATCH|REFIT_FORK}). */
    public String ownHullVerdict(String live, String announced) {
        return OwnHullForkLaw.verdict(live, announced).name();
    }

    /** Is an id the engine's briefing-Refit save shape {@code mission_<id>_ship_<n>}? */
    public boolean engineRefitSaveId(String id) {
        return OwnHullForkLaw.isEngineRefitSaveId(id);
    }

    /** The unwired-own-fire verdict name ({@code WIRED_AUTOFIRE|WIRED_HELD|UNWIRED_AUTOPILOT|UNWIRED_OTHER}). */
    public String ownFireVerdict(boolean autofireNonSelected, float secondsSinceFireHeld, boolean autopilot) {
        return UnwiredOwnFireLaw.classify(autofireNonSelected, secondsSinceFireHeld, autopilot).name();
    }

    /** The discharge-site verdict — a SYSTEM-slot weapon is {@code WIRED_SYSTEM} before the fire-button law runs. */
    public String ownFireVerdict(boolean systemSlot, boolean autofireNonSelected, float secondsSinceFireHeld, boolean autopilot) {
        return UnwiredOwnFireLaw.classify(systemSlot, autofireNonSelected, secondsSinceFireHeld, autopilot).name();
    }

    /** The 5-arg discharge-site verdict: a burst {@code tail} files
     *  {@code WIRED_AUTOFIRE} after the system-slot test and before the held law. */
    public String ownFireVerdict(boolean systemSlot, boolean autofireNonSelected, boolean tail,
            float secondsSinceFireHeld, boolean autopilot) {
        return UnwiredOwnFireLaw.classify(systemSlot, autofireNonSelected, tail, secondsSinceFireHeld, autopilot).name();
    }

    /** The burst latch expiry armed at a discharge ({@code NaN} = no latch). */
    public double ownFireBurstLatchArm(double nowSec, float burstRemainingSec, boolean interruptibleBurst,
            float advanceRate, float frameSec) {
        return UnwiredOwnFireLaw.armBurstLatch(nowSec, burstRemainingSec, interruptibleBurst, advanceRate, frameSec);
    }

    /** Is a latch armed at {@code armedSec} live at {@code nowSec}? */
    public boolean ownFireBurstLatchLive(double nowSec, double armedSec, double expiresSec) {
        return UnwiredOwnFireLaw.burstLatchLive(nowSec, armedSec, expiresSec);
    }

    /** Does the latch map drop this entry at {@code nowSec}? */
    public boolean ownFireBurstLatchExpired(double nowSec, double armedSec, double expiresSec) {
        return UnwiredOwnFireLaw.burstLatchExpired(nowSec, armedSec, expiresSec);
    }

    /** Is a discharge a burst tail (live latch armed under autofire-unselected, group no longer so)? */
    public boolean ownFireBurstTail(boolean latchLive, boolean latchAutofireNonSelected, boolean autofireNonSelectedNow) {
        return UnwiredOwnFireLaw.burstTail(latchLive, latchAutofireNonSelected, autofireNonSelectedNow);
    }

    /** Is a verdict name one the server's own twin never reproduces? */
    public boolean ownFireUnwired(String verdict) {
        return UnwiredOwnFireLaw.unwired(UnwiredOwnFireLaw.Verdict.valueOf(verdict));
    }

    /** The per-frame {@code secondsSinceFireHeld} step (held = 0; released adds the frame's sim dt). */
    public float ownFireTickSecondsSinceHeld(boolean fireHeld, float prior, float dtSeconds) {
        return UnwiredOwnFireLaw.tickSecondsSinceHeld(fireHeld, prior, dtSeconds);
    }

    /** Is the capped error line due at sim time {@code nowSec} given the last logged time ({@code NaN} = never)? */
    public boolean ownFireErrorDue(float nowSec, float lastErrorSec) {
        return UnwiredOwnFireLaw.errorDue(nowSec, lastErrorSec);
    }

    public float ownFireGraceSeconds() {
        return UnwiredOwnFireLaw.GRACE_SECONDS;
    }

    public float ownFireErrorEverySeconds() {
        return UnwiredOwnFireLaw.ERROR_EVERY_SECONDS;
    }

    public float ownFireNeverHeld() {
        return UnwiredOwnFireLaw.NEVER_HELD;
    }

    public float ownFireNoErrorYet() {
        return UnwiredOwnFireLaw.NO_ERROR_YET;
    }

    /** The wire's held level — mouse-0 OR (AI-driven AND the selected group non-idle). */
    public boolean ownFireDerivedHeld(boolean mouseHeld, boolean aiDriven, boolean selectedGroupFiring) {
        return AutopilotFireServeLaw.deriveHeld(mouseHeld, aiDriven, selectedGroupFiring);
    }

    /** The aim source name ({@code CURSOR|WEAPON_RAY|SHIP_TARGET}). */
    public String ownFireAimSource(boolean aiDriven, boolean rayFinite, boolean targetFinite) {
        return AutopilotFireServeLaw.aimSource(aiDriven, rayFinite, targetFinite).name();
    }

    /** The weapon ray projected to range ({@code [x, y]}), or null when unusable. */
    public float[] ownFireProjectRay(float x, float y, float angleDeg, float range) {
        return AutopilotFireServeLaw.projectRay(x, y, angleDeg, range);
    }

    /** Is the one-per-combat player notice due? */
    public boolean ownFireNoticeDue(boolean shown, int unwiredTotal) {
        return AutopilotFireServeLaw.noticeDue(shown, unwiredTotal);
    }

    /**
     * Does a pending own discharge's queue exit
     * ({@code PAIRED|EXPIRED_CLIENT_ONLY|EARLY_RETIRE_AMMO|EXPIRED_WALL_AGE|REFUSED_AT_CAP}; null = none) prove the
     * server fired no twin?
     * {@code siblingPaired} = a same-(mount, tick) sibling of it paired.
     */
    public boolean ownFireNoTwinProven(boolean unwired, boolean siblingPaired, String exit) {
        return AutopilotFireServeLaw.noTwinProven(unwired, siblingPaired,
                exit == null ? null : AutopilotFireServeLaw.PendingExit.valueOf(exit));
    }

    /** -- the saturating {@code a - b} the pending own-discharge tick walks use. */
    public long ownFireSaturatingDelta(long a, long b) {
        return AutopilotFireServeLaw.saturatingDelta(a, b);
    }

    /** -- is a local pending entry stamped at {@code sinceMillis} past the wall-age bound? */
    public boolean ownFireHeldPastAge(long nowMillis, long sinceMillis, long maxMillis) {
        return AutopilotFireServeLaw.heldPastAge(nowMillis, sinceMillis, maxMillis);
    }

    /** Is (tickA, mountA) the same own discharge as (tickB, mountB)? */
    public boolean ownFireSameDischarge(long tickA, int mountA, long tickB, int mountB) {
        return AutopilotFireServeLaw.sameDischarge(tickA, mountA, tickB, mountB);
    }

    /**
     * Feed ONE fresh per-combat no-twin tally the proven events ({@code mounts[i]}, {@code ticks[i]})
     * in order. Slot i = 0 not counted, 1 counted, 2 counted and the notice fell due on it; the last slot = the
     * final count.
     */
    public int[] ownFireNoTwinFeed(boolean eventReplay, int[] mounts, long[] ticks) {
        AutopilotFireServeLaw.NoTwinTally tally = new AutopilotFireServeLaw.NoTwinTally(eventReplay);
        int n = Math.min(mounts.length, ticks.length);
        int[] out = new int[n + 1];
        for (int i = 0; i < n; i++) {
            int before = tally.count();
            boolean due = tally.noteNoticeDue(mounts[i], ticks[i]);
            out[i] = due ? 2 : (tally.count() != before ? 1 : 0);
        }
        out[n] = tally.count();
        return out;
    }
}
