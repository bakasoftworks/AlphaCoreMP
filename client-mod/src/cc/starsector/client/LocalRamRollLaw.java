package cc.starsector.client;

/**
 * The local ram roll guard's law: a ram flameout that only the CLIENT's copy of a collision rolled is
 * cancelled before the engine controller acts on it, and the burn phase the roll ended is put back.
 *
 * <p><b>Why.</b> A burning ship that rams rolls the engine's ram flameout on a plain random draw per new
 * contact (the burn drive and both microburns, chance 0.5). The
 * client runs its own copy of that collision on the predicted own body and on every replica whose burn it
 * pressed, so it draws its own number, and a ship flamed out on the client where the server's did not (a
 * measured flight read 125 disagreeing own ticks with the wire at 0 throughout).
 * Randomness only the client drew must never author state the wire
 * owns: the server's own flameout still reaches the own ship and every replica whose engine state the wire
 * authors through {@link OwnFlameoutMirrorLaw}'s one engine call on the wire's edge (with this guard on, that
 * edge is the only source of a replica's ram flameout: the per-engine bits alone cannot flame out a burning
 * replica).
 *
 * <p><b>The signature.</b> The roll makes two writes: the controller's one-shot flameout flag, and the burn
 * phase set to none; the phase is all the system's active read reports.
 * So a roll shows as the active read going from true on the hull's previous listener frame to
 * false on this one while the charge state still reads IN, ACTIVE or OUT. Every other way out of a burn
 * leaves through COOLDOWN with the phase still set, because the charge tracker enters COOLDOWN before its
 * deactivate callback moves the phase to the after-burn clamp,
 * and a forced state re-entry never raises the read. Only the edge costs anything.
 *
 * <p><b>The verdict on the edge</b> ({@link #onFrame}). OUR mirror armed the same one-shot since the
 * previous listener frame: {@link #YIELD}, touch nothing, the flag is the server's flameout now (the own
 * lane's mirror or a replica lane's; the server's phase is unset too). Else the controller's public disabled fraction is read: with
 * the one-shot pending it clears the flag and returns 1; a second read
 * below 1 means the flag was the roll's and is gone before the controller advanced: {@link #CANCEL}.
 * Anything else is {@link #MISSED}: another reader took the flag first, or every engine really is out, so
 * the flameout stands on this body (counted; the per-engine repair edges bring the engines back).
 *
 * <p><b>After a CANCEL</b> the guard restores the phase with the engine's own activation call (one
 * assignment on the burn script, the exact inverse of the roll's second write). It is
 * not optional: the phase gates the system's whole per-frame block (the loop sound, the engine glow, the
 * forced acceleration and the control locks), so a cancelled roll that
 * left it unset would be a burn with no flame and free controls while the server's burn runs on.
 *
 * <p>Pure and game-free (the {@link OwnFlameoutMirrorLaw} shape), so the reel-free law rows drive the
 * arithmetic the guard ships. Value domains: charge codes are {@link OwnChargeResumeLaw}'s (0 IDLE, 1 IN,
 * 2 ACTIVE, 3 OUT, 4 COOLDOWN, -1 unknown); a disabled fraction is 0..1, a NaN reads as below 1 on the first
 * read and as "not below 1" on the second (both = MISSED, never a CANCEL); the chance is the system spec's
 * flameout-on-impact chance, 0..1, a NaN reads as 0.
 *
 */
public final class LocalRamRollLaw {

    /** No edge this listener frame: nothing to decide. */
    public static final int NONE = 0;
    /** The edge with our own mirror's one-shot armed: touch nothing. */
    public static final int YIELD = 1;
    /** The edge was the client's roll and its one-shot is now cleared: restore the phase. */
    public static final int CANCEL = 2;
    /** The edge, but the one-shot was gone or every engine is out: counted, nothing touched. */
    public static final int MISSED = 3;

    /** The guard's view of the engine controller: its public disabled-fraction read. */
    public interface Controller {
        /** The controller's public disabled fraction (with the one-shot pending: clears it, returns 1). */
        float disabledFraction();
    }

