package cc.starsector.client;

import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamageAPI;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI;
import com.fs.starfarer.api.combat.listeners.DamageListener;
import com.fs.starfarer.api.combat.listeners.DamageTakenModifier;
import org.lwjgl.util.vector.Vector2f;

/**
 * The own-autofire stream's hit bracket: ONE engine-level damage-taken modifier and
 * damage listener, a final field of {@link OwnAutofireStreamLane}.
 *
 * <p>WHY: a tagged round of the stream ({@link OwnAutofireStreamLane#tagOf}) hits through the ENGINE's own
 * collision apply, so the flash, the number, the sound and the smoke are the engine's. The same hit is the
 * server's to decide and arrives on the wire, so what the local apply writes to the body is put back. The
 * bracket OPENS at this modifier (the engine asks the engine-level modifiers before the ship's own) and CLOSES
 * at this listener's report (the engine-level listeners report before the ship's own).
 *It never scales damage:
 * {@link #modifyDamageTaken} always returns null.
 *
 * <p>GUN-AGNOSTIC: it reads the tag map, never the stream's switch, so a round tagged while the switch was on
 * keeps its bracket after a flip to off.
 *
 * <p>WHICH BODY, for a tagged round, ruled in this order:
 * <ul>
 * <li>the own ship: nothing ({@link #own}; the engine skips a round's own source);
 *
 * <li>a hulk or a dead ship: nothing ({@link #dead}; the hulk law owns it);
 * <li>a live replica with a hull cap (fully treated, or the 1v1 foe while it carries its cap listener): the
 *     CAPPED bracket ({@link #capped}), closed in the report of that body's current cap;
 * <li>a live ship outside both of those tests that still carries a cap listener object (a dropped station
 *     band leaves its inert cap on the body): nothing ({@link #capStale}; that cap's report still runs after
 *     this one, so the body is left exactly as an untagged round finds it);
 * <li>any other live ship (a module before its bind, a foe with no cap): the BRACKET ({@link #capless});
 * <li>a replica missile (a twin in {@link MissilePoseLane#twins} that is not the own ship's): the MISSILE
 *     bracket ({@link #mslLift}); any other missile: nothing ({@link #missile});
 * <li>anything else: nothing ({@link #other}).
 * </ul>
 *
 * <p> THE CAPPED BRACKET also opens the hull ledger's wire-acked window at the round's
 * own tick ({@link #roundTick}). The body's cap then runs unchanged inside that window and stands down by its
 * existing gates: no armor replay arm, no overflow guard arm, no replay window, and its report books the hit
 * wire-acked. The bracket is closed by {@link #capClose}, called from the finally of the cap's report, and
 * only by the cap that is CURRENT for the body (a dropped station band leaves its inert cap object on the
 * body, and a ship's listeners report in registration order). That close puts the hull back, reverses the
 * booking whenever the hull write landed (a lifted hull comes back DOWN, and a booking left standing would
 * fold as a heal), ends the window, then restores flux, armor and components. This listener's own report,
 * which the engine runs before the ship's, only lowers {@link #depth} for a capped bracket; one that no
 * current cap closes is closed by the next modify or the frame step ({@link #capMissed}).
 *
 * <p>THE MISSILE BRACKET lifts the missile's hitpoints by {@link #MSL_LIFT} at the modify and writes the
 * pre-apply value back at this listener's report. The engine plays the hit's spark (its count reads the dealt
 * amount) while its death branch, which needs hitpoints at 0, stays out of reach for as long as the lift
 * stands: the kill is the server's. NOT guarded: an orphan close (a modify arriving before that report, which
 * takes a third-party listener's nested apply) writes the hitpoints back ahead of the missile apply's own
 * write, with no park. A missile's apply asks and reports engine-level only.
 *
 *
 * <p> WHAT IS PUT BACK, WHAT STAYS. There is one bracket per HIT, not per round (a tag
 * is never consumed, so a round that hits again is bracketed again), and at most one is OPEN at a time. PUT
 * BACK at the close: the hull, the flux of an armed shield hit, the armor grid, the two keyed component zeros
 * and, on a capped body, the raw hull its cap booked into the window. STAYS: a credit that booking consumed
 * or prepaid and the armor section stamps the restore consumed (the ledger's reversal covers the raw hull
 * only); the body's next-hit hull threshold (the engine clears it itself at the end of every apply); the
 * hit's impulse and the engine's damage statistics; whatever an on-hit plugin of the round applies (such an
 * apply carries no tag, so a cap bounds it as it does any untagged hit). A shield hit whose flux need exceeds
 * the body's whole capacity is not armed and overloads the replica locally, by design ({@link #ovlRes}).
 * THE KILL GUARD is the lift (a body's cap is asked after it and reads the raised hull), so the lift has to
 * stand until the engine's hull write of that apply is behind it. A close at a report is behind it. An orphan
 * close need not be: one that finds the hull still at the lifted value keeps the lift and PARKS the pre-apply
 * hull ({@link #parked}), written back at that body's late report or at the frame step. No local kill while
 * a lift stands, the parked one included.
 *
 * <p>ONE BRACKET AT A TIME, paired with its report by BODY and DEPTH. The report carries no round, so the rule
 * is: a report whose target IS the open bracket's body is that bracket's own. It holds because the engine asks
 * this modifier for every apply that can write (multiplier and base damage above 0) and reports every apply:
 * any other apply that starts before the report arrives is seen here as a modify first, and that modify closes
 * the open bracket ({@link #orphan}) before the arriving hit is ruled. The orphan-closed apply's own late
 * report is recognised by its body in the owed list ({@link #nested}): it writes a parked hull back and
 * nothing else. An apply asked here that opens no bracket, on a body the list holds, runs inside that owed
 * apply, so its report is counted off first ({@link #nestedInner}). {@link #depth}
 * counts the brackets whose own report has not run (the open one and every owed one; a capped bracket only
 * until its own report, though it stays open for its cap's close); a report with no
 * bracket of its own is no work and never takes the depth below 0. {@link #orphan} and {@link #nested} must
 * read 0 in play.
 *
 * <p> THE ZERO-REPORT RULE. An apply whose base damage or multiplier is not above 0 is
 * never asked here and is still reported. One nested inside a
 * bracketed apply on the SAME body reports before that apply's hull write, and a close there would take the
 * lift away ahead of the write. Such an apply reports no hull and no armor damage and leaves the hull value
 * alone (excepted: base AND multiplier both negative, a positive product; not told apart, a non-zero report
 * of it pairs as the bracket's own). So a report on the open body that holds no hull and no armor damage and
 * finds the lift standing is NOT the bracket's own ({@link #zeroInner}): nothing closes, nothing is put back,
 * and the body's caps, which report next for that same apply, close nothing either ({@link #innerZero}, a
 * latch with three ends: the next report on the open body, the bracket's close, the round reset). A parked
 * body tests the record alone, before its nest count (a
 * park IS a lift that stood); a lifted missile tests its lift. The bracket's OWN apply can report all zero
 * too (a zero stat, a point outside the armor grid, a veto over stripped armor): it is then read as nested.
 * On that miss the lift, the armor snapshot and a capped bracket's ledger window stay armed until the next
 * modify or the frame step, with {@link #orphan} (in vanilla play too) or {@link #frameCloses} ticking beside
 * {@link #zeroInner}; a lift kept at the next modify BECOMES a park, and a park ends at its body's late
 * report or at the frame step. A kept lift, never a kill. NOT told apart: a zero report on a bracket with no
 * lift (it closes early; no lift means that hit could not kill), and {@code Ship.disable}, which is neither
 * asked nor reported.
 *
 * <p>COST: with nothing open and nothing owed the modify is three field tests and the tag map's
 * empty test; while ANY tag lives, EVERY apply the engine asks (any body, each beam tick) pays one identity
 * probe of that map more. The report and a cap's close call are one field test each, the frame step two. A
 * bracketed ship hit pays, at the open: the flux window of an armed shield hit (an allocation), a copy of the
 * whole armor grid, and one stat modifier plus one map entry for each keyed component zero (two stats); at
 * the close: a compare of the whole grid, a scan of the entity registry for the body's wire id (an iterator)
 * and, under a remote cap, the boxed id of its current test. The capped open and the capped close are the
 * only clocked spans ({@link #tokens}); no other path reads a clock. Render thread only; the counters are
 * cumulative and survive a round reset.
 */
