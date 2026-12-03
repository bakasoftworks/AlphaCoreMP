package cc.starsector.server.ops;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The ops console's Kill = the STOP FILE FIRST, one order ({@link OpsConsole}'s
 * {@code POST /api/kill}). WHY: the public serve runs under
 * {@link ServeLauncher}'s {@link ServeSupervisor}, which RELAUNCHES a life that dies; a bare
 * {@code destroyForcibly} of the writer pid (the old Kill) just starts life N+1. The stop
 * file is the supervisor's own verb (it polls it each second and before every relaunch,
 * {@code ServeSupervisor.loop} / {@code awaitOrStop}), so it is written BEFORE anything is
 * ended; the launcher is ended only as the LAST resort and only after every running life it
 * started (a Windows {@code destroy()} is {@code TerminateProcess}: the launcher's shutdown hook
 * never runs, so a launcher ended first would orphan its serve).
 *
 * <p>{@link #killOrder} is PURE (every effect through its lambdas) and pinned by
 * {@link ServerOpsKillSelftest}'s {@code kill-order-*} rows; {@link #killPublicServe} is the real
 * wiring the console calls. The call is BLOCKING (≤ 2 × the 8 s bound): the web answers when it
 * returns.
 *
 * <p>The gap between lives (writer dead, launcher alive) is killable;
 * the writer kill is skipped there.
 *
 */
public final class ServerOpsKill {
    private ServerOpsKill() {
    }

    /** The one outcome both shells show. {@code terminalRow} = the supervisor's terminal receipt
     * row seen within the bound ({@code null} = none); {@code livesKilled} = the receipt's
     * still-running life pids this order ended (only when no terminal row came); {@code text} =
     * the one ASCII operator sentence. */
    public record Outcome(boolean stopWritten, boolean writerKilled, String terminalRow,
            List<Long> livesKilled, boolean launcherKilled, String text) {
        /** True only for step 1's refusal (neither the writer nor the launcher alive): nothing
         * was written or ended — the web keeps its "Kill refused" answer for exactly this. */
        public boolean nothingToStop() {
            return NOTHING_TO_STOP.equals(text);
        }
    }

    /** The poll wait (a test fake records instead of sleeping). */
    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    /** Step 1's refusal text (the web's refusal keys on it through {@link Outcome#nothingToStop}). */
    public static final String NOTHING_TO_STOP = "nothing to stop: no live server or launcher";
    /** The real poll cadence = {@code ServeSupervisor}'s own 1 s stop-file poll. */
    static final long POLL_MS = 1_000L;
    /** The real bound: the supervisor's 1 s poll + its 2 s relaunch pause
     * ({@link ServeLauncher#RELAUNCH_DELAY_MS}) + slack for its receipt write and exit. */
    static final long BOUND_MS = 8_000L;
    /** A launcher started this long after its flight's stamp still counts as that flight's
     * (the stamp is second-truncated and taken after the lock); later = a recycled pid. */
    static final long LAUNCHER_START_SLACK_MS = 60_000L;
    /** The receipt window Kill hands on: its LAST 64 KiB, complete lines only ({@link
     * LaneFollow#receiptTailLines}). WHY: a long-failing Start refunds its relaunch budget, so one
     * flight's receipt grows without bound (about 100 B a refunded life), while the terminal row and
     * the running life sit at its END. */
    static final int RECEIPT_TAIL_BYTES = 65_536;
    /** The receipt head the launcher gate reads: {@code supervisor_pid=} is the supervisor's FIRST row. */
    static final int RECEIPT_HEAD_BYTES = 4_096;
    /** A running life's live process matches its recorded {@code life=N start_ms=} row within this. */
    static final long LIFE_START_MATCH_MS = 1_000L;
    /** {@link LifeGuard}'s {@code recordedStartMs} when the receipt carries no start row for the life. */
    static final long NO_START_ROW = -1L;

    /** The supervisor's terminal receipt rows ({@code ServeSupervisor.loop}). */
    static final Pattern TERMINAL_ROW =
            Pattern.compile("^(stopped|clean_exit|refused_exit|relaunch_budget_exhausted|record_disk_refused)"
                    + "=true( lives=\\d+)?$");
    private static final Pattern LIFE_PID_ROW = Pattern.compile("^life=(\\d{1,9}) pid=(\\d{1,18})$");
    private static final Pattern LIFE_EXIT_ROW = Pattern.compile("^life=(\\d{1,9}) exit=");
    /** A life's own start instant, epoch ms (non-negative, at most 15 digits). Written by
     * {@link ServeSupervisor} right after the life's pid row; a receipt without one (an older supervisor's,
     * or a platform reporting no start instant) takes {@link #lifeStartFits}' weaker flight window. Its shape matches none
     * of the other receipt readers' rows ({@code LIFE_PID_ROW}, {@code LIFE_EXIT_ROW},
     * {@link #TERMINAL_ROW}, {@link LaneFollow#parseLifeFailure}, {@link LaneFollow#parseTerminalRow}). */
    private static final Pattern LIFE_START_ROW = Pattern.compile("^life=(\\d{1,9}) start_ms=(\\d{1,15})$");
    private static final Pattern SUPERVISOR_PID_ROW = Pattern.compile("^supervisor_pid=(\\d{1,18})$");
    /** The pointer's flight-dir shape = {@link ServeLauncher#FLIGHT_PREFIX} +
     * {@link ServeLauncher#FLIGHT_STAMP} (= {@code LaneFollow}'s private {@code FLIGHT_DIR} twin);
     * group 1 = the local-time stamp. Never an arbitrary path. */
    private static final Pattern FLIGHT_DIR =
            Pattern.compile(Pattern.quote(ServeLauncher.FLIGHT_PREFIX) + "([0-9]{8}-[0-9]{6})");

    /**
     * The order, pure: (1) proceed only if the writer OR the launcher
     * is alive (a pid ≤ 0 = unknown = not alive), else {@link #NOTHING_TO_STOP}; (2) write the
     * EMPTY {@code stopFile} (its parent created; a failure is SAID — the server will relaunch —
     * and the order continues); (3) end the writer only when it is alive (skipped in the gap
     * between lives); (4) poll {@code receiptLines} every {@code pollMs} up to {@code boundMs}
     * for a terminal row; (5) with one, confirm the launcher exits (the same bound, once);
     * (6) without one, end the receipt's RUNNING life ({@link #runningLife}: its LAST
     * {@code life=N pid=P} row, while no {@code life=N exit=} row follows it) when it is still alive
     * AND {@code lifeKillable} (a live pid the guard refuses is SAID and left alone), THEN the
     * launcher — the launcher LAST, never first; (7) the stop file
     * is left in place (the next launcher claims it after its lock: an order when written after
     * that launcher started, else deleted as stale). An interrupt during a
     * wait ends the order where it stands (no escalation) and re-asserts the interrupt flag.
     *
     * @param writerPid   the snapshot writer's pid, &gt; 0; 0 = unknown / not live
     * @param launcherPid the launcher (supervisor) pid, &gt; 0; 0 = unknown
     * @param lifeKillable is the running life's live pid really THAT life's process ({@link #lifeGuard}
     *                    in the real wiring); the 9-arg shape passes {@code alive}
     * @param pollMs      &gt; 0
     * @param boundMs     ≥ 0
     */
    public static Outcome killOrder(Path stopFile, long writerPid, long launcherPid,
            LongPredicate alive, LongConsumer kill, Supplier<List<String>> receiptLines,
            Sleeper sleeper, long pollMs, long boundMs) {
        return killOrder(stopFile, writerPid, launcherPid, alive, (pid, recordedStartMs) -> alive.test(pid), kill,
                receiptLines, sleeper, pollMs, boundMs);
    }

    /** Step (6)'s guard over the receipt's running life: {@code pid} &gt; 0, {@code recordedStartMs} = the
     * life's {@code life=N start_ms=} row (epoch ms, &gt;= 0) or {@link #NO_START_ROW}.
     * */
    @FunctionalInterface
    public interface LifeGuard {
        boolean killable(long pid, long recordedStartMs);
    }

    /** {@link #killOrder(Path, long, long, LongPredicate, LongConsumer, Supplier, Sleeper, long, long)} with
     * step (6)'s {@code lifeKillable} guard explicit. */
    public static Outcome killOrder(Path stopFile, long writerPid, long launcherPid,
            LongPredicate alive, LifeGuard lifeKillable, LongConsumer kill, Supplier<List<String>> receiptLines,
            Sleeper sleeper, long pollMs, long boundMs) {
        Objects.requireNonNull(stopFile, "stopFile");
        if (pollMs <= 0 || boundMs < 0) {
            throw new IllegalArgumentException("killOrder needs pollMs > 0 and boundMs >= 0");
        }
        boolean writerUp = writerPid > 0 && alive.test(writerPid);
        boolean launcherUp = launcherPid > 0 && alive.test(launcherPid);
        if (!writerUp && !launcherUp) {
            return new Outcome(false, false, null, List.of(), false, NOTHING_TO_STOP);
        }
        // (2) the stop file FIRST — the supervisor's own verb, before anything is ended
        boolean stopWritten;
        String stopFailure = null;
        try {
            Path parent = stopFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(stopFile, new byte[0]);
            stopWritten = true;
        } catch (IOException | RuntimeException e) {
            stopWritten = false;
            stopFailure = e.getClass().getSimpleName();
        }
        StringBuilder text = new StringBuilder(stopWritten ? "stop file written"
                : "stop file not written (" + stopFailure + "): the server will relaunch");
        // (3) the writer, only when alive (the gap between lives has none)
        if (writerUp) {
            kill.accept(writerPid);
            text.append("; server pid ").append(writerPid).append(" ended");
        } else {
            text.append("; no live server process (between restarts)");
        }
        // (4) the supervisor's terminal row within the bound
        String terminal = null;
        boolean interrupted = false;
        try {
            terminal = terminalRowOf(receiptLines.get());
            for (long waited = 0; terminal == null && waited < boundMs; waited += pollMs) {
                sleeper.sleep(pollMs);
                terminal = terminalRowOf(receiptLines.get());
            }
            // (5) with a terminal row: the launcher exits once its run() returns
            if (terminal != null && launcherPid > 0) {
                for (long waited = 0; alive.test(launcherPid) && waited < boundMs; waited += pollMs) {
                    sleeper.sleep(pollMs);
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
            Thread.currentThread().interrupt();
        }
        if (interrupted) {
            text.append("; interrupted while waiting for the launcher's receipt (stop file left in place)");
            return new Outcome(stopWritten, writerUp, terminal, List.of(), false, text.toString());
        }
        if (terminal != null) {
            text.append("; launcher receipt: ").append(terminal);
            if (launcherPid > 0) {
                text.append(alive.test(launcherPid)
                        ? "; launcher pid " + launcherPid + " still running after " + (boundMs / 1000) + " s"
                        : "; launcher pid " + launcherPid + " exited");
            }
            return new Outcome(stopWritten, writerUp, terminal, List.of(), false, text.toString());
        }
        // (6) no terminal row: the receipt's running life first, THEN the launcher (never first).
        // ONE candidate, the receipt's last life, so no earlier life's pid is ever ended
        text.append("; no stop receipt within ").append(boundMs / 1000).append(" s");
        List<Long> livesKilled = new ArrayList<>();
        RunningLife life = runningLife(receiptLines.get());
        long pid = life == null ? 0L : life.pid();
        if (pid > 0 && alive.test(pid)) {
            if (writerUp && pid == writerPid) {
                // Step (3) already ended this pid; a process alive under it ~8 s later is a
                // recycled pid (the dead supervisor never wrote the exit row) - never ended twice
                text.append("; server life pid ").append(pid).append(" was already ended at step 3 (not re-ended)");
            } else if (!lifeKillable.killable(pid, life.startMs())) {
                // a recycled pid: the receipt's life died unrecorded and another process wears its number
                text.append("; server life pid ").append(pid).append(" left alone (not this flight's process)");
            } else {
                kill.accept(pid);
                livesKilled.add(pid);
                text.append("; ended server life pid ").append(pid);
            }
        }
        boolean launcherKilled = false;
        if (launcherPid > 0 && alive.test(launcherPid)) {
            kill.accept(launcherPid);
            launcherKilled = true;
            text.append("; then ended launcher pid ").append(launcherPid);
        } else {
            text.append(launcherPid > 0 ? "; launcher pid " + launcherPid + " already gone"
                    : "; no launcher pid known");
        }
        return new Outcome(stopWritten, writerUp, null, List.copyOf(livesKilled), launcherKilled,
                text.toString());
    }

    /**
     * The flight pointer's launcher pid, 0 = none: {@code latest.txt}'s first line names
     * {@code flight-yyyyMMdd-HHmmss} → its {@code wrapper-receipt.txt} → the first
     * {@code supervisor_pid=N} row (the supervisor's own first row) → N when that process is
     * alive AND started no later than the flight stamp (local time) + {@link
     * #LAUNCHER_START_SLACK_MS} — the pid-reuse guard ({@code ServerOpsCore.writerAlive}'s idea:
     * the launcher starts before it creates its flight). An unreadable start instant = alive. In
     * a DST fold the LATER offset is taken (the permissive side). Bounded reads, missing /
     * malformed anything = 0.
     */
    public static long launcherPidOf(Path flightPointer) {
        long pid = supervisorPidOf(flightPointer);
        if (pid <= 0) {
            return 0L;
        }
        Instant stamp = flightStampOf(flightPointer);
        if (stamp == null) {
            return 0L;
        }
        long latestStartMs = stamp.toEpochMilli() + LAUNCHER_START_SLACK_MS;
        long found = pid;
        return ProcessHandle.of(pid).map(h -> h.isAlive()
                && h.info().startInstant().map(t -> t.toEpochMilli() <= latestStartMs).orElse(true))
                .orElse(false) ? found : 0L;
    }

    /** The pointer's receipt {@code supervisor_pid=N} row (the supervisor's own first row), 0 = no
     * pointer / receipt / row. No liveness or start-time check: {@link #launcherPidOf} adds those. */
    static long supervisorPidOf(Path flightPointer) {
        Path receipt = receiptOf(flightPointer);
        return receipt == null ? 0L
                : supervisorPidIn(LaneFollow.readHead(receipt, RECEIPT_HEAD_BYTES).lines().toList());
    }

    /** The first {@code supervisor_pid=N} row's N among receipt {@code lines}, 0 = none. */
    static long supervisorPidIn(List<String> lines) {
        for (String raw : lines) {
            Matcher m = SUPERVISOR_PID_ROW.matcher(raw.trim());
            if (m.matches()) {
                return Long.parseLong(m.group(1));
            }
        }
        return 0L;
    }

    /**
     * The real wiring both shells call. {@code run} = the launcher's {@code run/} =
     * {@code opsFile}'s grandparent (the launcher layout {@code run/ops/ops-status.txt}); the stop
     * file = {@code run/stop}; the launcher pid, in this order: {@code knownLauncher} when it is
     * alive AND the pointer's receipt names its pid; else {@link #launcherPidOf} over
     * {@code run/latest.txt} (a LIVE previous flight wins over the known Process); else, when that
     * yields none, the alive {@code knownLauncher} itself - the spawned launcher before its receipt
     * exists, while the pointer still names the previous, finished flight. That last trust is safe
     * because the launcher honours a stop written after its own start at every point of its boot
     * ({@link ServeLauncher#stopOrderedAtBoot}, then its supervisor's own poll). A trusted known
     * launcher is tested and ended through its own {@code Process}, never by a pid it may have
     * released. The receipt = {@link FlightReceipt} (re-read each poll, handed only once it names
     * the launcher); kill = {@code destroyForcibly} (never this JVM), the receipt's running life only
     * through {@link #lifeGuard}; poll {@link #POLL_MS}, bound {@link #BOUND_MS}. BLOCKS up to 2 × the
     * bound.
     *
     * <p>The shells' known {@code Process} never outranks a live
     * flight, and the previous flight's receipt (its stale {@code stopped=true}, its lives' recycled
     * pids) is never read for a launcher it does not name. Merged with the Start chain, the known
     * Process is first the STAGE pwsh: trusted the same way, it is ended last, after the bound (the
     * chain then starts no launcher); a stage that hands over inside the bound starts its launcher
     * AFTER the stop was written, so that launcher clears the stop as stale and this order reads no
     * receipt. And a receipt life whose supervisor died unrecorded may wear a recycled pid: ended
     * only when its live start matches the life's own recorded start, or, on a receipt without one,
     * when it started after the flight stamp (second-truncated, taken before any life spawns) and
     * before this order ({@link #lifeStartFits}); an unreadable start instant = left alone (a kill
     * stays conservative).
     *
     * @param writerPid the LIVE snapshot writer's pid (&gt; 0), 0 when no live writer
     * @param knownLauncher the shell's own launcher {@code Process}, or {@code null}
     */
    public static Outcome killPublicServe(Path opsFile, long writerPid, Process knownLauncher) {
        Path opsDir = opsFile.toAbsolutePath().getParent();
        Path run = opsDir == null ? null : opsDir.getParent();
        if (run == null) {
            throw new IllegalArgumentException("the ops file has no launcher run folder above it");
        }
        Path pointer = run.resolve(ServeLauncher.POINTER_FILE);
        long receiptPid = supervisorPidOf(pointer);
        boolean knownUp = knownLauncher != null && knownLauncher.isAlive();
        Process trusted = null;
        long launcherPid;
        if (knownUp && receiptPid > 0 && knownLauncher.pid() == receiptPid) {
            trusted = knownLauncher;
            launcherPid = receiptPid;
        } else {
            launcherPid = launcherPidOf(pointer); // a LIVE previous flight wins over the known Process
            if (launcherPid == 0L && knownUp) {
                // The pointer yields no live launcher - the alive known one is
                // trusted (its boot honours this order's stop), its receipt gated by FlightReceipt
                trusted = knownLauncher;
                launcherPid = knownLauncher.pid();
            }
        }
        FlightReceipt receipt = new FlightReceipt(pointer, launcherPid);
        // A life also started BEFORE this order began - the stop file is written first, so a
        // live supervisor spawns no life after it; a process born during the order's waits wears a recycled pid
        long orderStartMs = System.currentTimeMillis();
        long self = ProcessHandle.current().pid();
        Process launcherProcess = trusted;
        long trustedPid = launcherPid;
        return killOrder(run.resolve(ServeLauncher.STOP_FILE), writerPid, launcherPid,
                pid -> launcherProcess != null && pid == trustedPid ? launcherProcess.isAlive()
                        : pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                lifeGuard(receipt, orderStartMs),
                pid -> {
                    if (launcherProcess != null && pid == trustedPid) {
                        launcherProcess.destroyForcibly();
                    } else if (pid > 0 && pid != self) {
                        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
                    }
                },
                receipt, Thread::sleep, POLL_MS, BOUND_MS);
    }

    /**
     * The receipt {@link #killOrder} polls, re-read from the pointer on EVERY {@link #get}: for a
     * launcher pid &gt; 0 the pointer's flight's lines are handed only once that receipt's
     * {@code supervisor_pid=} row names the pid - until then {@code List.of()} (no terminal row, no
     * life). WHY: a trusted known launcher has no receipt yet while the pointer still names the
     * PREVIOUS flight, whose stale terminal row would read as this order's success and whose lives
     * may be recycled pids. The gate reads the receipt's HEAD ({@code supervisor_pid=} is the
     * supervisor's first row, {@link #RECEIPT_HEAD_BYTES}); the lines handed are its TAIL
     * ({@link #RECEIPT_TAIL_BYTES}, complete lines), where a long receipt's terminal row and running
     * life sit. {@link #earliestLifeStartMs} = the handed flight's stamp - 1 s
     * ({@code Long.MAX_VALUE} while nothing is handed or the stamp is unreadable: no life is
     * killable), re-derived from the SAME pointer read as the lines, so the life guard never pairs
     * one flight's lives with another flight's stamp. A launcher pid of 0 (none known: an orphaned
     * serve) is handed the pointer's receipt as read.
     *
     *
     */
    static final class FlightReceipt implements Supplier<List<String>> {
        private final Path pointer;
        private final long launcherPid;
        private long earliestLifeStartMs = Long.MAX_VALUE;

        /** @param launcherPid the launcher this order targets, &gt; 0; 0 = none known (no gate) */
        FlightReceipt(Path pointer, long launcherPid) {
            this.pointer = Objects.requireNonNull(pointer, "pointer");
            this.launcherPid = launcherPid;
        }

        @Override
        public List<String> get() {
            earliestLifeStartMs = Long.MAX_VALUE;
            Matcher flight = flightOf(pointer);
            if (flight == null) {
                return List.of();
            }
            Path receipt = pointer.resolveSibling(flight.group()).resolve(LaneFollow.RECEIPT_FILE);
            // The gate on the HEAD, the verdict rows from the TAIL (a head
            // read past 64 KiB never changes, so a long receipt's terminal row and running life were never seen)
            List<String> head = LaneFollow.readHead(receipt, RECEIPT_HEAD_BYTES).lines().toList();
            if (launcherPid > 0 && supervisorPidIn(head) != launcherPid) {
                return List.of();
            }
            List<String> lines = LaneFollow.receiptTailLines(receipt, RECEIPT_TAIL_BYTES);
            Instant stamp = stampOf(flight);
            earliestLifeStartMs = stamp == null ? Long.MAX_VALUE : stamp.toEpochMilli() - 1_000L;
            return lines;
        }

        /** The lower start bound of a killable life of the lines last handed (epoch ms). */
        long earliestLifeStartMs() {
            return earliestLifeStartMs;
        }
    }

    /** The LAST terminal row (trimmed: the supervisor writes the platform line separator), or null.
     * A supervisor's loop writes at most one (each is followed by its return), so first and last
     * agree on every receipt it writes; the last is the one a tail window is sure to hold. */
    static String terminalRowOf(List<String> lines) {
        String last = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (TERMINAL_ROW.matcher(line).matches()) {
                last = line;
            }
        }
        return last;
    }

    /** The receipt's running life: {@code life} 1..999,999,999; {@code pid} as written (0..18 digits'
     * worth; the order skips a pid &lt;= 0); {@code startMs} = its start row's epoch ms, or
     * {@link #NO_START_ROW}. */
    record RunningLife(int life, long pid, long startMs) {
    }

    /**
     * The receipt's RUNNING life, or null: ONLY the LAST {@code life=N pid=P} row is a candidate (the
     * supervisor runs one life at a time and writes a life's exit row only after its process has
     * exited, so no earlier life's process is still the serve's), and only while no
     * {@code life=N exit=} row follows it. Its start = the last {@code life=N start_ms=} row for the
     * same N after the pid row. A row the read window cut never arrives here
     * ({@link LaneFollow#receiptTailLines} drops it).
     *
     */
    static RunningLife runningLife(List<String> lines) {
        int at = -1;
        Matcher pidRow = null;
        for (int i = lines.size() - 1; i >= 0 && pidRow == null; i--) {
            Matcher m = LIFE_PID_ROW.matcher(lines.get(i).trim());
            if (m.matches()) {
                at = i;
                pidRow = m;
            }
        }
        if (pidRow == null) {
            return null;
        }
        int life = Integer.parseInt(pidRow.group(1));
        long startMs = NO_START_ROW;
        for (int i = at + 1; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            Matcher exit = LIFE_EXIT_ROW.matcher(line);
            if (exit.find() && Integer.parseInt(exit.group(1)) == life) {
                return null;
            }
            Matcher start = LIFE_START_ROW.matcher(line);
            if (start.matches() && Integer.parseInt(start.group(1)) == life) {
                startMs = Long.parseLong(start.group(2));
            }
        }
        return new RunningLife(life, Long.parseLong(pidRow.group(2)), startMs);
    }

    /**
     * The real wiring's step (6) guard: the running life's pid is ended only when it is alive, is not
     * this JVM, and its live start instant passes {@link #lifeStartFits} (the window's lower bound =
     * the {@code receipt}'s last handed flight stamp - 1 s). WHY: the receipt's life may have died
     * unrecorded (its supervisor ended too) and another same-user process may wear its pid since;
     * {@code destroyForcibly} on that ends a process that is not the serve's.
     *
     */
    static LifeGuard lifeGuard(FlightReceipt receipt, long orderStartMs) {
        long self = ProcessHandle.current().pid();
        return (pid, recordedStartMs) -> pid > 0 && pid != self && ProcessHandle.of(pid)
                .map(h -> h.isAlive() && lifeStartFits(recordedStartMs, h.info().startInstant().orElse(null),
                        receipt.earliestLifeStartMs(), orderStartMs))
                .orElse(false);
    }

    /**
     * Pure: is a live process that started at {@code liveStart} the receipt life's? With the life's
     * own start row ({@code recordedStartMs} &gt;= 0) its start must lie within
     * {@link #LIFE_START_MATCH_MS} of it: one process's start instant, the binding bound. With none
     * ({@link #NO_START_ROW}) the flight window stands, at or after {@code earliestMs} (the flight
     * stamp - 1 s) and at or before {@code orderStartMs}: the WEAKER bound, since on a days-old
     * flight any same-user process started since the stamp passes it. An unreadable start
     * ({@code null}) is never a match (a kill stays conservative).
     *
     */
    static boolean lifeStartFits(long recordedStartMs, Instant liveStart, long earliestMs, long orderStartMs) {
        if (liveStart == null) {
            return false;
        }
        long startedMs = liveStart.toEpochMilli();
        if (recordedStartMs >= 0L) {
            return Math.abs(startedMs - recordedStartMs) <= LIFE_START_MATCH_MS;
        }
        return startedMs >= earliestMs && startedMs <= orderStartMs;
    }

    /** The pointer's flight dir name (validated), or null. */
    private static Matcher flightOf(Path pointer) {
        if (pointer == null) {
            return null;
        }
        String flight = LaneFollow.readHead(pointer, 256).lines().findFirst().orElse("").trim();
        Matcher m = FLIGHT_DIR.matcher(flight);
        return m.matches() ? m : null;
    }

    /** {@code <pointer's dir>/<flight>/wrapper-receipt.txt}, or null when the pointer is absent / malformed. */
    private static Path receiptOf(Path pointer) {
        Matcher m = flightOf(pointer);
        return m == null ? null : pointer.resolveSibling(m.group()).resolve(LaneFollow.RECEIPT_FILE);
    }

    /** The flight dir's local-time stamp as an instant (DST fold: the later offset), or null. */
    private static Instant flightStampOf(Path pointer) {
        return stampOf(flightOf(pointer));
    }

    /** {@link #flightOf}'s match as its stamp's instant (DST fold: the later offset), or null. */
    private static Instant stampOf(Matcher m) {
        if (m == null) {
            return null;
        }
        try {
            return LocalDateTime.parse(m.group(1), ServeLauncher.FLIGHT_STAMP)
                    .atZone(ZoneId.systemDefault()).withLaterOffsetAtOverlap().toInstant();
        } catch (DateTimeParseException malformed) {
            return null; // a shape-valid but impossible date (month 13) = no flight
        }
    }
}
