package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.cumba.corej.authoring.RuleFamily;
import net.cumba.corej.authoring.RuleIdMapPackaging;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.engine.EngineStore;
import net.cumba.corej.editor.engine.PackageStandards;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.testing.MapSource;
import net.cumba.corej.editor.testing.PackageFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The package export as a job of the run pool (PLAN-feature-rule-editor-packaging PK-C3): its input
 * exported into {@code .runs/<uuid>/}, a child worker JVM through a slot of the caller's pool, the
 * zip handed to the caller while it exists, then the scratch deleted — also when the pool is full
 * ({@code 503 RUN_BUSY}) and when the worker stops (an aborted report).
 */
class RunServiceExportTest
{

    private static final JsonMapper JSON = JsonMapper.builder().build();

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


    private EditorProperties properties(Duration aTimeout)
    {
        EditorProperties p = RunServiceTest.properties(dir.resolve("ws"), aTimeout, 1, 0, 0);
        p.getRun().setMaxHeap("512m");
        return p;
    }


    private static List<ExportJob.PackageRef> all()
    {
        JsonNode manifest = JSON
                .readTree(new String(PackageFixtures.tree("expected-full").get("packages.json"),
                        StandardCharsets.UTF_8));
        List<ExportJob.PackageRef> out = new ArrayList<>();
        for (JsonNode p : manifest.path("packages"))
        {
            out.add(new ExportJob.PackageRef(p.path("family").asString(),
                    p.path("standard").asString(), p.path("version").asString()));
        }
        return out;
    }


    private static long scratchEntries(RunService aRuns) throws IOException
    {
        return RunServiceTest.entries(aRuns.runsRoot());
    }


    @Test
    void theWorkerExportsTheViewAndTheScratchIsGoneAfter() throws IOException
    {
        RunService runs = service(properties(Duration.ofSeconds(60)));
        RunService.PreparedExport prepared = runs
                .prepareExport(new MapSource(PackageFixtures.fixture()), all(), false, null);
        Path input = Path.of(prepared.job().inputRoot());
        assertTrue(Files.isRegularFile(input.resolve(PackageFixtures.STANDARDS)));
        assertTrue(Files.isRegularFile(input.resolve(PackageFixtures.CHECK_0014)));
        assertFalse(Files.exists(input.resolve("rules-src/source-documents.yaml")),
                "only what the packaging reads is exported");
        AtomicReference<byte[]> zip = new AtomicReference<>();
        ExportReport report;
        try (RunService.Ticket ticket = runs.admit(RunService.userRunner(1), false);
                RunService.Slot slot = runs.reserve(ticket))
        {
            report = runs.export(prepared, slot, (r, z) ->
            {
                zip.set(z == null ? null : Files.readAllBytes(z));
                return r;
            });
        }
        assertTrue(report.valid(), report.toString());
        Map<String, byte[]> files = PackageFixtures.unzip(zip.get());
        Map<String, byte[]> golden = PackageFixtures.tree("expected-release");
        assertEquals(golden.keySet(), files.keySet());
        golden.forEach((f, b) -> assertArrayEquals(b, files.get(f), f));
        assertEquals(0, scratchEntries(runs), "the scratch is deleted");
    }