    /** The guard's view of its hull on an edge (read only on the edge, never per frame). */
    public interface Body extends Controller {
        /** True for a hull left alone on an edge: a hulk, a dead ship, no engine controller. */
        boolean skipEdge();

        /** The system's charge state on {@link OwnChargeResumeLaw}'s codes. */
        int chargeCode();

        /** The engine's own activation call on the burn script, then the active read back; false on a throw. */
        boolean restorePhase();
    }

    /**
     * One guarded hull's listener memory: the previous active read and the mirror note. {@link #frame} is
     * the whole per-listener-frame step the guard ships, so the driven law rows run exactly it.
     */
    public static final class Memory {
        private boolean prevActive;
        private boolean mirrorArmed;
        private boolean lastRestored;

        public Memory(boolean initialActive) {
            this.prevActive = initialActive;
        }

        /** Our own flameout mirror armed the controller's one-shot (the plugin pass, between two frames). */
        public void noteMirror() {
            mirrorArmed = true;
        }

        /** The last CANCEL's restore outcome: true = the phase reads active again. */
        public boolean lastRestored() {
            return lastRestored;
        }

        /**
         * One listener frame: the memory advances and the note clears on EVERY frame; a frame that is not the
         * fall of the active read returns {@link #NONE} at once (the only per-frame cost); on the fall a skipped
         * hull returns NONE, else {@link #onFrame} decides, and a {@link #CANCEL} restores the phase and the
         * memory takes the read back (a failed restore leaves it false: the body stays cancelled).
         */
        public int frame(boolean nowActive, Body body) {
            boolean prev = prevActive;
            boolean armed = mirrorArmed;
            prevActive = nowActive;
            mirrorArmed = false;
            if (!prev || nowActive || body.skipEdge()) {
                return NONE;
            }
            int verdict = onFrame(prev, nowActive, body.chargeCode(), armed, body);
            if (verdict == CANCEL) {
                lastRestored = body.restorePhase();
                prevActive = lastRestored;
            }
            return verdict;
        }
    }

    private LocalRamRollLaw() {
    }

    /**
     * True when the system's active read fell this listener frame while the charge state is still IN,
     * ACTIVE or OUT: the only shape a ram roll leaves. A false previous read (the charge resume's forced
     * re-entry, a system that never burned) is never an edge, and a fall at COOLDOWN or IDLE is the
     * natural end or the forced collapse.
     */
    public static boolean edge(boolean prevActive, boolean nowActive, int chargeCode) {
        return prevActive && !nowActive
                && (chargeCode == OwnChargeResumeLaw.IN || chargeCode == OwnChargeResumeLaw.ACTIVE
                        || chargeCode == OwnChargeResumeLaw.OUT);
    }

    /**
     * The verdict on an edge from the two controller reads: the mirror armed wins outright; else a first
     * read at 1 and a second below it is a CANCEL; everything else is MISSED.
     */
    public static int verdict(boolean mirrorArmed, float f1, float f2) {
        return mirrorArmed ? YIELD : (f1 >= 1f && f2 < 1f ? CANCEL : MISSED);
    }

    /** A hull whose system cannot ram (chance 0, or NaN) is never guarded. */
    public static boolean canRam(float flameoutOnImpactChance) {
        return flameoutOnImpactChance > 0f;
    }

    /**
     * One listener frame in the order the guard ships: no edge = {@link #NONE} with no read; the mirror
     * armed = {@link #YIELD} with NO controller read (a read would clear the mirror's own one-shot); else
     * the first read, and the second only when the first read 1.
     */
    public static int onFrame(boolean prevActive, boolean nowActive, int chargeCode, boolean mirrorArmed,
            Controller ctrl) {
        if (!edge(prevActive, nowActive, chargeCode)) {
            return NONE;
        }
        if (mirrorArmed) {
            return YIELD;
        }
        float f1 = ctrl.disabledFraction();
        float f2 = f1 >= 1f ? ctrl.disabledFraction() : f1;
        return verdict(false, f1, f2);
    }
}