final class OwnStreamHitBracket implements DamageTakenModifier, DamageListener {

    /** Orphan-closed applies remembered for their late report; one past it is not remembered ({@link #lapsed}). */
    static final int OWED_MAX = 8;
    /** Hitpoints a missile bracket adds for the span of one apply ({@code > 0}): far
     *  above any hit, so the engine's death test (hitpoints at 0) cannot be reached. */
    static final float MSL_LIFT = 1e7f;

    private final PredictReconcileCombatPlugin plugin;
    private final OwnAutofireStreamLane lane;

    // ---- the open bracket's record (at most one) --------------------------------------------------------------------

    /** The open bracket's body; null = no bracket is open (the modify's orphan test). */
    private ShipAPI open;
    /** The body's hull read at the open, before any lift; NaN = not read (the close then writes no hull). */
    private float pre = Float.NaN;
    /** The flux headroom armed for a shield hit, or null (not a shield hit, residue, or the arm refused). */
    private WireAckedFluxWindow flux;
    /** Whether the whole-grid armor snapshot is this bracket's to restore. */
    private boolean armorArmed;
    /** The weapon damage-taken stat this bracket zeroed, or null (it already read 0: another key covers it). */
    private MutableStat weapons;
    /** The engine damage-taken stat this bracket zeroed, or null (as {@link #weapons}). */
    private MutableStat engines;
    /** Whether the open bracket is a capped one: its body's current hull cap closes it. */
    private boolean openCapped;
    /** The owner serial of the hull ledger's wire-acked window this bracket opened, so its close reverses and
     *  ends THAT window and no other; 0 = it opened none. */
    private long ledgerWindow;
    /** Capped only: this listener's own report ran and lowered the depth; the cap's close is still to come. */
    private boolean ownReported;
    /** The value the open bracket lifted its body's hull to; NaN = no lift. An orphan
     *  close reads the hull against it: still equal = the engine's hull write of that apply is yet to come. */
    private float lift = Float.NaN;
    /** Capped only: a cap that is not the body's current one has reported under this bracket. */
    private boolean staleCap;
    /** The last report on the open body was read as a nested zero apply's, so no cap
     *  closes on it ({@link #capClose}). It ends at the next report on the OPEN body, at the close or at the
     *  round reset; a report on another body leaves it: a listener ordered before the
     *  caps can start an unasked apply on another body, whose report lands between the zero one and the caps'. */
    private boolean innerZero;
    /** The open missile bracket's missile, or null; never set while {@link #open} is. */
    private MissileAPI openMsl;
    /** That missile's hitpoints read at the open; NaN = not read or not finite (the close then writes nothing). */
    private float mslPre = Float.NaN;
    /** The open bracket's tag facts for its witness rows, set at the open:
     *  the server discharge's tick, the mount, the round's damage events counted so far (this one included), the
     *  tick the ledger window opened at (a capped open with the damage witness on; else 0), the missile's source
     *  entity id (-1 = a ship bracket), the shield verdict token (null = no shield hit) and whether the body's
     *  zero-flux boost was live at the open. */
    private long tagEv;
    private int tagMount;
    private int tagHit;
    private long tagT;
    private long tagSrc = -1L;
    private String ovl;
    private boolean boostOpen;

    /** Brackets opened whose own report has not run: the open one (a capped one only until its own report) plus
     *  every body in {@link #owed}. 0 = no report is awaited. */
    private int depth;
    /** Bodies of orphan-closed brackets still owed their own report, oldest first. */
    private final CombatEntityAPI[] owed = new CombatEntityAPI[OWED_MAX];
    private int owedN;
    /** THE PARK, beside {@link #owed}: the pre-apply hull ({@code > 0}) of an
     *  orphan-closed bracket whose lift was left standing, to be written back; 0 = nothing parked. */
    private final float[] owedPre = new float[OWED_MAX];
    /** Beside {@link #owed}: the applies asked here since, on that body, that opened no bracket. Each runs
     *  inside the owed apply and reports before it, so that many reports on the body are counted off first. */
    private final int[] owedNest = new int[OWED_MAX];