    /**
     * Lane-2 review M1 (a): the slot is reserved BEFORE the input is prepared, so a full pool is
     * {@code 503 RUN_BUSY} with no scratch ever made; a reserved slot is held until the worker
     * ended and released before the sink answers; a slot closed twice is released once.
     */
    @Test
    void aFullPoolIsRunBusyBeforeAnythingIsPrepared() throws Exception
    {
        RunService runs = service(properties(Duration.ofSeconds(60)));
        for (boolean anonymous : new boolean[]
        {
                false, true
        })
        {
            try (Holder holder = new Holder(runs.pool(anonymous));
                    RunService.Ticket ticket = runs
                            .admit(anonymous ? RunService.clientRunner("an-anonymous-client")
                                    : RunService.userRunner(2), anonymous))
            {
                EditorException busy = assertThrows(EditorException.class,
                        () -> runs.reserve(ticket));
                assertEquals("RUN_BUSY", busy.code());
                assertEquals(503, busy.status().value());
                assertTrue(holder.holding(), "the slot was held all along");
            }
            assertEquals(0, scratchEntries(runs), "a refused export leaves no scratch");
        }

        try (RunService.Ticket ticket = runs.admit(RunService.userRunner(4), false);
                RunService.Slot slot = runs.reserve(ticket))
        {
            RunService.PreparedExport prepared = runs
                    .prepareExport(new MapSource(PackageFixtures.fixture()), all(), false, null);
            Boolean freeInTheSink = runs.export(prepared, slot,
                    (r, z) -> runs.pool(false).takeAll() == 1);
            assertTrue(freeInTheSink, "the slot is released before the sink answers");
            runs.pool(false).giveBack(1);
            slot.close();
            assertEquals(1, runs.pool(false).takeAll(), "a second close releases nothing");
            runs.pool(false).giveBack(1);
        }
    }


    /**
     * Owner 2026-12-04 (Q43, recommendation (a)): an anonymous export's worker is bounded by
     * {@code editor.run.anonymous-export-timeout}, not by the anonymous run timeout — a
     * whole-corpus export measured 21–23 s against the 20 s of a run. An anonymous run keeps its
     * own timeout and a signed-in author's export keeps {@code editor.run.timeout}.
     */
    @Test
    void anAnonymousExportHasATimeoutOfItsOwn() throws IOException
    {
        EditorProperties p = properties(Duration.ofSeconds(45));
        p.getRun().setAnonymousTimeout(Duration.ofSeconds(20));
        p.getRun().setAnonymousExportTimeout(Duration.ofSeconds(90));
        RunService runs = service(p);
        try (RunService.Ticket ticket = runs.admit(RunService.clientRunner("a-client"), true);
                RunService.Slot slot = runs.reserve(ticket))
        {
            assertEquals(Duration.ofSeconds(90), slot.timeout(), "the anonymous export's own");
        }
        try (RunService.Ticket ticket = runs.admit(RunService.userRunner(7), false);
                RunService.Slot slot = runs.reserve(ticket))
        {
            assertEquals(Duration.ofSeconds(45), slot.timeout(), "a signed-in export: the run's");
        }
        assertEquals(Duration.ofSeconds(20), runs.pool(true).timeout,
                "an anonymous run keeps the anonymous timeout");
        assertEquals(1, runs.pool(true).takeAll(), "the anonymous slot was released");
        runs.pool(true).giveBack(1);
    }


    /**
     * The default anonymous export timeout is the signed-in run timeout's 60 s (owner 2026-12-04:
     * headroom over the measured 21–23 s of a whole-corpus export), in the properties and in the
     * shipped {@code application.yaml}.
     */
    @Test
    void theAnonymousExportTimeoutDefaultsToSixtySeconds() throws IOException
    {
        assertEquals(Duration.ofSeconds(60),
                new EditorProperties.Run().getAnonymousExportTimeout());
        try (java.io.InputStream in = RunService.class.getResourceAsStream("/application.yaml"))
        {
            assertNotNull(in);
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(yaml.contains("\n    anonymous-export-timeout: PT60S\n"),
                    "application.yaml");
        }
    }


