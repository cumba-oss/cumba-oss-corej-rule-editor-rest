package net.cumba.corej.editor.run;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import net.cumba.corej.editor.engine.Json;
import org.jspecify.annotations.Nullable;

/**
 * The run worker's entry point: one {@link RunJob} as JSON on stdin, one {@link RunReport} as JSON
 * on stdout, then exit — a fresh JVM per run (PLAN-rule-editor §5.8.5, review H5), so a
 * catastrophic regex or an exhausting join is killed with the process and never reaches the API
 * JVM's heap. The parent passes {@code -Xmx} and enforces the wall-clock timeout. With the argument
 * {@value #EXPORT} the job is a package export instead (PLAN-feature-rule-editor-packaging PK-C3):
 * an {@link ExportJob} in, an {@link ExportReport} out ({@link ExportExecutor}; the zip is a file
 * of the job's output directory).
 *
 * <p>
 * A watchdog of its own (security review L5) halts the worker when the parent that started it is
 * gone — a killed or crashed API JVM must not leave workers behind — or when it outlives the
 * parent's timeout by a margin ({@link #WATCHDOG_PROPERTY}, in milliseconds), should the parent's
 * kill not have happened.
 * </p>
 *
 * <p>
 * Exit codes: 0 with a report; 2 when the job could not be read or the executor threw (the message
 * on stderr, which the parent keeps bounded); 3 out of memory
 * ({@code -XX:+ExitOnOutOfMemoryError}); 4 the parent is gone; 5 overdue. Nothing but the report
 * goes to stdout: the engine logs through {@code System.Logger} → stderr.
 * </p>
 */
public final class RunWorker
{

    static final int EXIT_FAILED = 2;

    /** The argument that makes the job a package export. */
    static final String EXPORT = "export";

    static final int EXIT_ORPHANED = 4;

    static final int EXIT_OVERDUE = 5;

    /** The system property carrying the watchdog's limit in milliseconds (absent: no limit). */
    static final String WATCHDOG_PROPERTY = "cumba.editor.worker.watchdog-ms";

    /** The watchdog thread's name. */
    static final String WATCHDOG_THREAD = "run-worker-watchdog";

    private static final long WATCHDOG_PERIOD_MS = 500;

    private RunWorker()
    {
    }


    /**
     * Runs one job through {@link #run} on the JVM's own streams, halt and clock, then exits the
     * JVM with its code: 0 with a report, 2 when the job could not be read or the executor threw.
     * The first argument {@value #EXPORT} makes the job a package export; any other argument is
     * ignored.
     */
    public static void main(String[] aArgs)
    {
        boolean export = aArgs.length > 0 && EXPORT.equals(aArgs[0]);
        System.exit(
                run(export, System.in, System.out, Runtime.getRuntime()::halt, System::nanoTime));
    }


    /** {@link #run(boolean, InputStream, PrintStream, IntConsumer, LongSupplier)} of a run job. */
    static int run(InputStream aIn, PrintStream aOut, IntConsumer aHalt, LongSupplier aNanoClock)
    {
        return run(false, aIn, aOut, aHalt, aNanoClock);
    }


    /**
     * The worker's body (visible for tests, PLAN-test-seams-flb TS-12a: {@link #main} can only be
     * reached in a child JVM, so its rows were never covered in process): starts the watchdog,
     * reads the {@link RunJob} JSON from {@code aIn}, executes it and writes the {@link RunReport}
     * JSON to {@code aOut} — or, for {@code anExport}, the {@link ExportJob} and its
     * {@link ExportReport}. Everything else printed meanwhile goes to stderr: {@code System.out} is
     * routed to {@code System.err} for the rest of the JVM's life, exactly as {@link #main} did
     * before the seam — a caller other than {@code main} restores it.
     *
     * @param anExport
     *            whether the job is a package export
     * @param aIn
     *            the job
     * @param aOut
     *            where the report goes (the original stdout)
     * @param aHalt
     *            what the watchdog calls with its exit code ({@code Runtime.getRuntime()::halt})
     * @param aNanoClock
     *            the watchdog's monotonic clock in nanoseconds ({@code System::nanoTime})
     * @return 0 with a report, {@link #EXIT_FAILED} when the job could not be read or the executor
     *         threw (the message on stderr)
     */
    static int run(boolean anExport, InputStream aIn, PrintStream aOut, IntConsumer aHalt,
            LongSupplier aNanoClock)
    {
        startWatchdog(ProcessHandle.current().parent().orElse(null),
                Long.getLong(WATCHDOG_PROPERTY, 0L), aHalt, aNanoClock);
        // Anything the engine prints must not corrupt the report: route stdout to stderr for the
        // rest of the JVM's life and write the report through the original stream.
        System.setOut(System.err);
        try
        {
            String job = new String(aIn.readAllBytes(), StandardCharsets.UTF_8);
            Object report = anExport ? ExportExecutor.execute(Json.read(job, ExportJob.class))
                    : RunExecutor.execute(Json.read(job, RunJob.class));
            aOut.print(Json.write(report));
            aOut.flush();
            return 0;
        }
        catch (IOException | RuntimeException e)
        {
            System.err.println("run worker failed: " + e);
            return EXIT_FAILED;
        }
    }


    /**
     * Starts the daemon that halts this JVM when it is orphaned or overdue: every half second it
     * asks {@link #verdict} and, on a non-zero code, says why on stderr and calls {@code aHalt}
     * with the code. Visible for tests (TS-12a): the halt and the clock are injected, and the
     * thread is returned; an injected halt that returns ends the watchdog
     * ({@code Runtime.getRuntime()::halt} never returns).
     *
     * @param aParent
     *            the process that started this worker ({@code null}: unknown, never orphaned)
     * @param aLimitMillis
     *            the limit; 0 or less is none
     * @param aHalt
     *            called with the exit code
     * @param aNanoClock
     *            a monotonic clock in nanoseconds
     * @return the started watchdog thread, a daemon named {@code run-worker-watchdog}
     */
    static Thread startWatchdog(@Nullable ProcessHandle aParent, long aLimitMillis,
            IntConsumer aHalt, LongSupplier aNanoClock)
    {
        long t0 = aNanoClock.getAsLong();
        Thread t = new Thread(() ->
        {
            while (true)
            {
                try
                {
                    Thread.sleep(WATCHDOG_PERIOD_MS);
                }
                catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                    return;
                }
                int code = verdict(aParent, (aNanoClock.getAsLong() - t0) / 1_000_000,
                        aLimitMillis);
                if (code != 0)
                {
                    System.err.println("run worker halted by its watchdog: "
                            + (code == EXIT_ORPHANED ? "the server that started it is gone"
                                    : "it outlived its timeout"));
                    aHalt.accept(code);
                    return;
                }
            }
        }, WATCHDOG_THREAD);
        t.setDaemon(true);
        t.start();
        return t;
    }


    /**
     * The watchdog's decision.
     *
     * @param aParent
     *            the process that started this worker ({@code null}: unknown, never orphaned)
     * @param aElapsedMillis
     *            how long the worker runs
     * @param aLimitMillis
     *            the limit; 0 or less is none
     * @return 0 to carry on, else the exit code to halt with
     */
    static int verdict(@Nullable ProcessHandle aParent, long aElapsedMillis, long aLimitMillis)
    {
        if (aParent != null && !aParent.isAlive())
        {
            return EXIT_ORPHANED;
        }
        if (aLimitMillis > 0 && aElapsedMillis > aLimitMillis)
        {
            return EXIT_OVERDUE;
        }
        return 0;
    }
}
