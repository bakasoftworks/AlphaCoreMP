package cc.starsector.client;

import cc.starsector.server.runtime.PilotControlNames;

/**
 * The fire binding's law: which raw input the wire's fire level reads, and on which frames the mod must hold the local
 * fire back, so that on every frame the fire level the server presses on equals what the local engine is allowed to do
 * with the pilot's own fire binding.
 *
 * <p>WHY: the engine fires the local hull from the pilot's SHIP_FIRE binding (a polled key or mouse button), while the
 * wire's fire level used to read mouse button 0 alone. With fire bound to a key the local hull fired while the wire
 * read not held, so the server never fired a held-lane weapon (beams, fast guns, a mixed group); and a left click sent a
 * held level for a shot the local hull never fired.
 *
 * <p>INPUT: the SHIP_FIRE entry of the sampler's control-index table (one entry per control name, resolved once per
 * combat init from the pilot's keymap): {@code MOUSE_BASE}..{@code MOUSE_BASE}+7 = mouse button (entry -
 * {@code MOUSE_BASE}); 1..{@code MOUSE_BASE}-1 = a keyboard key code; 0 = unmapped (what the resolver also yields for a
 * modifier-prefixed, wheel or unknown binding).
 *
 * <p>LAW:
 * <ul>
 * <li>MOUSE n: the level is button n. No gate here touches it: a mouse-bound fire stays live while typing (the chat box
 * swallows keyboard events only), as before this law.</li>
 * <li>KEY code: the level is the key, NEUTRAL on a frame where a text surface owns the keyboard (the chat box or the
 * picker panel, on either side of that frame's input feeds) or where the held-input latch holds the key (still down at
 * a text edge: no press until its release). On exactly those frames, while the key is down, the local FIRE is blocked
 * too ({@link #blockLocalFire}).</li>
 * <li>UNMAPPED (the engine did NOT answer for the fire control: a null table, a missing name, a lookup that threw):
 * mouse button 0, the install's default binding and the behaviour before this law.</li>
 * <li>UNSAMPLEABLE (the engine answered, with a binding the sampler cannot poll: a modifier combination, a wheel, an
 * unbound first binding, a name with no key code): NEUTRAL. The engine fires such a pilot's hull from that binding and
 * never from a plain left click, so mouse button 0 would send a shot the local hull never fired; the notice names the
 * fix.</li>
 * <li>EVERY kind: NEUTRAL on a frame the engine polls no fire at all ({@link #pollSkipped}: the command map or the
 * hotkey codex shows), where a click or a key is aimed at that screen, not at the ship.</li>
 * </ul>
 * EQUALITY: the local hull may fire from the binding iff {@code raw && !blockLocalFire}; for KEY that is
 * {@code raw && !textOwnsKeyboard && !keyLatched}, which IS {@link #wireLevel}; MOUSE and UNMAPPED never block and their
 * wire level is the raw level. Downstream folds (the (re)entry swallow, the autopilot fold, the drive lock, the death
 * latch, the edge count) apply to the level this law answers, unchanged.
 *
 * <p>Residuals (recorded, not built): the entry is resolved once per combat init, so a fire rebind made DURING a combat
 * keeps the old entry until the next init; the engine also fires from the control's SECOND binding, which its API does
 * not expose (only the first is sent: the notice says so).
 *
 * <p>PURE: no engine or input-library import (the two binding constants are compile-time constants), so a selftest runs
 * it game-free.
 *
 */
public final class FireBindingLaw {

    /** The engine gave no answer for the fire control: the level reads mouse button 0 (the default binding). */
    public static final int KIND_UNMAPPED = 0;
    /** A mouse button ({@link #mouseButton}). */
    public static final int KIND_MOUSE = 1;
    /** A keyboard key ({@link #keyCode}). */
    public static final int KIND_KEY = 2;
    /** The engine answered with a binding the sampler cannot poll: the level reads NEUTRAL ({@link #kindOf}). */
    public static final int KIND_UNSAMPLEABLE = 3;

    /** The control name whose keymap entry is the fire binding. */
    public static final String FIRE_CONTROL_NAME = "SHIP_FIRE";

    private static final String NOTICE_SHOTS_NOT_FIRED = "Some of your shots were not fired on the server.";
    private static final String NOTICE_FIRST_BINDING_ONLY = " Only the first binding of the fire control is sent.";
    private static final String NOTICE_REBIND = " Bind fire to a single key or a mouse button: this binding is not sent.";
    private static final String NOTICE_UNREAD = " Your fire binding could not be read: only the left mouse button is sent.";

    private FireBindingLaw() {
    }

    /** The index of {@link #FIRE_CONTROL_NAME} in {@code controlNames}; -1 for a null table or a missing name. */
    public static int fireIndex(String[] controlNames) {
        if (controlNames == null) {
            return -1;
        }
        for (int i = 0; i < controlNames.length; i++) {
            if (FIRE_CONTROL_NAME.equals(controlNames[i])) {
                return i;
            }
        }
        return -1;
    }

    /** The fire entry: {@code controlKeyIndex[fireIndex]}, or 0 (unmapped) for a null table or an index out of range. */
    public static int fireEntry(int[] controlKeyIndex, int fireIndex) {
        if (controlKeyIndex == null || fireIndex < 0 || fireIndex >= controlKeyIndex.length) {
            return 0;
        }
        return controlKeyIndex[fireIndex];
    }

    /** The binding kind of {@code entry}: MOUSE for a button entry, KEY for 1..MOUSE_BASE-1, else UNMAPPED. */
    public static int kind(int entry) {
        if (entry >= PilotControlNames.MOUSE_BASE && entry < PilotControlNames.MOUSE_BASE + PilotControlNames.MOUSE_BUTTONS) {
            return KIND_MOUSE;
        }
        if (entry >= 1 && entry < PilotControlNames.MOUSE_BASE) {
            return KIND_KEY;
        }
        return KIND_UNMAPPED;
    }