    // ---- counters (cumulative; read as package fields) --------------------------------------------------------------

    /** Brackets opened on a live ship with no hull cap. */
    long capless;
    /** Cap-less brackets closed at their own report. */
    long closes;
    /** Opens that lifted the hull so the engine's full hit cannot reach its death test. */
    long lifted;
    /** Shield hits whose flux need exceeds the body's whole capacity: not armed, the engine's overload stands. */
    long ovlRes;
    /** Closes whose flux restore had to stop an overload the apply began; must read 0 (the open's fit test). */
    long ovlStop;
    /** Brackets closed by a later modify because their own report had not run; must read 0. */
    long orphan;
    /** Late reports of orphan-closed brackets (a parked hull is written back, nothing else); must read 0. */
    long nested;
    /** Orphan closes that kept a standing lift and parked the pre-apply hull. */
    long parked;
    /** Parked hulls written back at their body's own late report. */
    long parkedPut;
    /** Parked hulls written back at the frame step, at a round reset, or under an outer apply's late report. */
    long parkedPutStep;
    /** Orphan closes that found the lift standing with the owed list full: the hull went back at once. */
    long parkOverflow;
    /** Reports on an owed body counted off as a nested apply's own ({@link #owedNest}). */
    long nestedInner;
    /** Reports with no hull and no armor damage that met a standing lift, a lifted
     *  missile or a parked hull: read as a nested zero apply's, nothing closed and nothing put back. */
    long zeroInner;
    /** Shield hits within the body's capacity whose flux window still came back unarmed (no flux put back). */
    long shieldUnarmed;
    /** Brackets still open at the frame step or a round reset and closed there. */
    long frameCloses;
    /** Orphan-closed brackets whose own report was never paired: displaced by an outer report, dropped at the
     *  frame step, or past {@link #OWED_MAX}. */
    long lapsed;
    /** Tagged hits ruled "nothing": on the own ship. */
    long own;
    /** Tagged hits ruled "nothing": on a hulk or a dead ship. */
    long dead;
    /** Capped brackets opened: on a live replica with a hull cap. */
    long capped;
    /** Tagged hits ruled "nothing": on a live ship with no live cap that still carries a cap listener object. */
    long capStale;
    /** Tagged hits ruled "nothing": on a missile that is no replica twin. */
    long missile;
    /** Tagged hits ruled "nothing": on anything else. */
    long other;
    /** Closes whose hull write was refused (the body died, an unread hull, no max hull). */
    long mirrorMiss;
    /** Faults of the close's hull, flux, armor and component writes, one counter each (the hull's also takes
     *  an orphan close's lift read and a parked hull's write). */
    long mirrorFaults;
    long fluxFaults;
    long armorFaults;
    long compFaults;
    /** Faults inside one of the open's writes (the others still run). */
    long openFaults;
    /** Faults of the modify, the report and the frame step outside those writes. */
    long modifyFaults;
    long reportFaults;
    long frameFaults;
    /** Capped brackets closed by their body's current hull cap. */
    long capCloses;
    /** Capped brackets that a cap other than the body's current one reported under and
     *  that NO current cap then closed (the next modify, the frame step or a round reset did); must read 0. */
    long closeOrphanCap;
    /** Capped brackets that such a cap reported under first and the body's current cap then closed; above 0 in
     *  ordinary play (a re-bound body keeps its old cap object, and listeners report in registration order). */
    long capRebound;
    /** Capped brackets whose own report ran and no current cap closed them: closed by the next modify, the frame
     *  step or a round reset; must read 0. */
    long capMissed;
    /** Cap closes that ran before this listener's own report (the engine reports here first); must read 0. */
    long capFirst;
    /** Faults of the capped close's ledger reversal, of its window end and of a cap's close call. */
    long undoFaults;
    long endFaults;
    long capCloseFaults;
    /** Missile brackets opened with the hitpoints lifted. */
    long mslLift;
    /** Missile closes that wrote the pre-apply hitpoints back. */
    long mslPut;
    /** Faults of the missile bracket's read, lift and put-back; a read that is not finite counts here too. */
    long mslFaults;
    /** Ship brackets whose body's zero-flux boost was live at the open and
     *  off at the own report (the apply's shield flux ended it; nothing restores it). */
    long boost;
    /** Missile brackets whose missile read no hitpoints left at its own report, before the put-back; must read 0
     *  (the lift keeps it alive; a lift that missed counts {@link #mslFaults}). */
    long mslLocalKill;

    /** THE COST METER: the capped open, and the capped close split by whether
     *  its armor restore wrote a cell ({@link #closeCost} = none, {@link #closeWroteCost} = at least one). */
    final Cost openCost = new Cost();
    final Cost closeCost = new Cost();
    final Cost closeWroteCost = new Cost();

    /** One clocked span of {@code System.nanoTime()}: its count, sum and max, kept in nanoseconds. */
    static final class Cost {
        long n;
        long sumNs;
        long maxNs;

        void add(long ns) {
            n++;
            sumNs += ns;
            maxNs = Math.max(maxNs, ns);
        }

        /** {@code count/sum/max}, both times in whole microseconds. */
        String us() {
            return n + "/" + sumNs / 1000L + "/" + maxNs / 1000L;
        }
    }

    OwnStreamHitBracket(PredictReconcileCombatPlugin plugin, OwnAutofireStreamLane lane) {
        this.plugin = plugin;
        this.lane = lane;
    }

    /** The open bracket's body, or null. */
    ShipAPI openBody() {
        return open;
    }

    /** The open missile bracket's missile, or null. */
    MissileAPI openMissile() {
        return openMsl;
    }