    /**
     * Lane-2 review M1 (b): only the selected packages' family directories are copied (the
     * registers, the standards and the licence always) — and a file of an unselected directory
     * travels too when its NAME is of a selected family, when the view's index knows it under an id
     * of a selected family (confirmation look on the lane-2 fold, MEDIUM: an id edited without
     * moving the file), or when the index does not know it, so the worker can refuse it rather than
     * the copy silently dropping a member. Without an index every family directory travels.
     */
    @Test
    void onlyTheSelectedFamiliesAreCopied() throws IOException
    {
        RunService runs = service(properties(Duration.ofSeconds(60)));
        Map<String, String> files = PackageFixtures.fixture();
        String misplaced = "rules-src/checks/DRAFT/COREJ-SDTM-0950.yaml";
        files.put(misplaced, "Core:\n  Id: COREJ-SDTM-0950\n");
        String unrelated = "rules-src/checks/DRAFT/DRAFT-0950.yaml";
        files.put(unrelated, "Core:\n  Id: DRAFT-0950\n");
        String renamedId = "rules-src/checks/DRAFT/DRAFT-0951.yaml";
        files.put(renamedId, "Core:\n  Id: COREJ-SDTM-0951\n");
        String renamedDocs = "rules-src/docs/CDISC/CDISC-CG0027.yaml";
        String unknown = "rules-src/checks/DRAFT/nested/DRAFT-0952.yaml";
        files.put(unknown, "Core:\n  Id: DRAFT-0952\n");
        String unreadable = "rules-src/checks/DRAFT/DRAFT-0953.yaml";
        files.put(unreadable, "Core: [\n");
        // the index's view: every direct file of a family directory under the family of the id it
        // names — the renamed ones under COREJ, the unreadable one under none, the nested one
        // absent
        Map<String, String> idFamilies = new HashMap<>();
        for (String path : files.keySet())
        {
            String[] parts = path.split("/", -1);
            if (parts.length == 4 && path.startsWith("rules-src/"))
            {
                idFamilies.put(path, RuleFamily.of(parts[3].replace(".yaml", "")));
            }
        }
        idFamilies.put(renamedId, "COREJ");
        idFamilies.put(renamedDocs, "COREJ");
        idFamilies.put(unreadable, "");
        assertFalse(idFamilies.containsKey(unknown));
        List<ExportJob.PackageRef> corej = all().stream().filter(p -> "COREJ".equals(p.family()))
                .toList();
        RunService.PreparedExport prepared = runs.prepareExport(new MapSource(files), corej, false,
                idFamilies);
        try
        {
            Path input = Path.of(prepared.job().inputRoot());
            assertTrue(Files.isRegularFile(input.resolve(PackageFixtures.CHECK_0014)));
            assertTrue(Files.isRegularFile(input.resolve(PackageFixtures.DOCS_0014)));
            assertTrue(Files.isRegularFile(input.resolve(PackageFixtures.STANDARDS)));
            assertTrue(Files.isRegularFile(input.resolve(ExportExecutor.LICENSE)));
            assertTrue(Files.isRegularFile(input.resolve(RuleIdMapPackaging.REGISTER_FILE)));
            assertFalse(Files.exists(input.resolve("rules-src/checks/CDISC")),
                    "an unselected family is not copied");
            try (Stream<Path> docs = Files.list(input.resolve("rules-src/docs/CDISC")))
            {
                assertEquals(List.of(input.resolve(renamedDocs)), docs.toList(),
                        "of an unselected family's docs only the one naming a selected id");
            }
            assertTrue(Files.isRegularFile(input.resolve(misplaced)),
                    "a file named into a selected family travels from any directory");
            assertTrue(Files.isRegularFile(input.resolve(renamedId)),
                    "a check whose id the index places in a selected family travels");
            assertTrue(Files.isRegularFile(input.resolve(renamedDocs)),
                    "a docs sidecar whose id the index places in a selected family travels");
            assertTrue(Files.isRegularFile(input.resolve(unknown)),
                    "a file the index does not know travels rather than a guess");
            assertFalse(Files.exists(input.resolve(unrelated)));
            assertFalse(Files.exists(input.resolve(unreadable)),
                    "a file the index knows under no id stays (the worker skips it there too)");
            assertFalse(Files.exists(input.resolve("rules-src/checks/CDISC/CDISC-CG0027.yaml")),
                    "the renamed sidecar's check stays: the index places it in CDISC");
        }
        finally
        {
            RunService.deleteTree(prepared.scratch());
        }

        RunService.PreparedExport all = runs.prepareExport(new MapSource(files), corej, false,
                null);
        try
        {
            Path input = Path.of(all.job().inputRoot());
            for (String path : files.keySet())
            {
                if (path.startsWith("rules-src/checks/") || path.startsWith("rules-src/docs/"))
                {
                    assertTrue(Files.isRegularFile(input.resolve(path)),
                            path + ": without an index every family directory travels");
                }
            }
        }
        finally
        {
            RunService.deleteTree(all.scratch());
        }
    }


