package cc.starsector.client;

/**
 * The pure
 * law behind SERVING autopilot fire through the EXISTING held lane — zero wire change. java.lang-only
 * ON PURPOSE so {@code SyncDefectLawSelftest} drives it headless through {@link SyncDefectLawProbe}
 * (rows {@code uf-derive-*} / {@code uf-aim-*}); the engine reads live in {@link AutopilotFireLane}.
 *
 * <p>The hole it closes (one measured match: 241 of 312 own discharges
 * unserved): under a ship-AI (U autopilot, or a command-map order on the own hull) the AI fires the
 * SELECTED group locally, but the wire's fire level is the fire binding's ({@link FireBindingLaw}) alone, the server
 * strips the twin's AI ({@code maybeSuppressShipAi}) and drops PDCL at intake under the default held
 * lane — so those shots fire on the shooter's screen only. The law: the wire level is the binding's level OR
 * (AI-driven AND the selected group shows fire), and under an AI the aim world point is the AI's own
 * aim (the firing weapon's slewed ray, else its ship target), never the idle physical cursor.
 *
 * <p>Trust: the SAME class as the held sample it feeds (a patched client already owns
 * {@code fireHeld}; the twin's engine cooldown gate stays the rate floor) — no new input surface, no
 * row in the wire-surface inventory.
 *
 * <p>"Shows fire" = the engine's {@code WeaponAPI.isFiring()} = weapon state != IDLE (charging,
 * firing/burst AND cooldown — cooldown is its own state, as noted in
 * {@code FireLaneCoordinator}). Reading the non-idle span, not the birth frame, is deliberate: a
 * single-frame FIRING state could fall between two 20 tps intent samples, while idle→charge→fire→
 * cooldown→idle is continuous for as long as the AI keeps engaging, so the level reads like a human
 * holding the trigger and the twin fires at its own engine-gated rate. Residual (recorded, not
 * hidden): the level drops one cooldown span after the AI's LAST shot, so the twin may fire one
 * extra shot at an engagement's end — the same tail the manual held lane already has.
 *
 * <p>The FIRST shot of an engagement: the input capture runs BEFORE the engine frame that births it,
 * so that frame's wire sample still reads false; the NEXT capture sees the weapon non-idle (level
 * true + a {@code fireEdgeSeq} rising edge, which the server's depth-1 latch presses on) — the twin's
 * first shot lands one frame late, then the level carries the burst. The unwired-own-fire verdict
 * therefore reads the derived level AT the discharge instant ({@link AutopilotFireLane#heldRecency}),
 * not the frame-start sample, or every engagement would log one false UNWIRED_AUTOPILOT.
 */
final class AutopilotFireServeLaw {

    /** Where this frame's wire aim world point comes from. */
    enum AimSource {
        /** No ship-AI (or nothing better): the physical cursor's {@code getMouseTarget()}. */
        CURSOR,
        /** A non-idle selected-group weapon's own ray — its slewed angle projected to its range. */
        WEAPON_RAY,
        /** The AI's {@code getShipTarget()} location (no selected-group weapon non-idle yet). */
        SHIP_TARGET
    }

    /**
     * Unwired own discharge EVENTS the server fired no twin for ({@link NoTwinTally}: one per
     * (mount, tick)) in one combat before the ONE player-facing notice line.
     */
    static final int NOTICE_AFTER_UNWIRED = 5;

    private AutopilotFireServeLaw() {
    }

    /**
     * The held-fire LEVEL the wire carries this frame.
     *
     * @param bindingHeld         the fire binding's level, {@link FireBindingLaw} (AFTER the (re)entry swallow latch —
     *                            the latch guards the binding, never the AI)
     * @param aiDriven            a ship-AI drives the own hull ({@code ownShip.getShipAI() != null})
     * @param selectedGroupFiring any weapon of the SELECTED group is non-idle
     * @return the binding's level, or the AI's selected-group fire; a non-idle group WITHOUT an AI never
     *         synthesizes (that is the binding's own burst tail, or an unmapped binding or a script the
     *         {@code UnwiredOwnFireLaw} measurement must keep seeing as UNWIRED_OTHER)
     */
    static boolean deriveHeld(boolean bindingHeld, boolean aiDriven, boolean selectedGroupFiring) {
        return bindingHeld || (aiDriven && selectedGroupFiring);
    }

    /** The aim source for this frame: AI-derived ONLY under an AI, the weapon ray first, else the target, else the cursor. */
    static AimSource aimSource(boolean aiDriven, boolean rayFinite, boolean targetFinite) {
        if (!aiDriven) {
            return AimSource.CURSOR;
        }
        if (rayFinite) {
            return AimSource.WEAPON_RAY;
        }
        return targetFinite ? AimSource.SHIP_TARGET : AimSource.CURSOR;
    }