    /**
     * The binding kind the sampler runs on: {@link #kind} of {@code entry}, except that an entry that is neither a
     * button nor a key reads UNSAMPLEABLE when the engine ANSWERED the lookup ({@code lookupAnswered}: the settings
     * call for {@link #FIRE_CONTROL_NAME} returned, a null included = an unbound first binding) and UNMAPPED only when
     * it did not (no table, no settings, a throw). WHY the split: an answered binding the sampler cannot poll is NOT a
     * left click (the engine fires on the combination, never on the bare button), so mouse 0 would put a held level on
     * the wire for a shot the local hull never fires; a lookup that failed says nothing about the binding, so the
     * default one stands.
     */
    public static int kindOf(int entry, boolean lookupAnswered) {
        int k = kind(entry);
        return k == KIND_UNMAPPED && lookupAnswered ? KIND_UNSAMPLEABLE : k;
    }

    /**
     * Does the engine poll NO fire binding at all this frame: the command map shows, or the hotkey codex shows.
     * WHY: the engine's own poll lives in its player-ship control pass, which is not called while the command map
     * shows and returns at its first test while the codex overlay shows,
     * so a click that
     * gives an order on the map, or turns a codex page, is no fire intent: sampled, it fired a server-only shot.
     * {@code codexShowing} is the settings read, which is ALSO true for the codex opened as a combat dialog; the
     * engine keeps polling under a dialog, so a showing dialog ({@code dialogShowing}) takes the codex half back.
     *
     */
    public static boolean pollSkipped(boolean commandMapShowing, boolean codexShowing, boolean dialogShowing) {
        return commandMapShowing || (codexShowing && !dialogShowing);
    }

    /** The mouse button the level reads: n for a MOUSE entry, 0 for every other entry (UNMAPPED reads button 0). */
    public static int mouseButton(int entry) {
        return kind(entry) == KIND_MOUSE ? entry - PilotControlNames.MOUSE_BASE : 0;
    }

    /** The key code the level reads for a KEY entry (1..MOUSE_BASE-1); 0 for any other entry. */
    public static int keyCode(int entry) {
        return kind(entry) == KIND_KEY ? entry : 0;
    }

    /** The log token of {@code kind}: MOUSE, KEY, UNSAMPLEABLE or UNMAPPED (an unknown kind reads UNMAPPED). */
    public static String kindName(int kind) {
        return kind == KIND_MOUSE ? "MOUSE" : kind == KIND_KEY ? "KEY"
                : kind == KIND_UNSAMPLEABLE ? "UNSAMPLEABLE" : "UNMAPPED";
    }

    /** Does the kind's raw level come from a mouse button ({@link #mouseButton}): MOUSE its own, UNMAPPED button 0. */
    public static boolean readsMouse(int kind) {
        return kind == KIND_MOUSE || kind == KIND_UNMAPPED;
    }

    /**
     * Does a text surface own the keyboard on this frame, for the fire level: the chat box or the picker panel open
     * BEFORE or AFTER the frame's input feeds. Both sides, because the text lanes block the ship keys on
     * {@code wasOpen || isOpen}: the frame a box opens on and the frame it closes on are typing frames, so the wire
     * reads neutral exactly where the local fire is held back.
     */
    public static boolean textOwnsKeyboard(boolean chatOpenBefore, boolean pickerOpenBefore, boolean chatOpenAfter,
            boolean pickerOpenAfter) {
        return chatOpenBefore || pickerOpenBefore || chatOpenAfter || pickerOpenAfter;
    }

    /**
     * The wire's fire level from the binding's raw level ({@code rawLevel}: the button or key down now, after the
     * (re)entry swallow). KEY: neutral while a text surface owns the keyboard or the key is latched from a text edge.
     * MOUSE / UNMAPPED: the raw level, whatever the gates say. UNSAMPLEABLE: neutral, whatever the raw level says.
     */
    public static boolean wireLevel(int kind, boolean rawLevel, boolean textOwnsKeyboard, boolean keyLatched) {
        if (kind == KIND_UNSAMPLEABLE) {
            return false;
        }
        if (kind != KIND_KEY) {
            return rawLevel;
        }
        return rawLevel && !textOwnsKeyboard && !keyLatched;
    }

    /**
     * Must the local fire (FIRE + USE_SELECTED_GROUP) be blocked this frame: KEY only, and only while the key is down
     * on a frame the wire reads neutral for it ({@link #wireLevel}); a released key fires nothing, so it blocks nothing.
     */
    public static boolean blockLocalFire(int kind, boolean rawLevel, boolean textOwnsKeyboard, boolean keyLatched) {
        return kind == KIND_KEY && rawLevel && (textOwnsKeyboard || keyLatched);
    }

    /**
     * The one-per-combat player notice for shots the server fired no twin for. A sampled binding (MOUSE / KEY) rides
     * the wire, so the line blames no key, but the control's SECOND binding does not ride (the engine's API names only
     * the first), so it says which one is sent; an UNSAMPLEABLE binding (a modifier combination, a wheel) is not sent,
     * so the line names the fix; an UNMAPPED one (the lookup failed) says what is sent instead.
     */
    public static String noticeText(int kind) {
        if (kind == KIND_MOUSE || kind == KIND_KEY) {
            return NOTICE_SHOTS_NOT_FIRED + NOTICE_FIRST_BINDING_ONLY;
        }
        return NOTICE_SHOTS_NOT_FIRED + (kind == KIND_UNSAMPLEABLE ? NOTICE_REBIND : NOTICE_UNREAD);
    }
}
