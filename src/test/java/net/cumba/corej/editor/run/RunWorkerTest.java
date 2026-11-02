package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The worker in process (PLAN-test-seams-flb TS-12a): its body {@link RunWorker#run} over a job on
 * a stream — the report and exit 0, a job that cannot be read and exit 2 — and its own watchdog
 * (security review L5) with an injected halt and clock: it halts a worker whose parent is gone, or
 * that outlived its limit, says why on stderr, and leaves a healthy one alone.
 */
class RunWorkerTest
{

    /** Comfortably above the watchdog's half-second period, even under a loaded machine. */
    private static final long HALT_BOUND_SECONDS = 10;

    private static final long MILLIS = 1_000_000;

    /**
     * {@link RunWorker#run} starts a watchdog of its own (never halting here: no limit, and the
     * parent of this JVM is alive) whose thread the test cannot reach — end every one (review L-c).
     */
    @AfterEach
    void endTheWatchdogs() throws InterruptedException
    {
        for (Thread t : Thread.getAllStackTraces().keySet())
        {
            if (RunWorker.WATCHDOG_THREAD.equals(t.getName()))
            {
                t.interrupt();
                t.join(TimeUnit.SECONDS.toMillis(HALT_BOUND_SECONDS));
            }
        }
    }


    @Test
    void theWatchdogHaltsAnOrphanedOrOverdueWorkerOnly() throws IOException, InterruptedException
    {
        ProcessHandle alive = ProcessHandle.current();
        assertEquals(0, RunWorker.verdict(alive, 1_000, 5_000), "alive, in time");
        assertEquals(0, RunWorker.verdict(alive, 1_000_000, 0), "no limit");
        assertEquals(0, RunWorker.verdict(null, 1_000, 5_000), "parent unknown: never orphaned");
        assertEquals(0, RunWorker.verdict(alive, 5_000, 5_000),
                "exactly at its limit a worker has not outlived it");
        assertEquals(RunWorker.EXIT_OVERDUE, RunWorker.verdict(alive, 5_001, 5_000));
        assertEquals(RunWorker.EXIT_ORPHANED, RunWorker.verdict(finishedProcess(), 1_000, 5_000),
                "the server that started it is gone");
    }


    @Test
    @SuppressWarnings("PMD.CloseResource") // System.out is the JVM's, never closed
    void aJobOnStdinGivesItsReportOnTheOriginalStdoutAndExitsZero(@TempDir Path aRoot)
        throws IOException
    {
        RunJob job = RunExecutorTest.job(aRoot, RemoteRepo.CHECK_B_TEXT,
                RemoteRepo.SCENARIO_B_INVALID_TEXT, TestStore.file().toString());
        ByteArrayOutputStream report = new ByteArrayOutputStream();
        BlockingQueue<Integer> halts = new LinkedBlockingQueue<>();
        PrintStream stdout = System.out;
        int code;
        PrintStream during;
        String written;
        // buffered: the report reaches the stream only through the worker's flush, so it is read
        // before the close, which would flush it too
        try (PrintStream out = new PrintStream(new BufferedOutputStream(report, 1 << 20), false,
                StandardCharsets.UTF_8))
        {
            code = RunWorker.run(stdin(Json.write(job)), out, halts::add, System::nanoTime);
            during = System.out;
            written = report.toString(StandardCharsets.UTF_8);
        }
        finally
        {
            System.setOut(stdout);
        }
        assertEquals(0, code);
        assertSame(System.err, during, "whatever the engine prints goes to stderr");
        RunReport r = Json.read(written, RunReport.class);
        assertEquals("PASS", r.outcome(), r.detail());
        assertEquals("OK", r.code());
        assertEquals(1, r.findings().size());
        assertEquals("01-001", r.findings().get(0).usubjid());
        assertNull(halts.peek(), "a healthy worker is never halted");
    }


    @Test
    void aJobThatIsNoJobFailsWithExitTwoAndNoReport() throws InterruptedException
    {
        ByteArrayOutputStream report = new ByteArrayOutputStream();
        Captured c = captureStderr(() -> RunWorker.run(stdin("this is not a run job"),
                new PrintStream(report, true, StandardCharsets.UTF_8), code ->
                {
                }, System::nanoTime));
        assertEquals(RunWorker.EXIT_FAILED, c.code());
        assertTrue(c.stderr().startsWith("run worker failed: "), c.stderr());
        assertEquals(0, report.size(), "nothing but a report goes to stdout");
    }


    @Test
    void aJobThatCannotBeReadFailsWithExitTwoAndNoReport() throws InterruptedException
    {
        ByteArrayOutputStream report = new ByteArrayOutputStream();
        Captured c = captureStderr(() -> RunWorker.run(new BrokenStdin(),
                new PrintStream(report, true, StandardCharsets.UTF_8), code ->
                {
                }, System::nanoTime));
        assertEquals(RunWorker.EXIT_FAILED, c.code());
        assertEquals("run worker failed: java.io.IOException: stdin is gone", c.stderr().strip());
        assertEquals(0, report.size(), "nothing but a report goes to stdout");
    }


    @Test
    void theWatchdogHaltsAWorkerThatOutlivedItsLimit() throws InterruptedException
    {
        AtomicLong now = new AtomicLong(7 * MILLIS);
        BlockingQueue<Integer> halts = new LinkedBlockingQueue<>();
        Captured c = captureStderr(() ->
        {
            Thread watchdog = RunWorker.startWatchdog(ProcessHandle.current(), 1_000, halts::add,
                    now::get);
            assertTrue(watchdog.isDaemon(), "the watchdog never keeps the worker alive");
            assertEquals(RunWorker.WATCHDOG_THREAD, watchdog.getName());
            now.addAndGet(1_001 * MILLIS);
            Integer code = halts.poll(HALT_BOUND_SECONDS, TimeUnit.SECONDS);
            watchdog.join(TimeUnit.SECONDS.toMillis(HALT_BOUND_SECONDS));
            assertFalse(watchdog.isAlive(), "an injected halt that returns ends the watchdog");
            return code == null ? -1 : code;
        });
        assertEquals(RunWorker.EXIT_OVERDUE, c.code());
        assertEquals("run worker halted by its watchdog: it outlived its timeout",
                c.stderr().strip());
        assertNull(halts.peek(), "halted once");
    }


    /**
     * The limit counts from the watchdog's start, not from the clock's origin (review of B7,
     * MEDIUM-1): with a start far from zero (7 000 ms against a 1 000 ms limit) a worker 999 ms in
     * is left alone over three periods, and one past the limit is halted exactly once. A watchdog
     * that added the start instead of subtracting it, or scaled nanoseconds the wrong way, would
     * halt at once.
     */
    @Test
    void theWatchdogMeasuresTheLimitFromItsOwnStart() throws InterruptedException
    {
        AtomicLong now = new AtomicLong(7_000 * MILLIS);
        BlockingQueue<Integer> halts = new LinkedBlockingQueue<>();
        Captured c = captureStderr(() ->
        {
            Thread watchdog = RunWorker.startWatchdog(ProcessHandle.current(), 1_000, halts::add,
                    now::get);
            now.addAndGet(999 * MILLIS);
            // three periods: a watchdog that miscounted the start would have halted by now
            assertNull(halts.poll(1_500, TimeUnit.MILLISECONDS), "999 ms of 1 000: not overdue");
            assertTrue(watchdog.isAlive(), "a worker within its limit keeps its watchdog");
            now.addAndGet(2 * MILLIS);
            Integer code = halts.poll(HALT_BOUND_SECONDS, TimeUnit.SECONDS);
            watchdog.join(TimeUnit.SECONDS.toMillis(HALT_BOUND_SECONDS));
            assertFalse(watchdog.isAlive(), "an injected halt that returns ends the watchdog");
            return code == null ? -1 : code;
        });
        assertEquals(RunWorker.EXIT_OVERDUE, c.code());
        assertEquals("run worker halted by its watchdog: it outlived its timeout",
                c.stderr().strip());
        assertNull(halts.peek(), "halted once");
    }


    @Test
    void theWatchdogHaltsAWorkerWhoseServerIsGone() throws IOException, InterruptedException
    {
        ProcessHandle gone = finishedProcess();
        BlockingQueue<Integer> halts = new LinkedBlockingQueue<>();
        Captured c = captureStderr(() ->
        {
            RunWorker.startWatchdog(gone, 0, halts::add, System::nanoTime);
            Integer code = halts.poll(HALT_BOUND_SECONDS, TimeUnit.SECONDS);
            return code == null ? -1 : code;
        });
        assertEquals(RunWorker.EXIT_ORPHANED, c.code());
        assertEquals("run worker halted by its watchdog: the server that started it is gone",
                c.stderr().strip());
    }


    @Test
    void theWatchdogLeavesAHealthyWorkerAloneAndEndsWhenInterrupted() throws InterruptedException
    {
        AtomicLong now = new AtomicLong();
        BlockingQueue<Integer> halts = new LinkedBlockingQueue<>();
        Thread watchdog = RunWorker.startWatchdog(ProcessHandle.current(), 0, halts::add, now::get);
        now.set(Long.MAX_VALUE / 2); // no limit: however long it runs
        // three periods: a watchdog that halted a healthy worker would have done so by now
        assertNull(halts.poll(1_500, TimeUnit.MILLISECONDS), "no limit, the parent is alive");
        assertTrue(watchdog.isAlive());
        watchdog.interrupt();
        watchdog.join(TimeUnit.SECONDS.toMillis(HALT_BOUND_SECONDS));
        assertFalse(watchdog.isAlive(), "an interrupted watchdog ends");
        assertNull(halts.peek());
    }


    private static InputStream stdin(String aText)
    {
        return new ByteArrayInputStream(aText.getBytes(StandardCharsets.UTF_8));
    }


    private static ProcessHandle finishedProcess() throws IOException, InterruptedException
    {
        Process finished = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version")
                        .redirectErrorStream(true).start();
        finished.getInputStream().readAllBytes();
        finished.waitFor(60, TimeUnit.SECONDS);
        ProcessHandle gone = finished.toHandle();
        assertFalse(gone.isAlive());
        return gone;
    }

    /** A stdin whose every read fails. */
    private static final class BrokenStdin extends InputStream
    {

        @Override
        public int read() throws IOException
        {
            throw new IOException("stdin is gone");
        }


        @Override
        public int read(byte[] aBuffer, int aOffset, int aLength) throws IOException
        {
            throw new IOException("stdin is gone");
        }
    }


    /** What ran with stderr captured: its result and what it printed there. */
    private record Captured(int code, String stderr)
    {
    }


    @FunctionalInterface
    private interface Body
    {

        int run() throws InterruptedException;
    }

    /**
     * Runs {@code aBody} with {@code System.err} captured; restores {@code System.err} and
     * {@code System.out} (which {@link RunWorker#run} routes to stderr) afterwards.
     */
    @SuppressWarnings("PMD.CloseResource") // System.out / System.err are the JVM's, never closed
    private static Captured captureStderr(Body aBody) throws InterruptedException
    {
        PrintStream stdout = System.out;
        PrintStream stderr = System.err;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int code;
        try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8))
        {
            try
            {
                System.setErr(capture);
                code = aBody.run();
            }
            finally
            {
                // restored before the capture closes: nothing may print into a closed stream
                System.setErr(stderr);
                System.setOut(stdout);
            }
        }
        return new Captured(code, bytes.toString(StandardCharsets.UTF_8));
    }
}