    /** Whether a capped bracket is open (its body = {@link #openBody}). */
    boolean openCapped() {
        return open != null && openCapped;
    }

    /** Brackets whose own report has not run ({@code >= 0}; the open one, a capped one only until its own
     *  report, plus the owed ones). */
    int depth() {
        return depth;
    }

    /**
     * Every counter as ONE run of fixed tokens, appended to the door's row
     * ({@link OwnAutofireStreamLane#doorRow}): it starts {@code " brk="} (the brackets opened, every class),
     * then each counter under its field's name ({@code brk_f_} = a fault counter), then the cost meter as
     * {@code count/sum/max} in whole microseconds. Numbers only, all cumulative.
     */
    String tokens() {
        return " brk=" + (capped + capless + mslLift) + " brk_capped=" + capped + " brk_capless=" + capless
                + " brk_msl=" + mslLift + " brk_own=" + own + " brk_dead=" + dead + " brk_capStale=" + capStale
                + " brk_missile=" + missile + " brk_other=" + other + " brk_closes=" + closes
                + " brk_capCloses=" + capCloses + " brk_mslPut=" + mslPut + " brk_mslLocalKill=" + mslLocalKill
                + " brk_frameCloses=" + frameCloses + " brk_lifted=" + lifted + " brk_ovlRes=" + ovlRes
                + " brk_ovlStop=" + ovlStop + " brk_shieldUnarmed=" + shieldUnarmed + " brk_boost=" + boost
                + " brk_orphan=" + orphan + " brk_nested=" + nested
                + " brk_nestedInner=" + nestedInner + " brk_zeroInner=" + zeroInner + " brk_lapsed=" + lapsed
                + " brk_parked=" + parked
                + " brk_parkedPut=" + parkedPut + " brk_parkedPutStep=" + parkedPutStep
                + " brk_parkOverflow=" + parkOverflow + " brk_closeOrphanCap=" + closeOrphanCap
                + " brk_capRebound=" + capRebound + " brk_capMissed=" + capMissed + " brk_capFirst=" + capFirst
                + " brk_mirrorMiss=" + mirrorMiss + " brk_f_mirror=" + mirrorFaults + " brk_f_flux=" + fluxFaults
                + " brk_f_armor=" + armorFaults + " brk_f_comp=" + compFaults + " brk_f_open=" + openFaults
                + " brk_f_modify=" + modifyFaults + " brk_f_report=" + reportFaults + " brk_f_frame=" + frameFaults
                + " brk_f_undo=" + undoFaults + " brk_f_end=" + endFaults + " brk_f_capClose=" + capCloseFaults
                + " brk_f_msl=" + mslFaults + " brk_open_us=" + openCost.us() + " brk_close_us=" + closeCost.us()
                + " brk_close_wrote_us=" + closeWroteCost.us();
    }

    // ==== the open ===================================================================================================

