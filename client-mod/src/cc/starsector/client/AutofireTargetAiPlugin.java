package cc.starsector.client;

import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import org.lwjgl.util.vector.Vector2f;

/**
 * The autofire designation-bracket wrapper: a delegating
 * {@link AutofireAIPlugin} whose ONLY intervention is bracketing the vanilla delegate's
 * {@link #advance} in a per-mount {@code ShipAPI.setShipTarget} save/set/restore, so the
 * delegate adopts the SERVER's target pick through its own designation-honor branch
 * (foe-check + feasibility gate, adoption via
 * its private setter on vanilla cadence). Fire/hold logic, lead computation and every
 * other behavior stay the delegate's — the fix-target law: an infeasible wire target
 * falls back to the vanilla search, vanilla's own property; nothing above the vanilla
 * reference is added.
 *
 * <p>Why THIS seam: overriding {@code getTargetShip()} is inert — the
 * engine driver ({@code WeaponGroup.advanceAuto}) aims the weapon off the
 * plugin's PRIVATE lead vector ({@code getTarget()}), and a {@code getTarget()} override
 * decoheres aim from the delegate's own {@code shouldFire()} grading. The designation
 * seam is the one public door the vanilla pick already honors. The bracket nests
 * consistently inside the engine's own per-group save/restore
 * ({@code advanceAuto}), and the HUD reads between frames — the player's
 * real designation stays visible.
 *
 * <p>Installed by {@link CcClientModPlugin#pickWeaponAutofireAI} on EVERY weapon
 * (all ships, all sessions) — a PURE PASS-THROUGH unless the autofire-follow knob is off and
 * {@link AutofireTargetCoordinator#livePickFor} serves a live server pick for
 * (own ship, this mount): no predict session / no pick / any query trouble ⇒ the delegate
 * runs verbatim (offline play and sim are zero-delta) — pure pass-through + own-mount
 * observations (the own-burst-gate row below, the {@link OwnAutofireDecisionWitness} rows only
 * while the server's debug bit is set, and the autofire-follow record
 * ({@link AutofireTargetCoordinator#recordFollow}) only while the server-delivered follow knob
 * ({@link ClientWireKnobs#autofireFollow()}) is on: reads only, the verdict unchanged). With that knob
 * on, no server pick is asked for, so the designation bracket is OFF for the seat's own ship and its
 * delegates run verbatim. B-deny-clean:
 * public API + project classes only.
 *
 * <p>ONE more intervention, only while the server-delivered own-autofire stream switch
 * ({@link ClientWireKnobs#ownStreamOn()}, default off) is on: for a gun of the seat's own ship that the stream owns
 * and holds this frame, {@link #shouldFire} RETURNS {@link OwnAutofireStreamLane#answer} in place of the delegate's
 * verdict (the server's cue fires the gun, not the kit's own guess). The delegate still runs exactly once and every
 * observer above still reads its verdict; aim, the pick and {@link #getTarget} stay the delegate's. Switch off = one
 * volatile read in {@link #advance} and the verdict is the delegate's on every gun.
 */
public final class AutofireTargetAiPlugin implements AutofireAIPlugin {

    private final AutofireAIPlugin delegate;
    private final WeaponAPI weapon;
    /** The own-burst-gate observation ({@link OwnBurstPhaseMeter.Gate}):
     *  bound ONCE per frame in {@link #advance} (the engine calls {@code advance} then {@code shouldFire} back
     *  to back, {@code WeaponGroup.advanceAuto}); a non-own / offline {@code shouldFire} pays ONE field test. */
    private final OwnBurstPhaseMeter.Gate gate = new OwnBurstPhaseMeter.Gate();
    private boolean gateOn;
    /** The own autofire decision witness: minted on the first frame this
     *  mount is on the seat's own ship in a live predict session under the server-delivered debug bit (read live
     *  per frame, never a kit switch), so offline / sessionless / bit-clear wrappers allocate nothing and their
     *  {@code shouldFire} pays ONE field test ({@link #witnessOn}). */
    private OwnAutofireDecisionWitness witness;
    private boolean witnessOn;
    /** The autofire-follow bind, set in {@link #advance} each frame: the own
     *  ship's mount ordinal while the follow knob is on ({@code -1} = unbound: knob off, not own, no live session, or
     *  a bind fault), with the coordinator it was bound under; a knob-off or non-own {@code shouldFire} pays ONE field
     *  test and records nothing. */
    private int followMount = -1;
    private AutofireTargetCoordinator followCoordinator;
    /** The own-autofire stream bind, set in {@link #advance} each frame: the own ship's mount
     *  ordinal while the stream switch is on AND the stream owns and holds this gun ({@code -1} = unbound: switch off,
     *  not own, out of scope, a hand-fired or selected group, or a bind fault), with the door it was bound under. An
     *  unbound {@code shouldFire} pays ONE field test and returns the delegate's verdict. */
    private int streamMount = -1;
    private OwnAutofireStreamLane streamDoor;