    /**
     * The world point {@code range} ahead of ({@code x},{@code y}) along {@code angleDeg} (engine
     * convention: degrees, 0 = +x, counter-clockwise). {@code null} unless every input is finite and
     * the range is positive — the caller then falls through to the next aim source.
     */
    static float[] projectRay(float x, float y, float angleDeg, float range) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(angleDeg)
                || !(range > 0f) || Float.isInfinite(range)) {
            return null;
        }
        double rad = Math.toRadians(angleDeg);
        float px = (float) (x + range * Math.cos(rad));
        float py = (float) (y + range * Math.sin(rad));
        if (!Float.isFinite(px) || !Float.isFinite(py)) {
            return null;
        }
        return new float[] {px, py};
    }

    /** Is the one-per-combat player notice due: {@code noTwinEvents} unwired discharges with no server twin, none shown yet. */
    static boolean noticeDue(boolean shown, int noTwinEvents) {
        return !shown && noTwinEvents >= NOTICE_AFTER_UNWIRED;
    }

    /**
     * How one pending own discharge left the pairing queue: a
     * server discharge paired it, the pairing tolerance ran out with no server twin, or the server's own
     * ammo for the mount stood unchanged past the early-retire window on the exact ammo lane
     * ({@code DischargeReconcileLaw.EARLY_RETIRE}).
     *
     * <p>And the two hostile-host bounds on the local queue,
     * which leave on the host's clock or the queue's size, never on a server verdict.
     */
    enum PendingExit {
        PAIRED,
        EXPIRED_CLIENT_ONLY,
        EARLY_RETIRE_AMMO,
        /** Held past the wall-clock age bound: the snapshot clock never carried it past the pairing tolerance
         *  (a frozen or silent host), so whether the server fired it is unknown. */
        EXPIRED_WALL_AGE,
        /** Refused at record by the queue's occupancy cap: never stored, so it never carries the unwired flag and no
         *  exit site asks; named so the law answers for it too. */
        REFUSED_AT_CAP
    }

    /**
     * Does this queue exit prove the server fired no twin for an
     * own discharge the notice may count? Only an UNWIRED discharge counts (a wired shot the server
     * missed is a different defect, never the player's key binding). A pair is the server's own shot:
     * never. A client-only expiry: no twin inside the pairing tolerance. An ammo early retire: the
     * server's own ammo for that mount did not move for half the tolerance, which the exact ammo lane
     * certifies as "not fired" (the hold-last delta lane never early-retires: fail-closed upstream). A
     * null exit never counts.
     *
     * <p>A discharge whose same-(mount, tick) sibling paired
     * ({@code siblingPaired}) never counts either: the server answers one mount's same-tick projectiles with
     * ONE discharge event, so only one of a linked launcher's N entries pairs and the rest leave unpaired
     * although the server fired them. The flag is a required argument so no exit site can skip the term.
     *
     * <p>A wall-age drop and a cap refusal never count. Both
     * leave because the host's snapshot clock stopped carrying the queue (or the queue filled), which says nothing
     * about the server's fire: counting them would blame the player's fire key for a stalled host.
     */
    static boolean noTwinProven(boolean unwired, boolean siblingPaired, PendingExit exit) {
        return unwired && !siblingPaired
                && (exit == PendingExit.EXPIRED_CLIENT_ONLY || exit == PendingExit.EARLY_RETIRE_AMMO);
    }

    /**
     * Are two own discharges (two pending entries, or a pending
     * entry and a paired key) the SAME discharge: one mount in one tick, which the server answers with ONE
     * discharge event, so a pair of any one proves the server fired them all. An unresolved mount proves no
     * same discharge. The one match both {@code siblingPaired} mark sites use.
     *
     * <p>Value domain: mounts = the own hull's getAllWeapons() ordinal (0..n-1), or -1 when unresolved (any int
     * is accepted; a negative one never matches); ticks = the snapshot sim tick at record (any long, either sign).
     */
    static boolean sameDischarge(long tickA, int mountA, long tickB, int mountB) {
        return mountA >= 0 && mountA == mountB && tickA == tickB;
    }

    /**
     * -- {@code a - b}, saturated to [-Long.MAX_VALUE,
     * Long.MAX_VALUE]: the one difference the pending own-discharge walks use for snapshot ticks (and the local queue's
     * wall age), so two host ticks more than 2^63 apart, or a Long.MIN_VALUE stamp, can no longer wrap past a
     * tolerance test (a plain {@code 0 - Long.MIN_VALUE} is Long.MIN_VALUE, which every "older than" test reads as not
     * due). The low end is -Long.MAX_VALUE, not Long.MIN_VALUE, so {@code Math.abs} of the result is never negative.
     *
     * <p>Value domain: a, b = any long, either sign (sim ticks from the host, or monotonic ms). The result carries the
     * true difference's sign and equals it whenever it lies in (-2^63, 2^63).
     */
    static long saturatingDelta(long a, long b) {
        long d = a - b;
        if (((a ^ b) & (a ^ d)) < 0) {
            return a < 0 ? -Long.MAX_VALUE : Long.MAX_VALUE; // overflowed: the true difference is past either end
        }
        return d == Long.MIN_VALUE ? -Long.MAX_VALUE : d;
    }

    /**
     * -- has a pending entry stamped at {@code sinceMillis} been
     * held past {@code maxMillis} at {@code nowMillis}? Strictly past: an entry exactly at the bound stays. The
     * difference saturates ({@link #saturatingDelta}), so a clock that ran backwards never ages an entry and a gap
     * wider than 2^63 reads as past the bound instead of wrapping negative.
     *
     * <p>Value domain: nowMillis, sinceMillis = a monotonic ms clock, any sign; maxMillis = the bound, &gt;= 0.
     */
    static boolean heldPastAge(long nowMillis, long sinceMillis, long maxMillis) {
        return saturatingDelta(nowMillis, sinceMillis) > maxMillis;
    }

    /**
     * The per-combat count behind the notice, and its
     * one-per-combat latch. An UNWIRED own discharge counts only once {@link #noTwinProven} holds for the
     * way its pairing entry left the queue; a discharge the server DID fire pairs and never reaches here.
     * One count per (mount, tick): the projectiles one mount spawns in one tick are one discharge. The
     * last {@link #RECENT_KEYS} counted keys live in a fixed ring (no allocation per note), so a key fed
     * again while it is among them never re-counts, whatever the feed order (an early retire runs ahead
     * of the expiry stream; a tick can run back). The 17th distinct key evicts the oldest: a key fed
     * again after 16 newer counted keys re-counts once, at most one extra count per evicted key. An
     * unresolved (negative) mount or one at or past {@link #KEYED_MOUNTS} shares ONE key per tick, which
     * can only under-count. With event replay off there is no pairing to prove "no twin": nothing counts
     * and the notice never shows.
     *
     * <p>Value domain: {@code mount} = the own hull's getAllWeapons() ordinal (0..n-1), or -1 when
     * unresolved (any int is accepted); {@code tick} = the snapshot sim tick at record (any long, either
     * sign); {@link #count} is never negative and saturates at {@link Integer#MAX_VALUE}.
     */
    static final class NoTwinTally {
        /** Counted (mount, tick) keys the dedup remembers. */
        static final int RECENT_KEYS = 16;
        /** Mount ordinals 0..63 key on their own; any other mount shares {@link #SHARED_MOUNT}. */
        private static final int KEYED_MOUNTS = 64;
        private static final int SHARED_MOUNT = -1;
        private final boolean eventReplay;
        private final int[] ringMount = new int[RECENT_KEYS];
        private final long[] ringTick = new long[RECENT_KEYS];
        private int ringSize; // filled slots, 0..RECENT_KEYS: an unfilled slot never matches
        private int ringNext; // the slot the next counted key overwrites (the oldest once full)
        private int count;
        private boolean noticeShown;

        NoTwinTally(boolean eventReplay) {
            this.eventReplay = eventReplay;
        }

        /** One proven no-twin event; true iff its (mount, tick) is not among the recent keys and was counted. */
        boolean note(int mount, long atTick) {
            if (!eventReplay) {
                return false;
            }
            int key = mount >= 0 && mount < KEYED_MOUNTS ? mount : SHARED_MOUNT;
            for (int i = 0; i < ringSize; i++) {
                if (ringMount[i] == key && ringTick[i] == atTick) {
                    return false;
                }
            }
            ringMount[ringNext] = key;
            ringTick[ringNext] = atTick;
            ringNext = (ringNext + 1) % RECENT_KEYS;
            if (ringSize < RECENT_KEYS) {
                ringSize++;
            }
            if (count < Integer.MAX_VALUE) {
                count++;
            }
            return true;
        }

        /** {@link #note}, then the latch: true exactly once per combat, on the event whose count first reaches the bar. */
        boolean noteNoticeDue(int mount, long atTick) {
            if (!note(mount, atTick) || !noticeDue(noticeShown, count)) {
                return false;
            }
            noticeShown = true;
            return true;
        }

        /** Distinct (mount, tick) no-twin events counted this combat (never negative). */
        int count() {
            return count;
        }

        /** Has the one-per-combat notice fallen due (and so been shown). */
        boolean noticeShown() {
            return noticeShown;
        }
    }
}
