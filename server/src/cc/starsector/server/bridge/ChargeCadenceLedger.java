package cc.starsector.server.bridge;

import cc.starsector.server.runtime.SimTickRate;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * The charge-cadence ledger: holds a declared fire stream's chargeup rate to the idle time the
 * weapon's own server-side chargeup machine spent.
 *
 * <p><b>WHY.</b> A declared discharge is served by force-firing the named mount, and
 * {@link WeaponChargeupPreAdvance} pre-pays the chargeup the client's engine already ran, so the
 * newborn lands on the serve frame. The engine's own gate on a force-fire floors the refire
 * (cooldown) only: a client that declared at each cooldown end skipped every chargeup, a Gauss
 * Cannon firing at 2.06x its held-trigger rate with no reject and no demote.
 *This ledger makes each pre-pay draw on server-earned
 * idle time: one credit per weapon OBJECT, in machine-seconds (the unit of the machine's
 * chargeTime); a pre-pay is all-or-nothing; a declaration whose chargeup is not covered yet WAITS
 * at the head, it is never rejected. There is no mirror of the machine: no dt carry, elapsed or
 * cooldown read.
 *
 * <p><b>The credit.</b> No entry = full credit (first sight, or an entry that idled back to its
 * cap and left). {@link #onPrepaid} opens an entry at {@code p + tolSeconds * f * tm} and marks
 * {@code p} owed; the next {@link #tick} resolves it: a birth (the machine reads firing, or the
 * posted ray was consumed by the engine's onFire dispatch) debits {@code p} less the serve-frame
 * correction; no birth (the engine refused the force-fire) debits nothing and credits the step.
 * Each step the machine reads IDLE earns {@code f * step * tm}, each mult the larger of this read
 * and the last. {@code f} = the ship's RoF mult for the weapon's type, {@code tm} = the ship's time
 * mult: the engine advances a ship {@code step * tm} per sim step, and a firing weapon's machine
 * {@code f} times that.
 *
 * <p><b>The cap</b> is {@code min(C, earned) + tolSeconds * f * tm} on live reads. The credit has
 * two parts: {@code earned}, the idle the machine banked since its last debit (a chargeup at
 * most), and the forgiveness. A debit spends the earned part, so what stays is the forgiveness
 * alone, re-trimmed every tick to the LIVE mults: a bank opened under a high RoF / time mult is
 * never spent at a lower one, where the same machine-seconds are worth more real time.
 *
 * An IDLE entry at its FULL
 * cap, {@code C + tolSeconds * f * tm} (a whole chargeup re-earned), leaves.
 *
 * <p><b>Errs toward the honest player.</b> The step in which the machine went IDLE is credited in
 * full. The engine advances an IDLE machine UNSCALED by an RoF mult above 1, so each IDLE frame a
 * cycle spends (the serve frame, and each between-shot frame of a burst) costs the server's machine
 * {@code (f - 1) * step} that a faster-framed client loses only in part: the debit credits back
 * {@code burst * (f - 1) * step * tm}, per burst shot. A mult change credits the larger read;
 * first sight is full; an unreadable chargeTime gates nothing. Two gaps over-debit instead, the
 * cheat-safe side, one chargeup of credit each: a server without the birth feed debits every
 * pre-pay, and a posted ray drained before the tick read it (the registry's cap, the round line)
 * reads as a birth.
 *
 * <p><b>The forgiveness</b> is held in SECONDS, never in sim ticks: a 60 Hz and a 120 Hz server
 * forgive the same real idle time. Production = {@link #FORGIVENESS_SECONDS}; a wait imposed on an
 * honest player is a product decision, never a tuning constant.
 *What it buys and costs: a declared stream
 * leads a held trigger by at most one chargeup plus the forgiveness per idle gap (the opening shot
 * after an idle of {@code (C + tolSeconds * f * tm) / (f * tm)} skips its chargeup, every gap), and
 * its sustained cycle is at most one sim step shorter than a held trigger's, plus {@code (f - 1) / f}
 * of a step above an RoF mult of 1. Lateness does NOT add up across network hitches that each fit
 * inside the forgiveness. ONE hitch longer than the forgiveness plus the head's timeout window drops
 * a shot that a serve without this ledger would fire. At an RoF mult of 1 or below the per-cycle
 * slack is about zero, so lateness past the forgiveness does not decay while the trigger stays held;
 * it ends when the trigger is released for that long.
 *
 * <p><b>The block-grace slack.</b> The credit prices an idle gap, never a BLOCK: while the engine
 * refuses the trigger for a state that aborts a chargeup ({@link Reads#fireBlocked}: overload, vent,
 * the weapon disabled, a system's forced idle) a held trigger charges nothing, yet the credit keeps
 * earning, so a declared stream leaves every block a chargeup plus the forgiveness ahead. The slack
 * is one more float per weapon OBJECT, {@code x} in machine-seconds, kept beside the credit on the
 * credit's own reads: it opens with the first served pre-pay at {@code p + tolSeconds * f * tm},
 * takes every debit the credit takes, earns every unit the credit earns EXCEPT on a blocked step,
 * and is capped at {@code C + tolSeconds * f * tm} on live reads. A block longer than the grace
 * wipes a positive slack to 0; a shorter one only withholds its own units. The grace is held in
 * SECONDS of step, like the forgiveness; production = {@link #DEFAULT_GRACE_SECONDS}, the
 * forgiveness plus the head's timeout window. The slack's test is
 * {@code x + tolSeconds * f * tm >= C}. A slack state OUTLIVES its entry: when the entry idles
 * back to its cap and leaves, the state goes dormant and is stepped alone every tick (alive,
 * blocked, then the credit's four reads), so a block is remembered across the credit's full
 * reset, and a later pre-pay never resets the state. It ends when its ship reads not alive, the
 * round restarts, a step amount is unreadable or one of its reads throws. That alive read is the
 * only prune a state gets for a ship that leaves the fight without dying, so {@link Reads#alive}
 * must answer false for a ship the engine no longer holds.
 *
 *
 * <p><b>A shadow unless built to gate.</b> Built without {@code gateOnX} (the default) the slack
 * decides nothing: {@link #chargePaid} answers on the credit alone, and {@link #onPrepaid} counts
 * each served pre-pay the slack's test would have refused ({@code chg_x_would_refuse}) and the
 * idle ticks it was short by ({@code chg_x_short_ticks}). The shadow's slack still takes the debit
 * of a shot the gate would have held, so after the first count it runs below the gating slack:
 * the two counts say THAT the gate would bite and how hard the stream leans on it, never how many
 * shots it would cost. Built with {@code gateOnX}, the test is ANDed into the gate (also for a
 * weapon with a dormant state and no entry) and each refusal counts {@code chg_x_refused}.
 *
 * <p><b>What the slack still accepts.</b> {@link #tick} runs before the step's engine advance, so
 * the blocked read at tick k describes step k, the step about to run, while the unit that tick
 * credits is the step before's: a block withholds its own length in units, one step early.
 * Accepted on top of the credit's steady per-cycle slack (above): one chargeup plus one
 * forgiveness per weapon life (the opening state), one forgiveness after any block (the test adds
 * it to a wiped slack), and one step per vent the blocked read cannot see (a block that begins
 * inside the step, after the tick's read). NOT bounded here: a forced idle also ends a running
 * cooldown, so a forced idle pulsed at each cooldown skips the refire delay and about doubles the
 * births, under the credit alone as much as under the slack.
 *
 * <p>Sim thread only, no locking; every instance is self-contained (no static holder): its owner
 * builds it with its {@link Reads}. A read that throws never reaches the sim step and counts one
 * {@code chg_faults}: inside {@link #tick} it also costs that weapon its entry and its slack state
 * (full credit, the serve without the ledger), inside the gate it answers true, inside the pre-pay
 * it books nothing. The blocked read is the exception: its throw answers "not blocked", keeps both
 * and counts {@code chg_block_faults}. A fault met on a dormant state (a read the credit alone
 * would not have made, or an unreadable step with no entry left) counts {@code chg_faults} too.
 * Meters are cumulative over the instance's life; {@code chg_prepays == chg_debits + chg_refused}
 * once no pre-pay is owed (an owed pre-pay that leaves with its entry counts as debited).
 * {@code chg_restarts} counts ticks at or below the last (each a new round); more than one a round = a
 * tick that failed to rise, which clears the ledger every step and so opens the gate.
 * {@code chg_x_states} = slack states now; {@code chg_x_reads} = slack-state steps, live or dormant,
 * one blocked read each; {@code chg_x_wipes} = wipes that lowered a slack; {@code chg_x_gate} = 1
 * when the slack gates.
 *
 *
 */
public final class ChargeCadenceLedger {

    /** The production forgiveness, in real seconds of machine idle (see the class doc). */
    public static final float FORGIVENESS_SECONDS = 1.0f;

    /**
     * The production block grace, in real seconds of step: the forgiveness plus the head's timeout
     * window ({@link PilotApplyState#DECLARED_FIRE_TIMEOUT_TICKS} at the default tick rate). A block
     * no longer than this never wipes a slack (see the class doc).
     *
     */
    public static final float DEFAULT_GRACE_SECONDS = FORGIVENESS_SECONDS
            + PilotApplyState.DECLARED_FIRE_TIMEOUT_TICKS / (float) SimTickRate.DEFAULT_TICKS_PER_SECOND;

    /** The gate's float tolerance on {@code credit >= C} (machine-seconds). */
    private static final float PAID_EPS = 1e-4f;

    /**
     * The live engine reads the ledger needs, one weapon / ship at a time. Weapons and ships are
     * opaque objects (identity only). A read that cannot be made THROWS: it costs that weapon its
     * entry (full credit) and one {@code chg_faults} count (see the class doc). It never answers a
     * guess: a mult guessed as 1 narrows the gate for a buffed honest player, and a chargeTime
     * guessed as "nothing to gate" opens it uncounted.
     */
    public interface Reads {
        /** The weapon's machine is out of IDLE (charging, charged, cooling down or mid-burst). */
        boolean firing(Object weapon);

        /** The machine's live chargeTime in machine-seconds: 0 inside a burst, NaN = unbound (the server runs its own chargeup). */
        float chargeTime(Object weapon);

        /** The ship's RoF mult for the weapon's type; NaN or {@code <= 0} reads 1. */
        float rof(Object weapon);

        /** The ship's time mult; NaN or {@code <= 0} reads 1. */
        float timeMult(Object ship);

        /** The ship is alive and not a hulk. */
        boolean alive(Object ship);

        /** The serve's posted ray for this ship + mount is gone (a birth); TRUE where no birth feed runs. */
        boolean birthSeen(Object ship, int mountIndex);

        /** The weapon's burst size (shots per chargeup), {@code >= 1}. */
        int burstSize(Object weapon);

        /**
         * The server's own engine refuses this weapon's trigger on the step about to run, for a
         * state that ABORTS a running chargeup: the ship overloaded or venting, the weapon disabled,
         * a ship system's forced idle. NOT blocked: phase / cloak, the bare force-no-fire flag, flux
         * short, no ammo. The default answers false: a Reads without this read runs the slack with
         * no blocks. PROXY: the engine has no getter for a forced idle, so an implementation reads it
         * as the weapon's force-no-fire flag AND the ship's own system in its state IN; the bare
         * flag alone and a system state alone are not blocked. A system that sets the flag while
         * KEEPING a running chargeup reads blocked all the same and would bill an honest player once
         * the slack gates: {@code chg_x_would_refuse} is the count that names it. Unlike the other
         * reads this one may throw without cost: a throw answers "not blocked" and counts
         * {@code chg_block_faults}.
         */
        default boolean fireBlocked(Object weapon) {
            return false;
        }
    }

    private static final class Entry {
        Object ship;
        int mount;
        float credit;
        /** Idle machine-seconds credited since the last debit: the part of the credit that is a re-earned chargeup. */
        float earned;
        float owed;
        int owedCount;
        int burst;
        float prevF;
        float prevTm;
        /** This weapon's slack state: opened with the entry or before it, never null. */
        Slack slack;
    }

    /**
     * One weapon's block-grace slack (see the class doc): opened by the first served pre-pay, it
     * outlives the {@link Entry} and is never reset by a later pre-pay.
     *
     */
    private static final class Slack {
        Object ship;
        /** The signed slack in machine-seconds; the shadow's can run far below 0. */
        float x;
        /** The running block's length in seconds of step; 0 after a charged step that was not blocked. */
        float blockedRun;
        float prevF;
        float prevTm;
        /** An {@link Entry} holds this weapon and steps the state; false = dormant, stepped alone. */
        boolean live;
        /** The tick of the last live step: a state that went dormant on a tick is not stepped again on it. */
        long steppedTick = Long.MIN_VALUE;
    }

    private final float tolSeconds;
    private final float graceSeconds;
    private final boolean gateOnX;
    private final Reads reads;
    private final IdentityHashMap<Object, Entry> entries = new IdentityHashMap<>();
    private final IdentityHashMap<Object, Slack> slacks = new IdentityHashMap<>();
    private long lastTick = Long.MIN_VALUE;
    /** The last readable step amount, 0 before one: what turns a slack shortfall into idle ticks. */
    private float lastStep;
    private long prepays;
    private long debits;
    private long refused;
    private long pruned;
    private long faults;
    private long restarts;
    private long xReads;
    private long xWouldRefuse;
    private long xShortTicks;
    private long xRefused;
    private long xWipes;
    private long blockFaults;

    /**
     * The default grace, the slack as a shadow.
     *
     * @param tolSeconds the forgiveness in real seconds, finite and {@code >= 0}
     *                   (production {@link #FORGIVENESS_SECONDS})
     * @param reads      the live engine reads for the weapons this ledger will hold
     */
    public ChargeCadenceLedger(float tolSeconds, Reads reads) {
        this(tolSeconds, DEFAULT_GRACE_SECONDS, false, reads);
    }

    /**
     * @param tolSeconds   the forgiveness in real seconds, finite and {@code >= 0}
     *                     (production {@link #FORGIVENESS_SECONDS})
     * @param graceSeconds the block grace in real seconds of step, finite and {@code >= 0}
     *                     (production {@link #DEFAULT_GRACE_SECONDS}; 0 = the first blocked step wipes)
     * @param gateOnX      true = the slack's test gates beside the credit; false = a counted shadow
     * @param reads        the live engine reads for the weapons this ledger will hold
     */
    public ChargeCadenceLedger(float tolSeconds, float graceSeconds, boolean gateOnX, Reads reads) {
        if (!(tolSeconds >= 0f) || Float.isInfinite(tolSeconds)) {
            throw new IllegalArgumentException("tolSeconds must be finite and >= 0: " + tolSeconds);
        }
        if (!(graceSeconds >= 0f) || Float.isInfinite(graceSeconds)) {
            throw new IllegalArgumentException("graceSeconds must be finite and >= 0: " + graceSeconds);
        }
        if (reads == null) {
            throw new IllegalArgumentException("reads must not be null");
        }
        this.tolSeconds = tolSeconds;
        this.graceSeconds = graceSeconds;
        this.gateOnX = gateOnX;
        this.reads = reads;
    }

    /**
     * Once a sim step, BEFORE the step's serves (the gate, the pre-pays and their ray posts):
     * resolves each owed pre-pay, credits the step just run to every IDLE machine, caps, and lets
     * an IDLE entry at its cap leave. A tick number at or below the last one is a new round
     * restarting the count: the ledger clears. A dead or hulked ship's entries are pruned. Each
     * entry's slack state is stepped with it, each dormant one after the entries.
     *
     * @param simTick    the step's tick number (signed; only its order matters)
     * @param stepAmount the base step in game seconds, before the ship's time mult ({@code > 0})
     */
    public void tick(long simTick, float stepAmount) {
        if (simTick <= lastTick) {
            restarts++; // counted before the empty return below: an empty ledger's restart counts too
            resolveAndClear();
        }
        lastTick = simTick;
        if (entries.isEmpty() && slacks.isEmpty()) {
            return;
        }
        if (!(stepAmount > 0f) || Float.isInfinite(stepAmount)) {
            faults++; // an unreadable step must never wedge a gate: full credit for everyone
            resolveAndClear();
            return;
        }
        lastStep = stepAmount;
        Iterator<Map.Entry<Object, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Object, Entry> me = it.next();
            Entry e = me.getValue();
            Object weapon = me.getKey(); // read before any remove: a removed map entry answers no key
            try {
                if (!reads.alive(e.ship)) {
                    debits += e.owedCount;
                    it.remove();
                    slacks.remove(weapon);
                    pruned++;
                    continue;
                }
                if (advance(weapon, e, simTick, stepAmount)) {
                    it.remove();
                }
            } catch (Throwable t) {
                debits += e.owedCount;
                it.remove();
                slacks.remove(weapon);
                faults++;
            }
        }
        stepDormant(simTick, stepAmount);
    }

    /**
     * One entry's step; true = the entry leaves (IDLE at its FULL cap: full again; its slack state
     * stays, dormant). The slack rides the entry's own reads plus one blocked read: the same debit,
     * the same unit except on a blocked step, then {@link #settle}.
     *
     */
    private boolean advance(Object weapon, Entry e, long simTick, float step) {
        float f = multOrOne(reads.rof(weapon));
        float tm = multOrOne(reads.timeMult(e.ship));
        float c = reads.chargeTime(weapon);
        boolean firing = reads.firing(weapon);
        boolean charged = c > 0f; // false for NaN (unbound), 0 (mid-burst or no chargeup)
        float fMax = Math.max(f, e.prevF);
        float tmMax = Math.max(tm, e.prevTm);
        float unit = fMax * step * tmMax;
        Slack s = e.slack;
        boolean blocked = blockedNow(weapon);
        if (e.owed > 0f) {
            if (firing || reads.birthSeen(e.ship, e.mount)) {
                float corr = fMax > 1f ? e.burst * (fMax - 1f) * step * tmMax : 0f;
                float back = Math.min(corr, e.owed);
                e.credit -= e.owed - back;
                s.x -= e.owed - back;
                e.earned = back; // the chargeup is spent: the forgiveness (and the correction) is what stays
                debits += e.owedCount;
            } else {
                refused += e.owedCount;
                if (charged) {
                    e.credit += unit; // the refused serve's step was idle time the machine spent
                    e.earned += unit;
                    if (!blocked) {
                        s.x += unit;
                    }
                }
            }
            e.owed = 0f;
            e.owedCount = 0;
        } else if (!firing && charged) {
            e.credit += unit;
            e.earned += unit;
            if (!blocked) {
                s.x += unit;
            }
        }
        e.prevF = f;
        e.prevTm = tm;
        s.prevF = f;
        s.prevTm = tm;
        s.steppedTick = simTick;
        if (charged) {
            float bank = tolSeconds * f * tm; // the forgiveness, in machine-seconds at the LIVE mults
            settle(s, c, bank, blocked, step);
            float cap = Math.min(c, e.earned) + bank;
            if (e.credit > cap) {
                e.credit = cap;
            }
            if (!firing && e.credit >= c + bank) {
                s.live = false;
                return true;
            }
        }
        return false;
    }

    /**
     * The blocked read of one slack-state step, under its own catch: a throw answers "not blocked"
     * and never costs the entry or the state.
     */
    private boolean blockedNow(Object weapon) {
        xReads++;
        try {
            return reads.fireBlocked(weapon);
        } catch (Throwable t) {
            blockFaults++;
            return false;
        }
    }

    /**
     * The slack's cap, blocked run and wipe: once per state per tick, on a charged read only (an
     * unbound or mid-burst read moves neither the run nor the slack). {@code bank} = the forgiveness
     * in machine-seconds at the live mults.
     */
    private void settle(Slack s, float c, float bank, boolean blocked, float step) {
        float cap = c + bank;
        if (s.x > cap) {
            s.x = cap;
        }
        if (blocked) {
            s.blockedRun += step;
            if (s.blockedRun > graceSeconds && s.x > 0f) {
                s.x = 0f;
                xWipes++;
            }
        } else {
            s.blockedRun = 0f;
        }
    }

    /**
     * Steps each dormant slack state (no entry holds its weapon), after the entries: not alive =
     * the state is dropped; else the blocked read, then the credit's four reads; an IDLE charged
     * step that is not blocked earns the unit, then {@link #settle}. Never skipped at the cap: the
     * blocked run must keep counting. A read that throws drops the state and counts one fault.
     *
     */
    private void stepDormant(long simTick, float step) {
        Iterator<Map.Entry<Object, Slack>> it = slacks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Object, Slack> me = it.next();
            Slack s = me.getValue();
            if (s.live || s.steppedTick == simTick) {
                continue;
            }
            Object weapon = me.getKey();
            try {
                if (!reads.alive(s.ship)) {
                    it.remove();
                    continue;
                }
                boolean blocked = blockedNow(weapon);
                float f = multOrOne(reads.rof(weapon));
                float tm = multOrOne(reads.timeMult(s.ship));
                float c = reads.chargeTime(weapon);
                boolean firing = reads.firing(weapon);
                boolean charged = c > 0f;
                if (!firing && charged && !blocked) {
                    s.x += Math.max(f, s.prevF) * step * Math.max(tm, s.prevTm);
                }
                s.prevF = f;
                s.prevTm = tm;
                if (charged) {
                    settle(s, c, tolSeconds * f * tm, blocked, step);
                }
            } catch (Throwable t) {
                it.remove();
                faults++;
            }
        }
    }

    /**
     * The serve gate: may this weapon's declared shot be pre-paid now? True with no entry, for an
     * unbound / zero chargeup (or mid-burst) machine, or when the credit covers the live chargeTime;
     * false while a pre-pay of this tick is still owed (a second shot never rides an undebited
     * credit). A read that throws answers true (the serve without the ledger). When the slack gates
     * (never for the shadow), a credit answer of true must also pass the slack's test on live mults,
     * and a weapon with a dormant slack state and no entry is held to that test alone; each slack
     * refusal counts {@code chg_x_refused}.
     */
    public boolean chargePaid(Object weapon) {
        Entry e = entries.get(weapon);
        Slack s = gateOnX ? slacks.get(weapon) : null;
        if (e == null && s == null) {
            return true;
        }
        try {
            float c = reads.chargeTime(weapon);
            if (!(c > 0f)) {
                return true;
            }
            if (e != null) {
                if (e.owed > 0f) {
                    return false;
                }
                if (!(e.credit >= c - PAID_EPS)) {
                    return false;
                }
            }
            if (s == null) {
                return true;
            }
            float bank = tolSeconds * multOrOne(reads.rof(weapon)) * multOrOne(reads.timeMult(s.ship));
            if (s.x + bank >= c - PAID_EPS) {
                return true;
            }
            xRefused++;
            return false;
        } catch (Throwable t) {
            faults++;
            return true;
        }
    }

    /**
     * The serve's pre-pay, called only when the chargeup pre-advance wrote {@code paidSeconds > 0}:
     * opens the weapon's entry at full credit on first sight, and marks the pre-pay owed for the
     * next {@link #tick}. Owed pre-pays of one tick add up: the gate admits one per tick, and any
     * second one put a second chargeup into the machine's carry. The slack state opens with the
     * entry on first sight; one that was already there (live or dormant) is kept as it is, and a
     * pre-pay its test would have refused is counted before the booking, which runs whatever the
     * slack reads.
     */
    public void onPrepaid(Object weapon, Object ship, int mountIndex, float paidSeconds) {
        if (weapon == null || !(paidSeconds > 0f) || Float.isInfinite(paidSeconds)) {
            return;
        }
        try {
            int burst = Math.max(1, reads.burstSize(weapon));
            Entry e = entries.get(weapon);
            Slack s = e != null ? e.slack : slacks.get(weapon);
            boolean slackSeen = s != null;
            if (e == null) {
                float f = multOrOne(reads.rof(weapon));
                float tm = multOrOne(reads.timeMult(ship));
                e = new Entry();
                e.credit = paidSeconds + tolSeconds * f * tm;
                e.earned = paidSeconds;
                e.prevF = f;
                e.prevTm = tm;
                if (s == null) {
                    s = new Slack();
                    s.x = e.credit; // first sight: one chargeup plus the forgiveness, as the credit
                    s.prevF = f;
                    s.prevTm = tm;
                    slacks.put(weapon, s);
                }
                e.slack = s;
                entries.put(weapon, e);
            }
            if (slackSeen) {
                noteWouldRefuse(s, paidSeconds);
            }
            s.live = true;
            s.ship = ship;
            e.ship = ship;
            e.mount = mountIndex;
            e.owed += paidSeconds;
            e.owedCount++;
            e.burst = burst;
            prepays++;
        } catch (Throwable t) {
            faults++;
        }
    }

    /**
     * The shadow count of one served pre-pay against a slack state that was there before it: the
     * slack's test on the state's last-read mults (this tick's, the tick runs before the serve); a
     * miss counts once, plus the IDLE ticks at those mults the slack was short by.
     *
     */
    private void noteWouldRefuse(Slack s, float paidSeconds) {
        float have = s.x + tolSeconds * s.prevF * s.prevTm;
        float need = paidSeconds - PAID_EPS;
        if (have < need) {
            xWouldRefuse++;
            double perTick = (double) s.prevF * s.prevTm * lastStep;
            if (perTick > 0d) {
                xShortTicks += (long) Math.ceil((need - have) / perTick);
            }
        }
    }

    /**
     * The round-line token run (cumulative counts; {@code chg_entries} = entries now). The slack's
     * tokens follow {@code chg_restarts}: {@code chg_x_states} = states now, {@code chg_x_gate} = 1
     * when the slack gates, 0 for the shadow.
     */
    public String tokens() {
        return " chg_prepays=" + prepays + " chg_debits=" + debits + " chg_refused=" + refused
                + " chg_entries=" + entries.size() + " chg_pruned=" + pruned + " chg_faults=" + faults
                + " chg_restarts=" + restarts + " chg_x_states=" + slacks.size() + " chg_x_reads=" + xReads
                + " chg_x_would_refuse=" + xWouldRefuse + " chg_x_short_ticks=" + xShortTicks
                + " chg_x_refused=" + xRefused + " chg_x_wipes=" + xWipes
                + " chg_block_faults=" + blockFaults + " chg_x_gate=" + (gateOnX ? 1 : 0);
    }

    /** The weapon's slack in machine-seconds, NaN with no slack state. */
    public float xOf(Object weapon) {
        Slack s = slacks.get(weapon);
        return s == null ? Float.NaN : s.x;
    }

    /** Slack states now, live and dormant. */
    public int xStateCount() {
        return slacks.size();
    }

    /** Slack-state steps so far, live or dormant (one blocked read each). */
    public long xReads() {
        return xReads;
    }

    /** Served pre-pays the slack's test would have refused. */
    public long xWouldRefuse() {
        return xWouldRefuse;
    }

    /** The IDLE ticks those pre-pays were short by, summed. */
    public long xShortTicks() {
        return xShortTicks;
    }

    /** Gate answers the slack refused; stays 0 for the shadow. */
    public long xRefused() {
        return xRefused;
    }

    /** Wipes that lowered a slack. */
    public long xWipes() {
        return xWipes;
    }

    /** Blocked reads that threw, each answered "not blocked". */
    public long blockFaults() {
        return blockFaults;
    }

    /** True when the slack's test gates beside the credit; false = the shadow. */
    public boolean gatesOnX() {
        return gateOnX;
    }

    /** The weapon's credit in machine-seconds, NaN with no entry (= full). */
    public float creditOf(Object weapon) {
        Entry e = entries.get(weapon);
        return e == null ? Float.NaN : e.credit;
    }

    /** The weapon's owed pre-pay seconds, 0 with no entry. */
    public float owedOf(Object weapon) {
        Entry e = entries.get(weapon);
        return e == null ? 0f : e.owed;
    }

    public int entryCount() {
        return entries.size();
    }

    public long prepays() {
        return prepays;
    }

    public long debits() {
        return debits;
    }

    public long refused() {
        return refused;
    }

    public long pruned() {
        return pruned;
    }

    public long faults() {
        return faults;
    }

    /**
     * Ticks at or below the last one, each of which cleared the ledger as a new round; the very first
     * tick and a rising tick never count, nor does a step-amount fault.
     */
    public long restarts() {
        return restarts;
    }

    private void resolveAndClear() {
        for (Entry e : entries.values()) {
            debits += e.owedCount;
        }
        entries.clear();
        slacks.clear();
    }

    private static float multOrOne(float m) {
        return m > 0f && m < Float.POSITIVE_INFINITY ? m : 1f;
    }
}
