package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.engine.EngineStore;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.engine.PackageStandards;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * The run service around its worker, without the engine: the worker is a small shell script in
 * place of the java command, so each case is fast and exact — what the parent hands the worker
 * (security review L4), how it reads the worker's streams and exit code, how it keeps an interrupt,
 * and the worker pool's slot and queue (REST review #10). The real worker JVM is
 * {@link RunServiceTest}'s.
 */
class RunServiceProcessTest
{

    @TempDir
    private Path dir;

    private EngineStore store;

    private PackageStandards standards;

    @BeforeEach
    void open() throws IOException
    {
        store = new EngineStore((Path) null);
        standards = new PackageStandards();
    }


    @AfterEach
    void close() throws IOException
    {
        store.close();
        standards.close();
    }


    private RunService service(EditorProperties aProperties) throws IOException
    {
        return new RunService(aProperties, store, standards, new WorkspaceService(aProperties));
    }


    private EditorProperties properties(Duration aTimeout, int aAnonymousPerMinute)
    {
        return RunServiceTest.properties(dir.resolve("ws"), aTimeout, 1, 1, aAnonymousPerMinute);
    }


    /** A worker that is this shell script; skipped where there is no POSIX shell. */
    private EditorProperties scripted(String aBody, Duration aTimeout) throws IOException
    {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "POSIX shell needed");
        Path script = dir.resolve("worker.sh");
        Files.writeString(script, "#!/bin/sh\n" + aBody + "\n", StandardCharsets.UTF_8);
        assertTrue(script.toFile().setExecutable(true));
        EditorProperties p = properties(aTimeout, 0);
        p.getRun().setJavaCommand(script.toString());
        return p;
    }


    private static RunReport run(RunService aRuns, String aCdt) throws IOException
    {
        return aRuns.run(RunServiceTest.corpus(), RemoteRepo.CHECK_B, RemoteRepo.CHECK_B_TEXT, null,
                RemoteRepo.SCENARIO_B_INVALID, aCdt, null);
    }


    private static void await(BooleanSupplier aCondition, String aWhat) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!aCondition.getAsBoolean())
        {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for " + aWhat);
            Thread.sleep(10);
        }
    }


    /** What {@link RunService} logged while {@code aAction} ran. */
    private static List<String> logged(Action aAction) throws IOException
    {
        Logger logger = (Logger) LoggerFactory.getLogger(RunService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            aAction.run();
        }
        finally
        {
            logger.detachAppender(appender);
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** An action of {@link #logged}. */
    @FunctionalInterface
    interface Action
    {

        void run() throws IOException;
    }

    @Test
    void aBadScenarioPathIsRefusedBeforeTheClientIsCounted() throws IOException
    {
        // "checked before anything is admitted": a refused request spends none of an anonymous
        // client's runs per minute (here: one)
        RunService runs = service(properties(Duration.ofMinutes(2), 1));
        EditorException e = assertThrows(EditorException.class,
                () -> runs.run(RunServiceTest.corpus(), RemoteRepo.CHECK_B, RemoteRepo.CHECK_B_TEXT,
                        null, RemoteRepo.CHECK_B, RemoteRepo.SCENARIO_B_INVALID_TEXT, "client-x"));
        assertEquals("BAD_PATH", e.code());
        try (RunService.Ticket t = runs.admit(RunService.clientRunner("client-x"), true))
        {
            assertTrue(t.anonymous(), "the client's one run is still there");
        }
    }


    @Test
    void prepareRefusesABadScenarioPathOfItsOwn() throws IOException
    {
        // the controller prepares without run(): prepare checks the path itself, before any export
        RunService runs = service(properties(Duration.ofMinutes(2), 0));
        EditorException e = assertThrows(EditorException.class,
                () -> runs.prepare(RunServiceTest.corpus(), RemoteRepo.CHECK_B,
                        RemoteRepo.CHECK_B_TEXT, null, RemoteRepo.CHECK_B,
                        RemoteRepo.SCENARIO_B_INVALID_TEXT));
        assertEquals("BAD_PATH", e.code());
        assertEquals(0, RunServiceTest.entries(dir.resolve("ws").resolve(RunService.RUNS_DIR)));
    }


    @Test
    void theWorkerProcessGetsOnlyTheMinimalEnvironment() throws IOException
    {
        // security review L4, at the process: what the worker sees is the parent's PATH & co.,
        // nothing else of the parent's
        Assumptions.assumeTrue(System.getenv("PATH") != null, "a PATH to pass on");
        Set<String> shellOwn = Set.of("PWD", "OLDPWD", "SHLVL", "_");
        List<String> dropped = System.getenv().keySet().stream().filter(
                k -> !RunService.WORKER_ENVIRONMENT.contains(k.toUpperCase(java.util.Locale.ROOT)))
                .filter(k -> !shellOwn.contains(k)).toList();
        Assumptions.assumeFalse(dropped.isEmpty(), "the parent has a variable to drop");
        Path seen = dir.resolve("env.txt");
        RunService runs = service(scripted("env > '" + seen + "'", Duration.ofSeconds(30)));
        RunReport r = run(runs, RemoteRepo.SCENARIO_B_INVALID_TEXT);
        assertEquals("WORKER_FAILED", r.code(), "the script answers no report");
        Set<String> names = new HashSet<>();
        for (String line : Files.readAllLines(seen, StandardCharsets.UTF_8))
        {
            int eq = line.indexOf('=');
            if (eq > 0)
            {
                names.add(line.substring(0, eq));
            }
        }
        assertTrue(names.contains("PATH"), "PATH is passed on: " + names);
        for (String k : dropped)
        {
            assertFalse(names.contains(k), k + " reached the worker: " + names);
        }
    }


    @Test
    void anExitCodeOfThreeIsReportedAsTheHeapCap() throws IOException
    {
        RunReport oom = run(service(scripted("exit 3", Duration.ofSeconds(30))),
                RemoteRepo.SCENARIO_B_INVALID_TEXT);
        assertEquals("ABORTED", oom.outcome());
        assertEquals("WORKER_FAILED", oom.code());
        assertTrue(
                oom.detail().contains(
                        "exit code 3 (out of memory: the heap cap 256m was" + " exhausted)"),
                oom.detail());
        RunReport failed = run(service(scripted("exit 2", Duration.ofSeconds(30))),
                RemoteRepo.SCENARIO_B_INVALID_TEXT);
        assertEquals("WORKER_FAILED", failed.code());
        assertTrue(failed.detail().contains("exit code 2 —"), failed.detail());
        assertFalse(failed.detail().contains("out of memory"), failed.detail());
    }


    @Test
    void aWorkerAnsweringSomethingElseThanAReportFails() throws IOException
    {
        RunReport r = run(service(scripted("echo not-a-report", Duration.ofSeconds(30))),
                RemoteRepo.SCENARIO_B_INVALID_TEXT);
        assertEquals("ABORTED", r.outcome());
        assertEquals("WORKER_FAILED", r.code());
        assertEquals("the run worker answered no report — the server log has its output",
                r.detail());
        assertEquals("child", r.worker());
    }


    @Test
    void theTooLargeDetailNamesTheCapInMebibytes() throws IOException
    {
        EditorProperties p = scripted("exec head -c 1100000 /dev/zero", Duration.ofSeconds(30));
        p.getRun().setMaxReportBytes(1024 * 1024);
        RunReport r = run(service(p), RemoteRepo.SCENARIO_B_INVALID_TEXT);
        assertEquals(RunService.TOO_LARGE, r.code());
        assertTrue(
                r.detail().startsWith("the run's report exceeded 1 MiB and the worker was killed"),
                r.detail());
    }


    /**
     * A worker script that exits once {@code aFlag} exists, leaving behind a process that runs
     * {@code aPrepare}, waits for the flag and then until the worker is gone (reaped), and only
     * then runs {@code aLate}: the late output always comes after the worker's exit.
     */
    private static String lateAfterExit(Path aFlag, String aPrepare, String aLate)
    {
        String flagged = "while [ ! -f '" + aFlag + "' ]; do sleep 0.05; done";
        return "p=$$\n(" + aPrepare + "; " + flagged
                + "; while kill -0 $p 2>/dev/null; do sleep 0.05; done; " + aLate + ") &\n"
                + flagged;
    }


    /**
     * Writes {@code aFlag} once two new worker pumps are blocked in a read (bounded; the flag is
     * written in any case, so a script waiting for it always ends): the JDK closes a dead process's
     * pipe unless its pump is reading at the exit, so the latch replaces a guess at timing.
     */
    private static Thread openOncePumpsRead(Path aFlag)
    {
        Set<Long> old = new HashSet<>();
        threads("run-worker-pump").forEach(t -> old.add(t.threadId()));
        Thread t = new Thread(() ->
        {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            try
            {
                while (System.nanoTime() < deadline
                        && Thread.getAllStackTraces().entrySet().stream()
                                .filter(e -> "run-worker-pump".equals(e.getKey().getName())
                                        && !old.contains(e.getKey().threadId()))
                                .filter(e -> java.util.Arrays.stream(e.getValue())
                                        .anyMatch(f -> f.getMethodName().startsWith("read")
                                                && f.getClassName().contains("InputStream")))
                                .count() < 2)
                {
                    Thread.sleep(10);
                }
                Files.writeString(aFlag, "");
            }
            catch (IOException e)
            {
                throw new java.io.UncheckedIOException(e);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        }, "pumps-latch");
        t.start();
        return t;
    }


    @Test
    void theReportIsReadOnceTheWorkersOutputHasDrained() throws Exception
    {
        // the worker exits before its output is complete (a process it left behind writes after
        // the exit, while the pump reads): the report is read after the pump has drained the
        // stream, not at the exit. The process left behind closes its error stream, so waiting
        // for the error pump does not stand in for waiting for this one.
        Path report = dir.resolve("report.json");
        Files.writeString(report, Json.write(RunReport.stopped("FAIL", "PARSE",
                "judged by the stand-in worker", List.of(), 1, "inline")));
        Path flag = dir.resolve("pumps-reading");
        RunService runs = service(
                scripted(lateAfterExit(flag, "exec 2>&-", "cat '" + report + "'") + "\nexit 0",
                        Duration.ofSeconds(30)));
        Thread latch = openOncePumpsRead(flag);
        RunReport r = run(runs, RemoteRepo.SCENARIO_B_INVALID_TEXT);
        latch.join(10_000);
        assertEquals("PARSE", r.code(), r.detail());
        assertEquals("judged by the stand-in worker", r.detail());
        assertEquals("child", r.worker());
    }


    @Test
    void theWorkersErrorOutputReachesTheServerLog() throws Exception
    {
        // "the server log has its output": the stderr pump is drained before the warning is
        // written, also when the output comes after the exit; the configured tail is kept whole.
        // One write: the JDK closes a dead process's pipe as soon as its pump is between reads.
        String said = "x".repeat(1000) + " the worker said this";
        Path flag = dir.resolve("pumps-reading");
        EditorProperties p = scripted(
                lateAfterExit(flag, "exec 1>&-", "echo '" + said + "' >&2") + "\nexit 2",
                Duration.ofSeconds(30));
        p.getRun().setWorkerLogBytes(2048);
        RunService runs = service(p);
        AtomicReference<RunReport> r = new AtomicReference<>();
        Thread latch = openOncePumpsRead(flag);
        List<String> logged = logged(() -> r.set(run(runs, RemoteRepo.SCENARIO_B_INVALID_TEXT)));
        latch.join(10_000);
        assertEquals("WORKER_FAILED", r.get().code());
        assertTrue(logged.contains("run worker exit 2: " + said + "\n"), logged.toString());
    }


    /**
     * A2-1: a run whose caller is interrupted while the worker runs (a server shutdown) is reported
     * {@code ABORTED INTERRUPTED}, not as a run that exceeded its timeout. The 60 s timeout cannot
     * fire inside the test; any interrupt after the worker started reaches the wait for it.
     */
    @Test
    void anInterruptedRunIsReportedInterruptedNotTimedOut() throws Exception
    {
        RunService runs = service(scripted("exec sleep 30", Duration.ofSeconds(60)));
        Set<Long> before = new HashSet<>();
        ProcessHandle.current().descendants().forEach(h -> before.add(h.pid()));
        AtomicReference<RunReport> report = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<@Nullable ProcessHandle> worker = new AtomicReference<>();
        List<String> logged = logged(() ->
        {
            Thread caller = new Thread(() ->
            {
                try
                {
                    report.set(run(runs, RemoteRepo.SCENARIO_B_INVALID_TEXT));
                }
                catch (IOException | RuntimeException e)
                {
                    failure.set(e);
                }
                interrupted.set(Thread.currentThread().isInterrupted());
            }, "run-caller");
            caller.start();
            try
            {
                await(() ->
                {
                    Optional<ProcessHandle> h = ProcessHandle.current().descendants()
                            .filter(d -> !before.contains(d.pid()) && d.info().commandLine()
                                    .map(c -> c.contains("sleep 30")).orElse(false))
                            .findFirst();
                    h.ifPresent(worker::set);
                    return h.isPresent();
                }, "the worker process");
                caller.interrupt();
                caller.join(30_000);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            assertFalse(caller.isAlive(), "the interrupted run returned");
        });
        assertNull(failure.get());
        RunReport r = report.get();
        assertNotNull(r);
        assertEquals("ABORTED", r.outcome());
        assertEquals("INTERRUPTED", r.code());
        assertTrue(r.detail().contains("interrupted"), r.detail());
        assertFalse(r.detail().contains("exceeded"), r.detail());
        assertTrue(interrupted.get(), "the caller's interrupt is kept");
        assertTrue(logged.stream().anyMatch(l -> l.contains("the run was interrupted")),
                logged.toString());
        assertTrue(logged.stream().noneMatch(l -> l.contains("killed after")), logged.toString());
        ProcessHandle w = worker.get();
        assertNotNull(w);
        w.onExit().get(10, TimeUnit.SECONDS);
        assertFalse(w.isAlive(), "the worker was killed");
    }


    @Test
    void anInterruptedRunKillsItsDaemonWorkerAndKeepsTheInterrupt() throws Exception
    {
        // a worker that never reads the job (bigger than the pipe): the feeder blocks, the pumps
        // wait — on daemon threads, which never keep the server alive. A process it left behind
        // keeps the error stream open a moment past the kill, so a pump is still alive when the
        // interrupted caller joins it.
        RunService runs = service(
                scripted("(exec 1>&-; sleep 2) &\nexec sleep 30", Duration.ofSeconds(60)));
        String big = RemoteRepo.SCENARIO_B_INVALID_TEXT + "# " + "x".repeat(512 * 1024) + "\n";
        Set<Long> before = new HashSet<>();
        ProcessHandle.current().descendants().forEach(h -> before.add(h.pid()));
        AtomicReference<RunReport> report = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread caller = new Thread(() ->
        {
            try
            {
                report.set(run(runs, big));
            }
            catch (IOException | RuntimeException e)
            {
                failure.set(e);
            }
            interrupted.set(Thread.currentThread().isInterrupted());
        }, "run-caller");
        caller.start();
        AtomicReference<@Nullable ProcessHandle> worker = new AtomicReference<>();
        await(() ->
        {
            Optional<ProcessHandle> h = ProcessHandle
                    .current().descendants().filter(d -> !before.contains(d.pid()) && d.info()
                            .commandLine().map(c -> c.contains("sleep 30")).orElse(false))
                    .findFirst();
            h.ifPresent(worker::set);
            return h.isPresent();
        }, "the worker process");
        await(() -> threads("run-worker-pump").size() >= 2, "the two pumps");
        // the feeder is started right after the pumps; bounded briefly, so a feeder that died at
        // once fails here rather than at the long await's deadline
        long feederDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (threads("run-worker-stdin").isEmpty() && System.nanoTime() < feederDeadline)
        {
            Thread.sleep(10);
        }
        assertFalse(threads("run-worker-stdin").isEmpty(), "the feeder writes the job");
        for (Thread t : threads("run-worker-stdin"))
        {
            assertTrue(t.isDaemon(), "the feeder is a daemon");
        }
        for (Thread t : threads("run-worker-pump"))
        {
            assertTrue(t.isDaemon(), "a pump is a daemon");
        }
        caller.interrupt();
        caller.join(30_000);
        assertFalse(caller.isAlive(), "the interrupted run returned");
        assertNull(failure.get());
        assertNotNull(report.get());
        assertEquals("ABORTED", report.get().outcome());
        assertTrue(interrupted.get(), "the caller's interrupt is kept");
        ProcessHandle w = worker.get();
        assertNotNull(w);
        w.onExit().get(10, TimeUnit.SECONDS);
        assertFalse(w.isAlive(), "the worker was killed");
    }


    private static List<Thread> threads(String aName)
    {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> aName.equals(t.getName()) && t.isAlive()).toList();
    }


    private static RunReport done(String aDetail)
    {
        return RunReport.stopped("PASS", "OK", aDetail, List.of(), 0, "inline");
    }

    /** Holds the pool's slot on a thread of its own until {@link #release}. */
    private static final class Holder implements AutoCloseable
    {

        final CountDownLatch held = new CountDownLatch(1);

        final CountDownLatch release = new CountDownLatch(1);

        final Thread thread;

        final AtomicReference<Exception> refused = new AtomicReference<>();

        Holder(RunService.Pool aPool) throws InterruptedException
        {
            thread = new Thread(() ->
            {
                try
                {
                    aPool.withSlot(() ->
                    {
                        held.countDown();
                        try
                        {
                            release.await(30, TimeUnit.SECONDS);
                        }
                        catch (InterruptedException e)
                        {
                            Thread.currentThread().interrupt();
                        }
                        return done("held");
                    });
                }
                catch (IOException | RuntimeException e)
                {
                    refused.set(e);
                }
            }, "slot-holder");
            thread.start();
            await(() -> held.getCount() == 0 || !thread.isAlive(), "the first run's slot");
            assertEquals(0, held.getCount(), "the first run takes the free slot: " + refused.get());
        }


        void release() throws InterruptedException
        {
            release.countDown();
            thread.join(10_000);
        }


        @Override
        public void close() throws InterruptedException
        {
            release();
        }
    }

    @Test
    void aHeldSlotRefusesTheNextRunWithoutAQueueAndIsFreedAfter() throws Exception
    {
        RunService.Pool pool = new RunService.Pool("test", 1, 0, Duration.ofMillis(10),
                Duration.ofSeconds(1));
        try (Holder holder = new Holder(pool))
        {
            EditorException busy = assertThrows(EditorException.class,
                    () -> pool.withSlot(() -> done("second")));
            assertEquals("RUN_BUSY", busy.code());
            holder.release();
            assertEquals("again", pool.withSlot(() -> done("again")).detail(),
                    "the slot is free once the first run ended");
        }
    }


    @Test
    void aQueuedRunIsServedOnceTheSlotFrees() throws Exception
    {
        RunService.Pool pool = new RunService.Pool("test", 1, 1, Duration.ofSeconds(30),
                Duration.ofSeconds(1));
        AtomicReference<RunReport> served = new AtomicReference<>();
        AtomicReference<Exception> failed = new AtomicReference<>();
        try (Holder holder = new Holder(pool))
        {
            Thread queued = new Thread(() ->
            {
                try
                {
                    served.set(pool.withSlot(() -> done("queued")));
                }
                catch (IOException | RuntimeException e)
                {
                    failed.set(e);
                }
            });
            queued.start();
            await(() -> pool.queued() == 1, "the second run in the queue");
            holder.release();
            queued.join(10_000);
        }
        assertNull(failed.get());
        assertNotNull(served.get(), "the queued run got the freed slot");
        assertEquals("queued", served.get().detail());
        assertEquals(0, pool.queued(), "it left the queue");
    }


    @Test
    void aQueuedRunIsRefusedWhenTheWaitRunsOut() throws Exception
    {
        RunService.Pool pool = new RunService.Pool("test", 1, 1, Duration.ofMillis(50),
                Duration.ofSeconds(1));
        AtomicBoolean ran = new AtomicBoolean();
        try (Holder holder = new Holder(pool))
        {
            EditorException busy = assertThrows(EditorException.class, () -> pool.withSlot(() ->
            {
                ran.set(true);
                return done("never");
            }));
            assertEquals("RUN_BUSY", busy.code());
            assertFalse(ran.get(), "no work ran without the slot");
            assertEquals(0, pool.queued(), "it left the queue");
            assertTrue(holder.thread.isAlive(), "the first run still held the slot");
        }
    }


    @Test
    void anInterruptedQueuedRunIsRefusedAndKeepsTheInterrupt() throws Exception
    {
        RunService.Pool pool = new RunService.Pool("test", 1, 1, Duration.ofSeconds(30),
                Duration.ofSeconds(1));
        AtomicBoolean ran = new AtomicBoolean();
        AtomicReference<String> code = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        try (Holder holder = new Holder(pool))
        {
            Thread queued = new Thread(() ->
            {
                try
                {
                    pool.withSlot(() ->
                    {
                        ran.set(true);
                        return done("never");
                    });
                }
                catch (EditorException e)
                {
                    code.set(e.code());
                }
                catch (IOException e)
                {
                    code.set("IO");
                }
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            queued.start();
            await(() -> pool.queued() == 1, "the second run in the queue");
            queued.interrupt();
            queued.join(10_000);
            assertFalse(queued.isAlive());
            assertTrue(holder.thread.isAlive(), "the first run still held the slot");
        }
        assertEquals("RUN_BUSY", code.get());
        assertFalse(ran.get(), "no work ran without the slot");
        assertTrue(interrupted.get(), "the interrupt is kept");
    }

}