    public AutofireTargetAiPlugin(AutofireAIPlugin delegate, WeaponAPI weapon) {
        this.delegate = delegate;
        this.weapon = weapon;
    }

    @Override
    public void advance(float amount) {
        ShipAPI ship;
        ShipAPI wirePick;
        AutofireTargetCoordinator coordinator = null;
        boolean follow = false;
        try {
            ship = weapon == null ? null : weapon.getShip();
            coordinator = ship == null ? null : PredictReconcileCombatPlugin.activeAutofireTargets();
            // The follow knob, ONE volatile read a frame (only under a live
            // coordinator), shared by the bracket gate and the bind below; on = no server pick is asked for.
            follow = coordinator != null && ClientWireKnobs.autofireFollow();
            wirePick = coordinator == null || follow ? null : coordinator.livePickFor(ship, weapon);
        } catch (Throwable t) {
            ship = null;
            wirePick = null; // fail-soft: query trouble must never break vanilla autofire
        }
        gateOn = gate.bind(coordinator, ship, weapon);
        followMount = follow ? bindFollow(coordinator, ship) : -1;
        streamMount = ClientWireKnobs.ownStreamOn() ? bindStream(ship) : -1;
        try {
            if (coordinator != null && ship != null && MatchConfigFromWire.clientDebug()) {
                if (witness == null) {
                    witness = OwnAutofireDecisionWitness.mintIfOwn(coordinator, ship, weapon); // null: not own this frame
                }
                witnessOn = witness != null && witness.bind(coordinator, ship, weapon);
            } else {
                witnessOn = false;
            }
        } catch (Throwable t) {
            witnessOn = false; // fail-soft: a witness fault must never break vanilla autofire
        }
        if (wirePick == null || ship == null) {
            delegate.advance(amount);
            return;
        }
        ShipAPI saved = ship.getShipTarget();
        ship.setShipTarget(wirePick);
        try {
            delegate.advance(amount);
        } finally {
            ship.setShipTarget(saved); // bracket law: restore INCLUDING on delegate throw
        }
    }

    @Override
    public boolean shouldFire() {
        // EXACTLY once: a second call is not free (a vanilla branch, reached when the ship's AI hands back
        // no flags, draws Math.random())
        //
        boolean v = delegate.shouldFire();
        if (gateOn) {
            gate.observe(weapon, v); // reads only, never throws; the verdict stays the delegate's
        }
        if (witnessOn) {
            witness.observe(delegate, weapon, v); // reads only, never throws; the verdict stays the delegate's
        }
        if (followMount >= 0) {
            followCoordinator.recordFollow(followMount, delegate, v); // reads only, never throws; v stays the delegate's
        }
        if (streamMount >= 0) {
            // A held stream mount: the server's cue decides, after every observer read the
            // delegate's verdict; never throws (a fault answers false = the hold)
            return streamDoor.answer(streamMount, weapon, delegate, v);
        }
        return v;
    }

    /** The stream bind, switch on only: the ACTIVE plugin's door (read per advance, never
     *  captured at mint) marks this gun's wrapper bound and returns its own-ship mount ordinal iff the stream owns and
     *  holds it this frame, else {@code -1}; no active plugin or no ship = {@code -1}. The door counts its own faults
     *  and binds {@code -1}, never breaking vanilla autofire. */
    private int bindStream(ShipAPI ship) {
        OwnAutofireStreamLane door = PredictReconcileCombatPlugin.activeOwnStream();
        streamDoor = door;
        return door == null || ship == null ? -1 : door.bindWrapper(ship, weapon);
    }

    /** The follow bind, knob on only: this gun's own-ship mount ordinal for
     *  this frame's record ({@link AutofireTargetCoordinator#ownMountOrdinal}: own ship + live session, else
     *  {@code -1}); a fault is counted and binds {@code -1}, never breaking vanilla autofire. */
    private int bindFollow(AutofireTargetCoordinator coordinator, ShipAPI ship) {
        followCoordinator = coordinator;
        try {
            return coordinator.ownMountOrdinal(ship, weapon);
        } catch (Throwable t) {
            coordinator.followFault("bind", t);
            return -1;
        }
    }

    @Override
    public void forceOff() {
        delegate.forceOff();
    }

    @Override
    public Vector2f getTarget() {
        return delegate.getTarget();
    }

    @Override
    public ShipAPI getTargetShip() {
        return delegate.getTargetShip();
    }

    @Override
    public WeaponAPI getWeapon() {
        return delegate.getWeapon();
    }

    @Override
    public MissileAPI getTargetMissile() {
        return delegate.getTargetMissile();
    }
}
