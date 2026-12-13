package cc.starsector.server.bridge;

import cc.starsector.server.bridge.AutofireFollowProxy.BodyResolve;
import cc.starsector.server.bridge.AutofireFollowProxy.EngineReach;
import cc.starsector.server.bridge.AutofireFollowProxy.Seat;
import cc.starsector.server.bridge.AutofireFollowProxy.SimClock;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The autofire follow's install home: puts {@link AutofireFollowProxy} on every vanilla autofire plugin of every hull
 * a seat holds while the follow mode is ON, and takes it off again when the seat leaves that hull or the mode turns
 * OFF. Mode OFF = no wrapper in any autofire list: exactly the pre-follow engine (no reflective hop on a plugin call,
 * {@code isUsingDefaultAI} unchanged).
 *
 * <p>WHO HOLDS WHICH HULL: the home keeps its OWN per-seat table (the seat's wire id, the hull it took, whether the
 * install ran on that hull, the seat's follow context), filled at every take in either mode (so a later OFF-to-ON flip
 * knows the hull) and emptied at the leave. WHY its own table: when a leave runs, the seat's wire id often no longer
 * answers the hull it left (a transfer has re-pointed it onto the pod, a module dismount has re-keyed the module, a
 * despawned hull has left the roster), so a leave uninstalls from the hull RECORDED at the take, never by re-resolving
 * the id. A hull has at most one holder: a take drops any other seat's record of the same hull (a takeover), and its
 * install re-points those wrappers at the taking seat. A hull no seat holds is never installed on.
 *
 * <p>THE MODE FLIP: {@link #reconcile} runs once a sim tick on the sim thread before the advance, live and in a
 * re-sim: one boolean compare a seat (mode ON vs "the install ran"), installing on ON + not yet, removing on OFF +
 * installed; never from the thread that set the knob. It allocates nothing while nothing mismatches. A take installs
 * at once when the mode this home last saw is ON (the reconcile's value, or the round's mint value before the first
 * reconcile), so a hull taken mid-tick is wrapped before its first advance.
 *
 * <p>FAILURE: every engine-touching operation is caught here ({@link VirtualMachineError} is rethrown), counted in
 * {@link #failures()} and printed at most once a call (the operation, the wire id, the count and the first exception's
 * class name; never message text). An install that failed is not retried each tick: it runs again at the seat's next
 * take or the next OFF-to-ON flip. The live fence and engine reach are built at the first ON install, so a serve whose
 * mode stays OFF (every contract fake) never touches them; a failed build skips that install, counted.
 *
 * <p>Threading: sim thread only (every caller is a take, a leave or the pre-advance tick). One home a ROUND: the last
 * round's hulls are dead, nothing is uninstalled from them.
 *
 *
 */
public final class AutofireFollowInstall {

    /**
     * A hull's autofire plugin lists: each weapon group's LIVE list (the one the engine itself iterates, so a
     * {@code set(i, ..)} on it is what the engine calls next pass). An interface so a game-free row can stand in for
     * the engine's groups.
     */
    @FunctionalInterface
    public interface HullLists {
        /** @return one live list a weapon group of {@code hull} (a null entry is skipped); null = nothing to reach */
        List<? extends List<?>> autofireListsOf(Object hull) throws Throwable;
    }

    /** A seam built on first use (the live fence and engine reach need the running engine). May throw. */
    @FunctionalInterface
    public interface SeamBuild<T> {
        T build() throws Throwable;
    }

    private static final String GLOBAL_CLASS = "com.fs.starfarer.api.Global";
    private static final String WEAPON_GROUP_API = "com.fs.starfarer.api.combat.WeaponGroupAPI";

    /** One seat's row: the hull it holds (null = none, it left), whether the install ran on it, its follow context. */
    private static final class Entry {
        final long seatWireId;
        Object hull;
        boolean installed;
        Seat seat;

        Entry(long seatWireId) {
            this.seatWireId = seatWireId;
        }
    }

    private final HullLists lists;
    private final AutofireFollowRows rows;
    private final SeamBuild<? extends AutofireFollowFence> fenceBuild;
    private final SimClock clock;
    private final BodyResolve resolve;
    private final SeamBuild<? extends EngineReach> reachBuild;
    /** The serve's af_follow round line (MAIN'S JOIN): takes each Seat at its mint, each failed call once. */
    private final AutofireFollowRoundLine roundLine;
    private AutofireFollowFence fence;
    private EngineReach reach;
    private boolean followOn;
    /** Whether any install ran this round: until then a hull no seat holds carries no wrapper to remove. */
    private boolean everInstalled;
    private Entry[] table = new Entry[8];
    private int size;
    private long failures;
    private int callFailures;
    private String callFirstFailure;

    /**
     * The game-free entry: every seam given. {@code followOn} = the mode until the first {@link #reconcile}.
     */
    public AutofireFollowInstall(HullLists lists, AutofireFollowRows rows, AutofireFollowFence fence, SimClock clock,
            BodyResolve resolve, EngineReach reach, AutofireFollowRoundLine roundLine, boolean followOn) {
        this(lists, rows, given(Objects.requireNonNull(fence, "fence")), clock, resolve,
                given(Objects.requireNonNull(reach, "reach")), roundLine, followOn);
    }

    private AutofireFollowInstall(HullLists lists, AutofireFollowRows rows,
            SeamBuild<? extends AutofireFollowFence> fenceBuild, SimClock clock, BodyResolve resolve,
            SeamBuild<? extends EngineReach> reachBuild, AutofireFollowRoundLine roundLine, boolean followOn) {
        this.lists = Objects.requireNonNull(lists, "lists");
        this.rows = Objects.requireNonNull(rows, "rows");
        this.fenceBuild = Objects.requireNonNull(fenceBuild, "fenceBuild");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.resolve = Objects.requireNonNull(resolve, "resolve");
        this.reachBuild = Objects.requireNonNull(reachBuild, "reachBuild");
        this.roundLine = Objects.requireNonNull(roundLine, "af_round_line");
        this.followOn = followOn;
    }

    /**
     * The fence and reach built at the first ON install (a build that throws or answers null skips that install,
     * counted, and is tried again at the next install).
     */
    public static AutofireFollowInstall withLazySeams(HullLists lists, AutofireFollowRows rows,
            SeamBuild<? extends AutofireFollowFence> fenceBuild, SimClock clock, BodyResolve resolve,
            SeamBuild<? extends EngineReach> reachBuild, AutofireFollowRoundLine roundLine, boolean followOn) {
        return new AutofireFollowInstall(lists, rows, fenceBuild, clock, resolve, reachBuild, roundLine, followOn);
    }

    /**
     * The round's live home on {@code binding}'s engine: the lists through the hull's weapon groups, vanilla's own
     * fence over the round's combat engine and the game settings (read by name off the engine's class loader), the
     * live engine reach. MAIN'S JOIN: the rows, the resolver and the round line are the
     * session's, handed in at the mint ({@code PilotServeSession.mintRound}).
     *
     * @param rows      the round's LIVE blocks (a seat's block off its apply state)
     * @param clock     the sim tick a follow pass serves (the serve's applying tick)
     * @param resolve   the round's ONE body resolver (a row's wire id to a body in play)
     * @param roundLine the serve's af_follow round line
     * @param followOn the mode at the mint (the takes before the round's first reconcile read it)
     */
    public static AutofireFollowInstall live(EngineCombatBinding binding, AutofireFollowRows rows, SimClock clock,
            BodyResolve resolve, AutofireFollowRoundLine roundLine, boolean followOn) {
        Objects.requireNonNull(binding, "binding");
        return new AutofireFollowInstall(new LiveLists(binding), rows,
                () -> new VanillaAutofireFence(binding.engine, liveSettings(binding.engine),
                        VanillaAutofireFence.liveFiringTime()),
                clock, resolve, AutofireFollowProxy.LiveReach::new, roundLine, followOn);
    }

    /**
     * Seat {@code seatWireId} takes {@code hull}: recorded (either mode); mode ON = wrapped now. A different hull than
     * the one recorded = uninstalled from the old one first, then a FRESH install (a wrapper keeps its install-time
     * mount). Another seat's record of this hull is dropped. A non-positive id or a null hull = no-op (only a hull
     * holder flies guns).
     */
    public void take(long seatWireId, Object hull) {
        if (seatWireId <= 0 || hull == null) {
            return;
        }
        beginCall();
        Entry e = entryFor(seatWireId, true);
        if (e.hull == hull) {
            if (followOn && !e.installed) {
                installOn(e);
            }
            endCall("take", seatWireId);
            return;
        }
        boolean heldWrapped = dropOtherHolders(e, hull);
        if (e.hull != null && e.installed) {
            uninstallFrom(e.hull);
        }
        e.hull = hull;
        e.installed = false;
        if (followOn) {
            installOn(e);
        } else if (heldWrapped) {
            uninstallFrom(hull);
        }
        endCall("take", seatWireId);
    }

    /**
     * Seat {@code seatWireId} left its hull: uninstalled from the hull RECORDED at the take (when the install ran),
     * and the record emptied; the seat's follow context stays (its meters are the round's). Idempotent.
     */
    public void leave(long seatWireId) {
        Entry e = entryFor(seatWireId, false);
        if (e == null || e.hull == null) {
            return;
        }
        beginCall();
        if (e.installed) {
            uninstallFrom(e.hull);
        }
        e.hull = null;
        e.installed = false;
        endCall("leave", seatWireId);
    }

    /**
     * The once-a-tick mode reconcile: {@code on} = the mode for this tick (and the takes until the next call).
     * Installs on every held hull not yet installed (ON), removes from every installed one (OFF).
     */
    public void reconcile(boolean on) {
        followOn = on;
        beginCall();
        for (int i = 0; i < size; i++) {
            Entry e = table[i];
            if (e.hull == null || e.installed == on) {
                continue;
            }
            if (on) {
                installOn(e);
            } else {
                uninstallFrom(e.hull);
                e.installed = false;
            }
        }
        endCall("reconcile", 0L);
    }

    /**
     * A hull's AI was detached by a path that is not a take (a grace or transit park ending): the install keys on a
     * seat HOLDING the hull, never on the call site. A hull some seat's record holds = left to that record; a hull no
     * seat holds = every wrapper removed, never installed.
     */
    public void onHullDetached(Object hull) {
        if (hull == null || !everInstalled) {
            return;
        }
        for (int i = 0; i < size; i++) {
            if (table[i].hull == hull) {
                return;
            }
        }
        beginCall();
        uninstallFrom(hull);
        endCall("detach", 0L);
    }

    /** The mode this home last saw (the mint's, then each reconcile's). */
    public boolean followOn() {
        return followOn;
    }

    /** Failed engine-touching operations this round (installs, removals, seam builds); the round line reads it. */
    public long failures() {
        return failures;
    }

    /** Seats this home has a row for (every seat that took a hull this round). */
    public int seatCount() {
        return size;
    }

    /** The hull seat {@code seatWireId} holds by this home's record, or null (none, or it left). */
    public Object hullOf(long seatWireId) {
        Entry e = entryFor(seatWireId, false);
        return e == null ? null : e.hull;
    }

    /** Whether the install ran on the hull seat {@code seatWireId} holds (its outcome counted, failed or not). */
    public boolean installRan(long seatWireId) {
        Entry e = entryFor(seatWireId, false);
        return e != null && e.installed;
    }

    /** Seat {@code seatWireId}'s follow context for the round (its meters), or null until its first ON install. */
    public Seat seatOrNull(long seatWireId) {
        Entry e = entryFor(seatWireId, false);
        return e == null ? null : e.seat;
    }

    private void installOn(Entry e) {
        e.installed = true;
        everInstalled = true;
        try {
            if (!seamsReady()) {
                return;
            }
            if (e.seat == null) {
                e.seat = new Seat(e.seatWireId, rows, fence, clock, resolve, reach);
                roundLine.add(e.seat); // BEFORE the install: a Seat whose install throws still prints its meters
            }
            List<? extends List<?>> groups = lists.autofireListsOf(e.hull);
            if (groups == null) {
                return;
            }
            for (int g = 0; g < groups.size(); g++) {
                List<?> ais = groups.get(g);
                if (ais != null) {
                    AutofireFollowProxy.install(ais, e.seat);
                }
            }
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    private void uninstallFrom(Object hull) {
        try {
            List<? extends List<?>> groups = lists.autofireListsOf(hull);
            if (groups == null) {
                return;
            }
            for (int g = 0; g < groups.size(); g++) {
                List<?> ais = groups.get(g);
                if (ais != null) {
                    AutofireFollowProxy.uninstall(ais);
                }
            }
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    private boolean seamsReady() {
        if (fence != null && reach != null) {
            return true;
        }
        try {
            AutofireFollowFence builtFence = Objects.requireNonNull(fenceBuild.build(), "af_fence");
            EngineReach builtReach = Objects.requireNonNull(reachBuild.build(), "af_reach");
            fence = builtFence;
            reach = builtReach;
            return true;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            fail(failure);
            return false;
        }
    }

    /** Drops every OTHER seat's record of {@code hull}; true when one of them had installed on it. */
    private boolean dropOtherHolders(Entry taker, Object hull) {
        boolean wrapped = false;
        for (int i = 0; i < size; i++) {
            Entry other = table[i];
            if (other != taker && other.hull == hull) {
                wrapped |= other.installed;
                other.hull = null;
                other.installed = false;
            }
        }
        return wrapped;
    }

    private Entry entryFor(long seatWireId, boolean create) {
        for (int i = 0; i < size; i++) {
            if (table[i].seatWireId == seatWireId) {
                return table[i];
            }
        }
        if (!create) {
            return null;
        }
        if (size == table.length) {
            table = Arrays.copyOf(table, size * 2);
        }
        Entry e = new Entry(seatWireId);
        table[size++] = e;
        return e;
    }

    private void beginCall() {
        callFailures = 0;
        callFirstFailure = null;
    }

    private void fail(Throwable failure) {
        failures++;
        if (callFailures++ == 0) {
            roundLine.noteHomeFailure(); // once a failed call (home_fail on the af_follow round line)
            Throwable named = failure instanceof InvocationTargetException && failure.getCause() != null
                    ? failure.getCause() : failure;
            callFirstFailure = named.getClass().getName();
        }
    }

    private void endCall(String op, long wireId) {
        if (callFailures > 0) {
            System.out.println("autofire-follow home FAILED op=" + op + " wire_id=" + wireId
                    + " count=" + callFailures + " first=" + callFirstFailure);
            callFailures = 0;
            callFirstFailure = null;
        }
    }

    private static <T> SeamBuild<T> given(T seam) {
        return () -> seam;
    }

    private static Object liveSettings(Object combatEngine) throws ReflectiveOperationException {
        ClassLoader loader = Objects.requireNonNull(combatEngine, "af_engine").getClass().getClassLoader();
        Object settings = Class.forName(GLOBAL_CLASS, true, loader).getMethod("getSettings").invoke(null);
        if (settings == null) {
            throw new IllegalStateException("af_settings");
        }
        return settings;
    }

    /**
     * The live lists: the hull's weapon groups ({@code ShipAPI.getWeaponGroupsCopy}, a copy of the group list whose
     * groups are the live ones), then each group's {@code WeaponGroupAPI.getAIPlugins}, which answers the group's own
     * list field. An unbound groups seam = null (nothing to reach).
     */
    private static final class LiveLists implements HullLists {
        private final EngineCombatBinding binding;
        private Method getAIPlugins;

        LiveLists(EngineCombatBinding binding) {
            this.binding = binding;
        }

        @Override
        public List<? extends List<?>> autofireListsOf(Object hull) throws Throwable {
            List<?> groups = binding.weaponGroupsCopyOrNull(hull);
            if (groups == null) {
                return null;
            }
            Method aiPlugins = getAIPlugins;
            if (aiPlugins == null) {
                aiPlugins = Class.forName(WEAPON_GROUP_API, false, hull.getClass().getClassLoader())
                        .getMethod("getAIPlugins");
                getAIPlugins = aiPlugins;
            }
            List<List<?>> out = new ArrayList<>(groups.size());
            for (int g = 0; g < groups.size(); g++) {
                Object ais = aiPlugins.invoke(groups.get(g));
                if (ais instanceof List<?> list) {
                    out.add(list);
                }
            }
            return out;
        }
    }
}