    /**
     * The engine-level modify. A bracket still open here (its own report has not run, or it is a capped one
     * that no current cap closed) is closed FIRST, whatever body or round arrives (an open bracket must never
     * span another apply), then the arriving hit is ruled afresh. Last: an arriving
     * apply that opened no bracket is counted on the owed body it hits, if there is one ({@link #owedNest}).
     *
     * @return always null: the bracket never scales damage
     */
    @Override
    public String modifyDamageTaken(Object param, CombatEntityAPI target, DamageAPI damage, Vector2f point,
            boolean shieldHit) {
        try {
            if (open != null || openMsl != null) {
                orphanClose();
            }
            if (!lane.tagsEmpty()) {
                OwnAutofireStreamLane.Tag tag = lane.tagOf(param);
                if (tag != null) {
                    rule(tag, param, target, damage, shieldHit);
                }
            }
            if (owedN != 0 && target != open && target != openMsl) {
                for (int i = owedN - 1; i >= 0; i--) {
                    if (owed[i] == target) {
                        owedNest[i]++;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            modifyFaults++;
        }
        return null;
    }

    /**
     * Closes the open bracket ahead of another apply's hit; its own report, if it still comes, is owed. A
     * capped bracket whose own report already ran owes none: only its cap's close never came.
     * A ship bracket whose lift still stands is closed in
     * everything but its hull: the apply it opened for has not written the hull yet, and that write must
     * still find the lift. Flux, armor, components and the ledger window go back now (the window must not
     * span the arriving apply); the pre-apply hull is parked beside the owed body, or with the owed list full
     * goes back at once ({@link #parkOverflow}).
     */
    private void orphanClose() {
        if (ownReported) {
            capMissed++;
            close(false);
            return;
        }
        CombatEntityAPI body = open != null ? open : openMsl;
        orphan++;
        float keep = 0f;
        if (open != null && liftStands()) {
            if (owedN < OWED_MAX) {
                keep = pre;
                parked++;
            } else {
                parkOverflow++;
            }
        }
        close(keep > 0f);
        putMissile();
        if (owedN < OWED_MAX) {
            owedPre[owedN] = keep; // its nest count reads 0: every drop clears it
            owed[owedN++] = body; // depth stands: the open one became an owed one
        } else {
            depth--;
            lapsed++;
        }
    }

    /** Whether the open ship bracket's lift still stands: the hull reads exactly the
     *  value it was lifted to, so no hull write landed since. False with no lift and on a faulted read. */
    private boolean liftStands() {
        try {
            return pre > 0f && open.getHitpoints() == lift;
        } catch (Throwable t) {
            mirrorFaults++;
            return false;
        }
    }

    /** The body table of the class note, for a tagged round; its capped and replica-missile rows open a bracket.
     *  The foe's capped row needs the foe's cap listener on the body:
     *  with none, no cap would close a capped bracket, so that foe is ruled by the
     *  rows below. The capped open is clocked. */
    private void rule(OwnAutofireStreamLane.Tag tag, Object round, CombatEntityAPI target, DamageAPI damage,
            boolean shieldHit) {
        tag.hits++; // every tagged damage event, whatever the body: a round can hit again, the tag is never consumed
        if (target != null && target == plugin.ownShip) {
            own++;
        } else if (target instanceof ShipAPI) {
            ShipAPI ship = (ShipAPI) target;
            if (ship.isHulk() || !ship.isAlive()) {
                dead++;
            } else if (plugin.replicaBody.remoteBodyFullyTreated(ship)
                    || (ship == plugin.foeShip && ship.hasListenerOfClass(HullCapLane.FoeDamageCap.class))) {
                capped++;
                long t0 = System.nanoTime();
                open(tag, round, ship, damage, shieldHit, true);
                openCost.add(System.nanoTime() - t0);
            } else if (ship.hasListenerOfClass(HullCapLane.RemoteDamageCap.class)
                    || ship.hasListenerOfClass(HullCapLane.FoeDamageCap.class)) {
                capStale++;
            } else {
                capless++;
                open(tag, round, ship, damage, shieldHit, false);
            }
        } else if (target instanceof MissileAPI) {
            MissileAPI m = (MissileAPI) target;
            MissilePoseLane.Twin twin = plugin.missileLane.twins.get(m);
            if (twin != null && !twin.own) {
                openMissile(tag, m, twin.sourceEntityId);
            } else {
                missile++;
            }
        } else {
            other++;
        }
    }

    /**
     * Opens the bracket on a live ship: {@code cap} false = a body with no hull cap, true = a capped replica.
     * The record is set BEFORE the writes and each write has its own try, so a fault in one never skips the
     * next (on a body with no cap the lift is its only death guard) and the close puts back exactly what was
     * armed.
     *
     * <ol>
     * <li>SHIELD HIT ONLY, the flux headroom. The amount is the record's damage times the shooter's
     *     damage-to-shields stat where that is above 1, the stat the engine reads from the damage record;
     *the ceiling is linear in its damage argument, so the
     *     window takes the product. A need over the body's whole capacity is RESIDUE: not armed. An arm
     *     that still comes back with no window is counted: {@link #shieldUnarmed}.
     * <li>The whole armor grid is snapshotted (false = no grid, or another snapshot is armed: no restore).
     * <li>Weapons and engines take nothing from this apply: a keyed 0 on each damage-taken stat that does not
     *     already read 0 (one that does is covered by another key and is left alone).
     * <li>The hull is read. On a hull or armor hit whose worst case would leave it at or under the cap's floor
     *     (the hull cap's own test), it is LIFTED by that worst case plus the floor: the engine plays the full
     *     hit and its death test stays out of reach (the engine's hull setter has no upward clamp).
     *The lifted value is kept ({@link #lift}).
     * <li> CAPPED ONLY, last: the hull ledger's wire-acked window opens at the round's own
     *     tick ({@link #roundTick}), before the body's cap is asked. The cap's report books this apply into it
     *     and {@link #capClose} reverses that booking.
     * </ol>
     */
    private void open(OwnAutofireStreamLane.Tag tag, Object round, ShipAPI victim, DamageAPI damage,
            boolean shieldHit, boolean cap) {
        open = victim;
        depth++;
        pre = Float.NaN;
        openCapped = cap;
        ledgerWindow = 0L;
        ownReported = false;
        lift = Float.NaN;
        tagFacts(tag, -1L);
        if (shieldHit) {
            try {
                ShipAPI source = round instanceof DamagingProjectileAPI
                        ? ((DamagingProjectileAPI) round).getSource() : null;
                MutableShipStatsAPI dealt = damage.getStats();
                float m = dealt == null ? 1f : dealt.getDamageToTargetShieldsMult().getModifiedValue();
                float amount = damage.getDamage() * (m > 1f ? m : 1f); // a NaN stat reads 1
                float need = WireAckedFluxWindow.shieldFluxCeiling(victim, amount, damage.getType(), source);
                if (WireAckedFluxWindow.overFluxCap(victim, need)) {
                    ovlRes++;
                    ovl = " ovl=res";
                } else {
                    flux = WireAckedFluxWindow.arm(victim, amount, damage.getType(), source);
                    if (flux == null) {
                        shieldUnarmed++;
                    }
                    ovl = flux == null ? " ovl=unarmed" : " ovl=fit";
                }
                // The zero-flux boost read, last: a fault here skips no arm
                FluxTrackerAPI ft = victim.getFluxTracker();
                boostOpen = ft != null && ft.isEngineBoostActive();
            } catch (Throwable t) {
                openFaults++;
            }
        }
        try {
            armorArmed = plugin.replicaBody.snapshotWireAckedArmor(victim);
        } catch (Throwable t) {
            openFaults++;
        }
        try {
            MutableShipStatsAPI stats = victim.getMutableStats();
            MutableStat w = stats.getWeaponDamageTakenMult();
            MutableStat e = stats.getEngineDamageTakenMult();
            weapons = w != null && w.getModifiedValue() != 0f ? w : null;
            engines = e != null && e.getModifiedValue() != 0f ? e : null;
            ReplicaBodyLane.zeroOwnComponents(weapons, engines);
        } catch (Throwable t) {
            openFaults++;
        }
        try {
            pre = victim.getHitpoints();
            if (!shieldHit) {
                float ub = HullCapBound.upperBound(victim, damage, round, plugin.ownShip);
                float floor = Math.max(1f, PredictKnobConfig.FOE_HULL_FLOOR_FRAC * victim.getMaxHitpoints());
                if (ub > 0f && !(pre - ub > floor)) {
                    float to = pre + ub + floor;
                    if (Float.isFinite(to)) {
                        victim.setHitpoints(to);
                        lift = to;
                        lifted++;
                    } else {
                        openFaults++;
                    }
                }
            }
        } catch (Throwable t) {
            openFaults++;
        }
        if (cap) {
            try {
                ledgerWindow = plugin.hullLane.beginWireAckedApplyStream(roundTick(tag, round));
                tagT = plugin.dmgWitness.enabled ? roundTick(tag, round) : 0L; // the begin's T: the same pure read
            } catch (Throwable t) {
                openFaults++;
            }
        }
    }

    /**
     * The server tick a tagged round's hit is booked at: the label its place matched at
     * the draw plus the labels it has flown on its own clock since, at the live server tick rate. A round that
     * is no projectile, or whose draw time was never read, has flown none. Always in
     * {@code [0, Long.MAX_VALUE]}: the ledger reads a negative tick as unknown and lets it take any live
     * credit, so none may leave here. A negative draw label (no server tick is one) reads 0, the oldest tick
     * there is; the add saturates at the top instead of wrapping ({@link OwnStreamRoundLaw#drawLabel}).
     */
    static long roundTick(OwnAutofireStreamLane.Tag tag, Object round) {
        float flown = round instanceof DamagingProjectileAPI
                ? ((DamagingProjectileAPI) round).getElapsed() - tag.drawElapsed : Float.NaN;
        return OwnStreamRoundLaw.drawLabel(Math.max(0L, tag.drawLabel),
                OwnStreamRoundLaw.flownLabels(flown, ServerTickRate.ticksPerSecond()));
    }

    /**
     * Opens the missile bracket on a replica missile: the record first, then the
     * hitpoints read and lifted by {@link #MSL_LIFT}. A read that is not finite lifts nothing (counted
     * {@link #mslFaults}); the bracket still pairs with its report.
     */
    private void openMissile(OwnAutofireStreamLane.Tag tag, MissileAPI m, long src) {
        openMsl = m;
        depth++;
        mslPre = Float.NaN;
        tagFacts(tag, src);
        try {
            float hp = m.getHitpoints();
            float to = hp + MSL_LIFT;
            if (Float.isFinite(to)) {
                mslPre = hp; // set before the write: a put-back always follows an attempted lift
                m.setHitpoints(to);
                mslLift++;
            } else {
                mslFaults++;
            }
        } catch (Throwable t) {
            mslFaults++;
        }
    }

    // ==== the close ==================================================================================================

    /**
     * The engine-level report. Idle (no report awaited) = one field test. The open bracket's own report (its
     * body or missile is the target) closes it, except a capped bracket: there it only
     * lowers the depth, once, and the body's cap closes it in the ship-level report that follows. The late
     * report of an orphan-closed bracket is counted and writes its parked hull back, nothing else;
     * one that a nested apply still owes on that body ({@link #owedNest}) is counted
     * off and writes nothing. Any other report is not this bracket's. FIRST, the
     * zero-report rule of the class note: a report with no hull and no armor damage on the open body with its
     * lift standing, on the open missile with its lift standing, or on a parked body, is counted
     * ({@link #zeroInner}) and pairs with nothing.
     */
    @Override
    public void reportDamageApplied(Object source, CombatEntityAPI target, ApplyDamageResultAPI result) {
        if (depth == 0) {
            return;
        }
        try {
            if (open != null && target == open) {
                innerZero = false; // ONLY a report on the open body ends the latch (close() and reset() clear it too)
                if (!ownReported && zero(result) && liftStands()) {
                    innerZero = true; // the body's caps report next, for this same apply
                    zeroInner++;
                    return;
                }
                if (!openCapped) {
                    depth--;
                    closes++;
                    boostLost();
                    hitRow("capless", result, pre, false);
                    close(false);
                    return;
                }
                if (!ownReported) {
                    ownReported = true;
                    depth--;
                    streamTok(boostLost());
                    return;
                }
                // a capped bracket whose own report already ran: this one is not its own (the owed list below)
            }
            if (openMsl != null && target == openMsl) {
                if (zero(result) && openMsl.getHitpoints() == mslPre + MSL_LIFT) {
                    zeroInner++; // the lift stands: the engine's write is yet to come
                    return;
                }
                depth--;
                hitRow("missile", result, mslPre, mslKilled());
                putMissile();
                return;
            }
            for (int i = owedN - 1; i >= 0; i--) {
                if (owed[i] == target) {
                    if (owedPre[i] > 0f && zero(result)) {
                        // Before the nest count: an unasked zero apply was never counted there. An ASKED shield
                        // apply reports zero too and is eaten here, its nest count left standing: the late report
                        // then counts off as nested and the park waits for the frame step.
                        zeroInner++;
                        return;
                    }
                    if (owedNest[i] > 0) {
                        owedNest[i]--; // a nested apply's own report on that body: the late one is still to come
                        nestedInner++;
                        return;
                    }
                    nested++;
                    lapsed += owedN - 1 - i; // owed applies nested inside this one whose report never came
                    dropOwedFrom(i, true);
                    return;
                }
            }
        } catch (Throwable t) {
            reportFaults++;
        }
    }

    /** The open bracket's tag facts ({@link #tagEv} and the rest); a ship
     *  bracket passes -1 as the source id. */
    private void tagFacts(OwnAutofireStreamLane.Tag tag, long src) {
        tagEv = tag.evTick;
        tagMount = tag.mount;
        tagHit = tag.hits; // rule() already counted this hit
        tagT = 0L;
        tagSrc = src;
        ovl = null;
        boostOpen = false;
    }

    /** At a ship bracket's own report, the zero-flux boost its open read
     *  live is read again; off now = counted {@link #boost}. Its own try, so a fault never skips the close. */
    private boolean boostLost() {
        if (!boostOpen) {
            return false;
        }
        boostOpen = false;
        try {
            FluxTrackerAPI ft = open.getFluxTracker();
            if (ft != null && !ft.isEngineBoostActive()) {
                boost++;
                return true;
            }
        } catch (Throwable t) {
            reportFaults++;
        }
        return false;
    }

    /**
     * The capped bracket's stream token, composed at its own report (the
     * engine reports here before the body's cap) and taken as a one-shot by the cap's damage-witness row; built
     * only while that witness prints rows. {@code lift} = the hull lifted above the pre-apply read (0 = none). A
     * shield hit adds its flux verdict ({@code fit} = the headroom was armed, {@code res} = over the body's whole
     * capacity, {@code unarmed} = the arm came back empty) and {@code boost} (1 = the zero-flux boost the open
     * read live is off now). A cap close that runs before this report finds no token: its row carries none.
     */
    private void streamTok(boolean boostOff) {
        if (plugin.dmgWitness.enabled) {
            plugin.dmgWitness.streamTok = " own=1 stream=1 evTick=" + tagEv + " mount=" + tagMount + " hit#=" + tagHit
                    + " T=" + tagT + " cls=cap lift=" + (Float.isNaN(lift) ? "0" : Float.toString(lift - pre))
                    + (ovl == null ? "" : ovl + " boost=" + (boostOff ? 1 : 0));
        }
    }

    /**
     * The one row of a tagged hit that opened a capless or a missile bracket
     * (no cap row carries it), at that bracket's own report: the victim's wire id (a ship's through the plugin's
     * local-ship map, its no-target value when unmapped; a missile's source entity id), the discharge's tick and
     * mount, the hull damage the engine dealt, the pre-apply hull or hitpoints, and whether the missile read no
     * hitpoints left. Built only while the watch log takes rows; its own try, so a fault never skips the close.
     */
    private void hitRow(String cls, ApplyDamageResultAPI result, float hpPre, boolean killed) {
        if (!PilotWatchLog.rowsEnabled()) {
            return;
        }
        try {
            long id = open != null ? plugin.wireIdForLocalShip(open) : tagSrc;
            PilotWatchLog.info("own-stream hit cls=" + cls + " id=" + id + " evTick=" + tagEv + " mount=" + tagMount
                    + " dealt=" + (result == null ? Float.NaN : result.getDamageToHull()) + " hpPre=" + hpPre
                    + " mslKilled=" + (killed ? 1 : 0));
        } catch (Throwable t) {
            reportFaults++;
        }
    }

    /** The open missile reads no hitpoints left at its own report, before
     *  the put-back = counted {@link #mslLocalKill}. */
    private boolean mslKilled() {
        try {
            if (openMsl.getHitpoints() <= 0f) {
                mslLocalKill++;
                return true;
            }
        } catch (Throwable t) {
            mslFaults++;
        }
        return false;
    }

    /** Whether a report holds no hull and no armor damage: a NaN or a negative figure
     *  reads as none, a null record as some (it then pairs as it did before the rule). */
    private static boolean zero(ApplyDamageResultAPI r) {
        return r != null && !(r.getDamageToHull() > 0f) && !(r.getTotalDamageToArmor() > 0f);
    }

    /**
     * Forgets {@link #owed} from index {@code from} up; the depth follows. Every hull
     * parked among them is written back first, newest first, so a body's oldest pre-apply read is the one
     * that stays: {@link #parkedPut} for the entry at {@code from} when {@code late} (its own late report met
     * it), {@link #parkedPutStep} for every other.
     */
    private void dropOwedFrom(int from, boolean late) {
        for (int i = owedN - 1; i >= from; i--) {
            float hull = owedPre[i];
            if (hull > 0f) {
                if (late && i == from) {
                    parkedPut++;
                } else {
                    parkedPutStep++;
                }
                putHull((ShipAPI) owed[i], hull); // a parked body is always a ship bracket's
            }
            owed[i] = null;
            owedPre[i] = 0f;
            owedNest[i] = 0;
        }
        depth -= owedN - from;
        owedN = from;
    }

    /** Writes a pre-apply hull back through the plugin's hull mirror (held above 0,
     *  capped at the body's max); false = refused or faulted, each counted. The close's and the park's. */
    private boolean putHull(ShipAPI body, float hull) {
        try {
            if (plugin.mirrorHull(body, hull)) {
                return true;
            }
        } catch (Throwable t) {
            mirrorFaults++;
        }
        mirrorMiss++;
        return false;
    }

    /**
     * The ONE ordered close over the open ship bracket's record, shared by the report, a cap's close, the orphan
     * close and the frame step; a no-op with no ship bracket open. The record is cleared as it is read and every
     * write has its own try and its own fault counter, so a fault never leaves a bracket open and never skips a
     * later write. The order is the wire-acked presenter's ({@link ReplicaBodyLane#applyWireAckedHit}): hull,
     * flux, armor, components; a capped bracket's ledger reversal and window end sit
     * between the hull and the flux.
     *
     * <p> A capped close is clocked whole, into the meter its armor restore picks. A
     * capped bracket still marked by a cap that is not the current one, closed here by anything but the
     * current cap, counts {@link #closeOrphanCap}.
     *
     * @param keepLift the orphan close of a standing lift: no hull write, the caller parks the pre-apply hull
     */
    private void close(boolean keepLift) {
        ShipAPI victim = open;
        if (victim == null) {
            return;
        }
        open = null;
        boolean clocked = openCapped; // the capped close is the clocked one
        long t0 = clocked ? System.nanoTime() : 0L;
        long window = ledgerWindow;
        ledgerWindow = 0L;
        openCapped = false;
        ownReported = false;
        innerZero = false;
        plugin.dmgWitness.streamTok = ""; // a stream one-shot no cap took never rides another row
        if (staleCap) {
            staleCap = false;
            closeOrphanCap++;
        }
        float hull = pre;
        pre = Float.NaN;
        lift = Float.NaN;
        // the hull back to its pre-apply read: a lifted hull comes DOWN, a dealt one comes up (a kept lift: later)
        boolean mirrored = keepLift || putHull(victim, hull);
        // a body with no hull cap has no hull-ledger record of this apply: nothing to undo between the hull
        // write and the flux restore. A capped body's cap booked the apply into this bracket's window: the hull
        // reads its pre-apply value again (a parked one will), so the booking is reversed WHENEVER the hull
        // write landed or is parked, not only when the hull rose, and then the window ends
        if (window != 0L) {
            if (mirrored) {
                try {
                    plugin.hullLane.undoWireAckedApply(window);
                } catch (Throwable t) {
                    undoFaults++;
                }
            }
            try {
                plugin.hullLane.endWireAckedApply(window);
            } catch (Throwable t) {
                endFaults++;
            }
        }
        WireAckedFluxWindow f = flux;
        flux = null;
        if (f != null) {
            try {
                if (!f.restore()) {
                    fluxFaults++;
                }
                if (f.stoppedOverload) {
                    ovlStop++;
                }
            } catch (Throwable t) {
                fluxFaults++;
            }
        }
        boolean wrote = false;
        if (armorArmed) {
            armorArmed = false;
            try {
                // stamps consumed, one decal batch; the restore counts itself only when it wrote a cell
                int restored = plugin.replicaBody.wireAckedArmorRestored;
                plugin.replicaBody.restoreWireAckedArmor(victim, plugin.hullLane.armorCells());
                wrote = plugin.replicaBody.wireAckedArmorRestored != restored;
            } catch (Throwable t) {
                armorFaults++;
            }
        }
        MutableStat w = weapons;
        MutableStat e = engines;
        weapons = null;
        engines = null;
        if (w != null || e != null) {
            try {
                ReplicaBodyLane.releaseOwnComponents(w, e);
            } catch (Throwable t) {
                compFaults++;
            }
        }
        if (clocked) {
            (wrote ? closeWroteCost : closeCost).add(System.nanoTime() - t0);
        }
    }

    /**
     * The missile bracket's close, shared by the report, the orphan close and the frame
     * step; a no-op with no missile bracket open. It writes the pre-apply hitpoints back and nothing else: a
     * missile has no flux, armor, component or ledger write of the bracket's.
     */
    private void putMissile() {
        MissileAPI m = openMsl;
        if (m == null) {
            return;
        }
        openMsl = null;
        float hp = mslPre;
        mslPre = Float.NaN;
        if (Float.isNaN(hp)) {
            return; // nothing was lifted (counted at the open)
        }
        try {
            m.setHitpoints(hp);
            mslPut++;
        } catch (Throwable t) {
            mslFaults++;
        }
    }

    // ==== the capped close, from the body's hull cap =================================================================

    /**
     * The 1v1 foe cap's close call: the ONE call in the finally of its report, after
     * everything that report books. No ship bracket open = one field test. This cap is current while its target
     * is the plugin's foe body.
     */
    void capCloseFoe(CombatEntityAPI target) {
        if (open == null) {
            return;
        }
        try {
            if (openCapped && target == open) {
                capClose(target == plugin.foeShip, target);
            }
        } catch (Throwable t) {
            capCloseFaults++;
        }
    }

    /**
     * A remote cap's close call: the ONE call in the finally of its report. No ship
     * bracket open = one field test. The cap is current while the entity registry still maps its entity's id
     * ({@code entity.entityId}, any sign) to this very entity AND that entity's body is the target: a dropped
     * station band is removed from the registry while its cap object stays on the body. The registry probe
     * boxes the id, so it is read only once a capped bracket is open on the target.
     */
    void capCloseRemote(PredictReconcileCombatPlugin.RemoteEntity entity, CombatEntityAPI target) {
        if (open == null) {
            return;
        }
        try {
            if (openCapped && target == open) {
                capClose(plugin.remoteEntities.get(entity.entityId) == entity && entity.ship == target, target);
            }
        } catch (Throwable t) {
            capCloseFaults++;
        }
    }

    /**
     * The capped bracket's close, reached from a hull cap's report. Nothing unless a
     * capped bracket is open on {@code target}. A cap that is not the body's current one closes nothing and
     * marks the bracket, which waits for the current cap's report, else for the next modify or the frame
     * step. The current cap runs the ordered close, the ledger's two writes included.
     * The mark counts once a bracket, by how it ends: closed here by the current cap = {@link #capRebound}
     * (ordinary on a re-bound body); closed any other way = {@link #closeOrphanCap}, in the close.
     * Nothing either, not even the mark, while the last report on the open body was read
     * as a nested zero apply's ({@link #innerZero}): the cap reports after it are that apply's, not this
     * bracket's, whichever cap carries them and whatever was reported on other bodies in between.
     *
     * @param current whether the calling cap is the current cap of {@code target}
     */
    void capClose(boolean current, CombatEntityAPI target) {
        if (open == null || !openCapped || target != open || innerZero) {
            return;
        }
        if (!current) {
            staleCap = true;
            return;
        }
        if (staleCap) {
            staleCap = false;
            capRebound++;
        }
        if (!ownReported) {
            capFirst++; // the own report has not run: this close is its pairing too
            depth--;
        }
        capCloses++;
        close(false);
    }

    // ==== the frame step and the round reset =========================================================================

    /**
     * Once a frame, from the head of the plugin's pre-core input step (outside any damage apply): a bracket
     * still open here never saw its own report (the apply threw, or its report was not paired), so it is closed
     * now, and the owed list is dropped (a late report arrives inside the same outer apply, never a frame
     * later). A capped bracket whose own report ran awaits no report and is still open: it is closed here too,
     * as is an open missile bracket. A hull still parked beside an owed body is written
     * back here: no apply is in flight, so no lift guards anything. Idle = two field tests.
     */
    void frameStep() {
        if (depth != 0 || open != null) {
            settle();
        }
    }

    private void settle() {
        try {
            if (open != null) {
                if (ownReported) {
                    capMissed++;
                }
                frameCloses++;
                close(false);
            }
            if (openMsl != null) {
                frameCloses++;
                putMissile();
            }
        } catch (Throwable t) {
            frameFaults++;
        }
        lapsed += owedN;
        dropOwedFrom(0, false);
        depth = 0;
    }

    /** A round reset: the frame step's close first, a parked hull's write included,
     *  then no record, no owed body and depth 0. Counters stay. */
    void reset() {
        frameStep();
        open = null;
        pre = Float.NaN;
        flux = null;
        armorArmed = false;
        weapons = null;
        engines = null;
        openCapped = false;
        ledgerWindow = 0L;
        ownReported = false;
        lift = Float.NaN;
        staleCap = false;
        innerZero = false;
        openMsl = null;
        mslPre = Float.NaN;
        for (int i = 0; i < OWED_MAX; i++) {
            owed[i] = null;
            owedPre[i] = 0f;
            owedNest[i] = 0;
        }
        owedN = 0;
        depth = 0;
    }
}