    /**
     * Lane-2 review L3: a scratch tree a crash left under {@code .runs/} is deleted at start-up.
     */
    @Test
    void aScratchTreeLeftByACrashIsDeletedAtStartUp() throws IOException
    {
        EditorProperties p = properties(Duration.ofSeconds(60));
        Path stale = dir.resolve("ws").resolve(RunService.RUNS_DIR).resolve("left-by-a-crash");
        Files.createDirectories(stale.resolve("input/rules-src/checks/CDISC"));
        Files.writeString(stale.resolve("input/rules-src/checks/CDISC/CDISC-AD0001.yaml"), "x");
        Files.writeString(stale.getParent().resolve("a-stray-file"), "x");
        RunService runs = service(p);
        assertTrue(Files.isDirectory(runs.runsRoot()));
        assertEquals(0, scratchEntries(runs), "the start-up leaves .runs empty");
    }


    @Test
    void aStoppedWorkerIsAnAbortedExport() throws Exception
    {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "POSIX shell needed");
        Path script = dir.resolve("worker.sh");
        Files.writeString(script, "#!/bin/sh\ncat > /dev/null\nexit 7\n", StandardCharsets.UTF_8);
        assertTrue(script.toFile().setExecutable(true));
        EditorProperties p = properties(Duration.ofSeconds(30));
        p.getRun().setJavaCommand(script.toString());
        RunService runs = service(p);
        ExportReport failed = exportWith(runs);
        assertEquals(ExportReport.ABORTED, failed.status());
        assertEquals("WORKER_FAILED", failed.code());
        assertTrue(failed.detail().contains("exit code 7"), failed.detail());

        Files.writeString(script, "#!/bin/sh\nexec sleep 30\n", StandardCharsets.UTF_8);
        EditorProperties slow = properties(Duration.ofMillis(1500));
        slow.getRun().setJavaCommand(script.toString());
        ExportReport timedOut = exportWith(service(slow));
        assertEquals("TIMEOUT", timedOut.code());
        assertFalse(timedOut.valid());
        assertEquals(0, scratchEntries(runs));
    }


    private static ExportReport exportWith(RunService aRuns) throws IOException
    {
        RunService.PreparedExport prepared = aRuns
                .prepareExport(new MapSource(PackageFixtures.fixture()), all(), false, null);
        try (RunService.Ticket ticket = aRuns.admit(RunService.userRunner(3), false);
                RunService.Slot slot = aRuns.reserve(ticket))
        {
            return aRuns.export(prepared, slot, (r, z) ->
            {
                assertNull(z, "no zip without a valid report");
                return r;
            });
        }
    }

    /** Holds a pool's slot on a thread of its own until closed. */
    private static final class Holder implements AutoCloseable
    {

        private final CountDownLatch held = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final Thread thread;

        private final AtomicReference<Exception> refused = new AtomicReference<>();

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
                            // bounded: the test releases it, or 30 s pass
                            return release.await(30, TimeUnit.SECONDS);
                        }
                        catch (InterruptedException e)
                        {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    });
                }
                catch (IOException | RuntimeException e)
                {
                    // the holder's own refusal leaves held at 1: the constructor's assertion says
                    // so
                    refused.set(e);
                }
            }, "export-slot-holder");
            thread.start();
            assertTrue(held.await(30, TimeUnit.SECONDS),
                    () -> "the holder takes the free slot: " + refused.get());
        }


        /** Whether the holder still holds its slot. */
        boolean holding()
        {
            return thread.isAlive() && release.getCount() == 1;
        }


        @Override
        public void close() throws InterruptedException
        {
            release.countDown();
            thread.join(10_000);
        }
    }
}
