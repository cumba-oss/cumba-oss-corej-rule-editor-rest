package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import net.cumba.corej.authoring.AuthoredRuleAssembler;
import net.cumba.corej.authoring.RuleDiagnostic;
import net.cumba.corej.core.exec.RuleExecutionResult;
import net.cumba.corej.core.exec.Violation;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.engine.Analysis;
import net.cumba.corej.editor.engine.CdtService;
import net.cumba.corej.editor.engine.CorpusText;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestStore;
import net.cumba.corej.ruletest.cdt.ruletest.RuleTestCdt;
import net.cumba.corej.ruletest.cdt.ruletest.RuleTestScenario;
import net.cumba.corej.ruletest.cdt.ruletest.SidecarResolver;
import net.cumba.datatable.report.Severity;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * The executor in-process: the engine's verdict on the fixture scenarios, the findings, the v2
 * report, the proposed expectations, and the refusals — a rule that does not load, a parked rule,
 * and the sidecar confinement the engine enforces ({@code ../}, absolute, symlink; §5.8.6).
 */
class RunExecutorTest
{

    static final List<RunJob.StandardRefJson> STANDARDS = List
            .of(new RunJob.StandardRefJson(TestStore.IG_KEY, "primary"));

    /**
     * J-a fold 3: a job without a packaging root — or one whose root holds no
     * {@code package-standards.json} — answers no companion for any pair, never {@code null} (the
     * R10 "no companion" path). The companions a prepared run answers are pinned through the run
     * service over a branch file: {@code RunServiceTest
     * .theCompanionsAreTheBranchPackagingsForEveryStandardAndVersion}.
     */
    @Test
    void aJobWithoutPackagingAnswersNoCompanion(@TempDir Path aRoot) throws IOException
    {
        RunJob bare = job(aRoot, RemoteRepo.CHECK_B_TEXT, RemoteRepo.SCENARIO_B_INVALID_TEXT, null);
        assertEquals(List.of(), RunExecutor.companionsOf(bare).companionKeys("adamig", "1-3"));
        RunJob empty = new RunJob(RemoteRepo.CHECK_B_TEXT, null, STANDARDS, "", "s.cdt",
                aRoot.toString(), null, null, "test-engine", "CDISC", Map.of(), aRoot.toString());
        assertEquals(List.of(), RunExecutor.companionsOf(empty).companionKeys("adamig", "1-3"),
                "a root without the file declares nothing");
    }


    /** A suites tree with the rule's directory, like the exported scratch of a run. */
    static Path suites(Path aRoot) throws IOException
    {
        return Files.createDirectories(
                aRoot.resolve(CorpusLayout.scenarioDir("CDISC", RemoteRepo.RULE_B)));
    }


    static RunJob job(Path aRoot, String aCheck, String aCdt, @Nullable String aStore)
        throws IOException
    {
        return job(aRoot, aCheck, aCdt, aStore, Map.of());
    }


    /**
     * {@link #job} with the server-derived {@code #reported-absent} package coverage: per package,
     * the datasets an unscoped presence rule of it reports, each sent as the packaged node of such
     * a rule ({@link #reporting}).
     */
    static RunJob job(Path aRoot, String aCheck, String aCdt, @Nullable String aStore,
            Map<String, List<String>> aPackageReported)
        throws IOException
    {
        Path dir = suites(aRoot);
        Path file = dir.resolve("buffer.cdt");
        Files.writeString(file, aCdt);
        return new RunJob(aCheck, null, STANDARDS, aCdt, file.toString(),
                aRoot.resolve(CorpusLayout.SCENARIOS).toString(), null, aStore, "test-engine",
                "CDISC", reporting(aPackageReported), null);
    }


    /**
     * Per package, one presence rule per dataset ({@code not ds_exists("<DS>")}, unscoped), as the
     * packaged node the server sends ({@link PackageCoverage#derive}) — assembled by the authoring
     * assembler, the producer the server uses.
     */
    static Map<String, List<String>> reporting(Map<String, List<String>> aDatasets)
    {
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        aDatasets
                .forEach((pkg, datasets) -> out.put(pkg,
                        datasets.stream()
                                .map(ds -> Objects.requireNonNull(AuthoredRuleAssembler.assemble(
                                        RunServiceTest.presenceRule("CDISC-CG98" + ds, ds, "ALL"),
                                        null, List.of()).packagedNode()).toString())
                                .toList()));
        return out;
    }


    /**
     * P51 B0: a rule whose legs carry their own {@code Scope} runs a scenario as the package the
     * corpus selects for it carries the rule — the declared {@code #library} standard and version,
     * else the canonical fallback ({@code sdtmig-3-4}) — exactly as the gate does
     * ({@code ScenarioRuleSelector}). The SDTMIG 3.4 package scopes the rule to TS, so the AE
     * scenario is out of its scope; the SDTMIG 3.3 package keeps the rule's AE.
     */
    @Test
    void aLegScopedRuleRunsTheScenariosPackageView(@TempDir Path aRoot) throws IOException
    {
        String store = TestStore.file().toString();
        String header = "#test CDISC-CG0270 expect=violation domain=AE\n";
        assertTrue(RemoteRepo.SCENARIO_B_INVALID_TEXT.contains(header));
        RunReport v33 = RunExecutor.execute(job(
                aRoot, RemoteRepo.CHECK_B_LEG_SCOPED_TEXT, RemoteRepo.SCENARIO_B_INVALID_TEXT
                        .replace(header, header + "#library standard=sdtmig version=3-3\n"),
                store));
        assertTrue(v33.scopeGate().inScope(), "the 3.3 package keeps AE: " + v33.detail());
        assertEquals("PASS", v33.outcome(), v33.detail());
        RunReport v34 = RunExecutor.execute(job(
                aRoot, RemoteRepo.CHECK_B_LEG_SCOPED_TEXT, RemoteRepo.SCENARIO_B_INVALID_TEXT
                        .replace(header, header + "#library standard=sdtmig version=3-4\n"),
                store));
        assertFalse(v34.scopeGate().inScope(), "the 3.4 package scopes the rule to TS");
        RunReport undeclared = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_LEG_SCOPED_TEXT,
                RemoteRepo.SCENARIO_B_INVALID_TEXT, store));
        assertFalse(undeclared.scopeGate().inScope(),
                "an undeclared scenario runs the canonical sdtmig-3-4 package");
    }


    @Test
    void aViolationScenarioPassesWithFindingsReportAndExpectations(@TempDir Path aRoot)
        throws IOException
    {
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT,
                RemoteRepo.SCENARIO_B_INVALID_TEXT, TestStore.file().toString()));
        assertEquals("PASS", r.outcome(), r.detail());
        assertEquals("OK", r.code());
        assertTrue(r.scopeGate().inScope());
        assertNotNull(r.evaluation());
        assertTrue(r.evaluation().violated());
        assertTrue(r.evaluation().executed());
        assertEquals(1, r.evaluation().totalCount());
        assertNull(r.skip());
        assertNotNull(r.verdict());
        assertTrue(r.verdict().pass(), r.verdict().detail());
        assertEquals(1, r.findings().size());
        RunReport.Finding f = r.findings().get(0);
        assertEquals("AE", f.dataset());
        assertEquals(1, f.row());
        assertEquals("01-001", f.usubjid());
        assertEquals("HEADACHE", f.values().get("AEDECOD"));
        assertEquals(1, r.results().size());
        assertEquals("EXECUTED", r.results().get(0).status());
        assertNotNull(r.reportJson());
        JsonNode report = Json.parse(r.reportJson());
        assertTrue(report.has("Findings"), report.propertyNames().toString());
        assertEquals("test-engine",
                report.path("Conformance_Details").path("CORE_Engine_Version").asString(),
                report.path("Conformance_Details").toString());
        assertNotNull(r.expectations());
        assertEquals(1, r.expectations().count());
        assertEquals(1, r.expectations().ats());
        assertTrue(r.expectations().lines().get(0).startsWith("#expectViolationCount 1"),
                r.expectations().lines().toString());
        assertTrue(r.expectations().lines().get(1).startsWith("#expectViolationAt row=1"),
                r.expectations().lines().toString());
        assertEquals("violation", r.expectations().expect());
        assertEquals("#test CDISC-CG0270 expect=violation domain=AE", r.expectations().testLine(),
                "the verdict stays; the line is shown unchanged");
        assertEquals("inline", r.worker());
        assertEquals(List.of(), r.ruleDiagnostics());
    }


    /** The text "take actual as expected" writes, parsed by the engine's own scenario parser. */
    static RuleTestScenario confirmed(Path aRoot, String aCdt, RunReport.Expectations aProposal)
        throws IOException
    {
        String written = CdtService.withExpectations(aCdt, aProposal.lines(), aProposal.expect());
        assertTrue(written.contains(aProposal.testLine() + "\n"), written);
        Path file = suites(aRoot).resolve("confirmed.cdt");
        SidecarResolver sidecars = SidecarResolver.rootedAt(aRoot.resolve(CorpusLayout.SCENARIOS));
        return RuleTestCdt.parse(written, "confirmed.cdt", sidecars.includeResolver(file));
    }


    @Test
    void aRuleThatFiresOnANoViolationScenarioProposesExpectViolation(@TempDir Path aRoot)
        throws IOException
    {
        // REST review #2: the old proposal kept expect=noViolation beside #expectViolationAt
        // lines — a buffer the parser refuses
        String cdt = RemoteRepo.INITIAL_FILES.get(RemoteRepo.SCENARIO_B_VALID).replace(
                "STUDY1 | 01-001 | HEADACHE | HEADACHE", "STUDY1 | 01-001 | \"\" | HEADACHE");
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, cdt, null));
        assertEquals("FAIL", r.outcome(), r.detail());
        RunReport.Expectations e = r.expectations();
        assertNotNull(e, r.toString());
        assertEquals("violation", e.expect());
        assertEquals("#test CDISC-CG0270 expect=violation domain=AE", e.testLine());
        assertEquals(1, e.count());
        RuleTestScenario parsed = confirmed(aRoot, cdt, e);
        assertEquals(RuleTestScenario.Verdict.VIOLATION, parsed.getExpect());
        assertEquals(1, parsed.getExpectViolationCount());
        assertEquals(1, parsed.getExpectedViolations().size());
    }


    @Test
    void nothingFiringOnAViolationScenarioProposesNoViolationWithoutExpectations(
            @TempDir Path aRoot)
        throws IOException
    {
        String cdt = RemoteRepo.SCENARIO_B_INVALID_TEXT
                .replace("STUDY1 | 01-001 | 1 | \"\" | HEADACHE",
                        "STUDY1 | 01-001 | 1 | HEADACHE | HEADACHE")
                .replace("#expectViolationCount 1\n",
                        "#expectViolationCount 1\n#expectViolationAt row=1 AEDECOD=HEADACHE\n");
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, cdt, null));
        assertEquals("FAIL", r.outcome(), r.detail());
        RunReport.Expectations e = r.expectations();
        assertNotNull(e, r.toString());
        assertEquals("noViolation", e.expect());
        assertEquals(List.of(), e.lines(), "the expectations are cleared");
        assertNull(e.count());
        assertEquals("#test CDISC-CG0270 expect=noViolation domain=AE", e.testLine());
        RuleTestScenario parsed = confirmed(aRoot, cdt, e);
        assertEquals(RuleTestScenario.Verdict.NO_VIOLATION, parsed.getExpect());
        assertNull(parsed.getExpectViolationCount());
        assertEquals(List.of(), parsed.getExpectedViolations());
    }


    @Test
    void aFindingNamesTheDatasetTheEngineEvaluatedInAMultiDatasetScenario(@TempDir Path aRoot)
        throws IOException
    {
        // web review #11: the Results tab's dataset column. DM comes FIRST in the file; the rule
        // runs on the primary dataset (#test domain=AE), as the v2 report names it.
        String cdt = RemoteRepo.SCENARIO_B_INVALID_TEXT.replace("dataset AE label=",
                "dataset DM label=\"Demographics\"\ncol STUDYID type=Char\ncol USUBJID type=Char\n"
                        + "---\nSTUDY1 | 01-001\n---\ndataset AE label=");
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, cdt, null));
        assertEquals("PASS", r.outcome(), r.detail());
        assertEquals(1, r.findings().size());
        assertEquals("AE", r.findings().get(0).dataset());
        JsonNode report = Json.parse(r.reportJson());
        assertTrue(report.toString().contains("\"AE\""), "the JSON tab names the same dataset");
        assertEquals(r.findings(), Json.read(Json.write(r), RunReport.class).findings(),
                "the field crosses the worker's JSON");
    }


    @Test
    void aNoViolationScenarioPassesWithoutExpectations(@TempDir Path aRoot) throws IOException
    {
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT,
                RemoteRepo.INITIAL_FILES.get(RemoteRepo.SCENARIO_B_VALID), null));
        assertEquals("PASS", r.outcome(), r.detail());
        assertNotNull(r.evaluation());
        assertFalse(r.evaluation().violated());
        assertEquals(List.of(), r.findings());
        assertNull(r.expectations());
        assertNotNull(r.reportJson(), "the report exists for an executed rule without findings");
    }


    @Test
    void aWrongExpectationFailsTheVerdict(@TempDir Path aRoot) throws IOException
    {
        String cdt = RemoteRepo.SCENARIO_B_INVALID_TEXT
                .replace("expect=violation", "expect=noViolation")
                .replace("#expectViolationCount 1\n", "");
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, cdt, null));
        assertEquals("FAIL", r.outcome());
        assertEquals("VERDICT", r.code(), r.detail());
        assertNotNull(r.verdict());
        assertFalse(r.verdict().pass());
        assertEquals(1, r.findings().size(), "the findings are still reported");
    }


    @Test
    void anOutOfScopeDatasetIsTheScopeGatesVerdict(@TempDir Path aRoot) throws IOException
    {
        String cdt = RemoteRepo.SCENARIO_B_INVALID_TEXT.replace("domain=AE", "domain=TS")
                .replace("dataset AE", "dataset TS");
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, cdt, null));
        assertEquals("FAIL", r.outcome());
        assertEquals("SCOPE", r.code(), r.detail());
        assertFalse(r.scopeGate().inScope());
        assertNotNull(r.scopeGate().mismatch());
    }


    @Test
    void aRuleThatDoesNotLoadAndAParkedRuleAreStoppedBeforeTheEngine(@TempDir Path aRoot)
        throws IOException
    {
        RunReport broken = RunExecutor.execute(job(aRoot,
                "Core:\n  Id: \"CDISC-CG0270\"\nCheck:\n  expression: >-\n    (AETERM ==\n",
                RemoteRepo.SCENARIO_B_INVALID_TEXT, null));
        assertEquals("FAIL", broken.outcome());
        assertEquals(RunExecutor.RULE_ERRORS, broken.code());
        assertFalse(broken.ruleDiagnostics().isEmpty());
        assertEquals(List.of(), broken.results());
        RunReport parked = RunExecutor.execute(job(aRoot,
                RemoteRepo.CHECK_B_TEXT.replace("Description:",
                        "Executability: \"Not Executable\"\nDescription:"),
                RemoteRepo.SCENARIO_B_INVALID_TEXT, null));
        assertEquals("FAIL", parked.outcome());
        assertEquals(RunExecutor.PARKED, parked.code());
    }


    @Test
    void aScenarioThatDoesNotParseIsAParseFailure(@TempDir Path aRoot) throws IOException
    {
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT,
                "#!RuleTest\n#test CDISC-CG0270 expect=violation domain=AE\n"
                        + "dataset AE\ncol A type=Char\n---\n1 | 2\n---\n",
                null));
        assertEquals("FAIL", r.outcome());
        assertEquals("PARSE", r.code(), r.detail());
        assertNull(r.reportJson());
    }


    @Test
    void sidecarsOutsideTheTreeAreRefusedByTheEngine(@TempDir Path aRoot) throws IOException
    {
        Path secret = aRoot.resolve("secret.json");
        Files.writeString(secret, "{\"leak\": true}");
        String base = "#!RuleTest\n#test CDISC-CG0270 expect=violation domain=AE\n";
        String tail = "dataset AE\ncol AETERM type=Char\ncol AEDECOD type=Char\n---\n"
                + "\"\" | X\n---\n";
        RunReport up = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT,
                base + "#library-include ../../../../../../../secret.json\n" + tail, null));
        assertEquals("FAIL", up.outcome());
        assertTrue(List.of("PARSE", "SIDECAR").contains(up.code()), up.toString());
        assertFalse(up.detail().contains("leak"), "no file content in a message: " + up);
        assertFalse(up.detail().contains(aRoot.toString()),
                "a relative escape is reported tree-relative, never with the server's root: "
                        + up.detail());
        RunReport absolute = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT,
                base + "#library-include " + secret.toAbsolutePath() + "\n" + tail, null));
        assertEquals("FAIL", absolute.outcome());
        assertTrue(List.of("PARSE", "SIDECAR").contains(absolute.code()), absolute.toString());
        assertFalse(absolute.detail().contains("leak"), "no file content: " + absolute);
        assertTrue(absolute.detail().contains("must be relative"),
                "the engine names the refusal, echoing the path the scenario wrote: "
                        + absolute.detail());
        // a symlink planted inside the tree pointing out of it
        Path dir = suites(aRoot);
        Path link = dir.resolve("linked.json");
        try
        {
            Files.createSymbolicLink(link, secret);
        }
        catch (IOException | UnsupportedOperationException e)
        {
            return; // no symlinks on this file system: the two refusals above stand
        }
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT,
                base + "#library-include linked.json\n" + tail, null));
        assertEquals("FAIL", r.outcome());
        assertTrue(List.of("PARSE", "SIDECAR").contains(r.code()), r.toString());
        assertFalse(r.detail().contains("leak"));
    }


    @Test
    void aMissingSidecarRootIsASidecarFailure(@TempDir Path aRoot) throws IOException
    {
        RunJob job = new RunJob(RemoteRepo.CHECK_B_TEXT, null, STANDARDS,
                RemoteRepo.SCENARIO_B_INVALID_TEXT, aRoot.resolve("nowhere/x.cdt").toString(),
                aRoot.resolve("nowhere").toString(), null, null, null, null, Map.of(), null);
        RunReport r = RunExecutor.execute(job);
        assertEquals("FAIL", r.outcome());
        assertEquals("SIDECAR", r.code());
    }


    /** CG0270's violation scenario with a {@code #reported-absent} line after {@code #test}. */
    static String reportedAbsent(String aNames)
    {
        return RemoteRepo.SCENARIO_B_INVALID_TEXT.replace(
                "#test CDISC-CG0270 expect=violation domain=AE\n",
                "#test CDISC-CG0270 expect=violation domain=AE\n#reported-absent " + aNames + "\n");
    }


    @Test
    void aReportedAbsentNameThePackageDoesNotReportIsRefusedAsTheCorpusRefusesIt(
            @TempDir Path aRoot)
        throws IOException
    {
        // The corpus factory fails this scenario (ReportedAbsentCoverage): no rule of the
        // package reports POOLDEF, so a run would never silence the dependant. The editor must
        // refuse it with the same message rather than pass it.
        RunReport r = RunExecutor
                .execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, reportedAbsent("POOLDEF"), null));
        assertEquals("FAIL", r.outcome(), r.detail());
        assertEquals(RunExecutor.REPORTED_ABSENT, r.code(), r.detail());
        assertTrue(r.detail().startsWith("Scenario CDISC-CG0270 ("), r.detail());
        assertTrue(
                r.detail()
                        .contains(") declares #reported-absent [POOLDEF], but no rule of the"
                                + " cdisc family's 'sdtmig-3-4' package reports that absence"),
                r.detail());
        assertNull(r.evaluation(), "refused before the run");
    }


    @Test
    void aReportedAbsentNameThePackageReportsRuns(@TempDir Path aRoot) throws IOException
    {
        // The over-fire arm: TS is covered by the package's other rules (the server's
        // derivation), so the scenario runs as before; the run judges it (AE is supplied, so
        // CG0270 executes and fires).
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, reportedAbsent("TS"),
                null, Map.of("sdtmig-3-4", List.of("TS"))));
        assertEquals("PASS", r.outcome(), r.detail());
        assertEquals("OK", r.code(), r.detail());
    }


    @Test
    void theCoverageIsThatOfThePackageTheCorpusSelects(@TempDir Path aRoot) throws IOException
    {
        // TS covered in another package only: the scenario runs from sdtmig-3-4 (the rule's
        // package, the corpus's canonical fallback), so it is refused.
        RunReport r = RunExecutor.execute(job(aRoot, RemoteRepo.CHECK_B_TEXT, reportedAbsent("TS"),
                null, Map.of("sdtmig-3-4", List.of("DM"), "sdtmig-3-3", List.of("TS"))));
        assertEquals(RunExecutor.REPORTED_ABSENT, r.code(), r.detail());
        assertTrue(r.detail().contains("the package reports [DM]."), r.detail());
    }


    @Test
    void theStoreAvailabilityFollowsThePath(@TempDir Path aDir) throws IOException
    {
        assertNull(RunExecutor.store(null).factory());
        assertFalse(RunExecutor.store(null).fatal());
        assertNull(RunExecutor.store(aDir.resolve("missing.zip").toString()).factory());
        Path garbage = aDir.resolve("garbage.zip");
        Files.writeString(garbage, "nope");
        assertNull(RunExecutor.store(garbage.toString()).factory());
        assertNotNull(RunExecutor.store(TestStore.file().toString()).factory());
    }


    @Test
    void theReportRoundTripsThroughJson(@TempDir Path aRoot) throws IOException
    {
        RunReport r = RunExecutor.execute(
                job(aRoot, RemoteRepo.CHECK_B_TEXT, RemoteRepo.SCENARIO_B_INVALID_TEXT, null));
        String json = Json.write(r);
        RunReport back = Json.read(json, RunReport.class);
        assertEquals(r, back);
        RunJob job = job(aRoot, "x", "y", null);
        assertEquals(job, Json.read(Json.write(job), RunJob.class));
    }


    /** The JUL records {@code aAction} logs through {@link RunExecutor}'s {@code System.Logger}. */
    static List<LogRecord> logged(ThrowingAction aAction) throws IOException
    {
        java.util.logging.Logger jul = java.util.logging.Logger
                .getLogger(RunExecutor.class.getName());
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler handler = new Handler()
        {

            @Override
            public void publish(LogRecord aRecord)
            {
                records.add(aRecord);
            }


            @Override
            public void flush()
            {
                // nothing buffered
            }


            @Override
            public void close()
            {
                // nothing held
            }
        };
        jul.addHandler(handler);
        try
        {
            aAction.run();
        }
        finally
        {
            jul.removeHandler(handler);
        }
        return records;
    }

    /** An action of {@link #logged}. */
    @FunctionalInterface
    interface ThrowingAction
    {

        void run() throws IOException;
    }

    @Test
    void anUnreadablePackagingAnswersNoCompanionAndSaysSo(@TempDir Path aRoot) throws IOException
    {
        // the server parsed the file before exporting it, so only a local failure lands here: the
        // run goes on without companions, loudly
        Path file = aRoot.resolve(CorpusText.PACKAGE_STANDARDS);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{}");
        RunJob job = new RunJob(RemoteRepo.CHECK_B_TEXT, null, STANDARDS, "", "s.cdt",
                aRoot.toString(), null, null, "test-engine", "CDISC", Map.of(), aRoot.toString());
        List<List<String>> answered = new java.util.ArrayList<>();
        List<LogRecord> records = logged(
                () -> answered.add(RunExecutor.companionsOf(job).companionKeys("adamig", "1-3")));
        assertEquals(List.of(List.of()), answered, "no companion, never a failed run");
        assertEquals(1, records.size(), records.toString());
        assertEquals(java.util.logging.Level.WARNING, records.get(0).getLevel());
        assertEquals("the exported package-standards.json cannot be read: no companions",
                records.get(0).getMessage());
    }


    @Test
    void aStoreOfAnotherFormatIsFatalAndAnUnreadableOneIsLogged(@TempDir Path aDir)
        throws IOException
    {
        // a store of an older format: refused as fatal, the reason names the file, never the
        // server's directory (security review L8)
        Path older = aDir.resolve("older.zip");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(older)))
        {
            zip.putNextEntry(new java.util.zip.ZipEntry("manifest.json"));
            zip.write("{\"formatVersion\": 4}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        net.cumba.corej.ruletest.cdt.ruletest.RunEnvironment.StoreAvailability format = RunExecutor
                .store(older.toString());
        assertNull(format.factory());
        assertTrue(format.fatal(), "a store of another format aborts the run");
        assertTrue(format.unavailableReason().contains("older.zip"), format.unavailableReason());
        assertFalse(format.unavailableReason().contains(aDir.toString()),
                format.unavailableReason());
        // an unreadable store: not fatal, a generic reason, the path only in the server log
        Path garbage = aDir.resolve("garbage.zip");
        Files.writeString(garbage, "nope");
        List<LogRecord> records = logged(() ->
        {
            net.cumba.corej.ruletest.cdt.ruletest.RunEnvironment.StoreAvailability unreadable = RunExecutor
                    .store(garbage.toString());
            assertFalse(unreadable.fatal());
            assertEquals("the configured metadata store is unreadable",
                    unreadable.unavailableReason());
        });
        assertEquals(1, records.size(), records.toString());
        assertEquals(java.util.logging.Level.WARNING, records.get(0).getLevel());
        assertEquals("metadata store " + garbage + " unreadable", records.get(0).getMessage());
    }


    @Test
    void aFindingCarriesTheViolationsKeysGroupKeyNamedColumnsAndUnit()
    {
        Violation grouped = new Violation(4, Map.of("AETERM", "X"), "01-001", "3",
                Map.of("USUBJID", "01-001", "AESEQ", "3"), Severity.WARNING,
                new Violation.Unit.Group(List.of("01-001")), Map.of("USUBJID", "01-001"),
                List.of("AETERM", "AEDECOD"));
        RuleExecutionResult result = RuleExecutionResult.builder().ruleId("CDISC-CG0270")
                .message("the message").violations(List.of(grouped)).build();
        RunReport.Finding f = RunExecutor.toFinding("AE", result, grouped);
        assertEquals(Map.of("USUBJID", "01-001", "AESEQ", "3"), f.keys());
        assertEquals(Map.of("USUBJID", "01-001"), f.groupKey());
        assertEquals(List.of("AETERM", "AEDECOD"), f.namedColumns());
        assertEquals("group", f.unit());
        assertEquals("WARNING", f.level());
        assertEquals(5, f.row(), "the 1-based row number");
        assertEquals("the message", f.message());
        // a finding without a record key or a group key: empty, never null
        Violation bare = new Violation(0, Map.of(), null, null, null, null, null, null, List.of());
        RunReport.Finding b = RunExecutor.toFinding(null, result, bare);
        assertEquals(Map.of(), b.keys());
        assertEquals(Map.of(), b.groupKey());
        assertEquals(List.of(), b.namedColumns());
        assertNull(b.level());
        assertEquals("", b.unit(), "no unit stamp");
    }


    @Test
    void theUnitLabelIsStableAndNeverTheRecordsToString()
    {
        assertEquals("", RunExecutor.unitLabel(null));
        assertEquals("dataset", RunExecutor.unitLabel(new Violation.Unit.Dataset(true)));
        assertEquals("record", RunExecutor.unitLabel(new Violation.Unit.Row(3, null)));
        assertEquals("column", RunExecutor.unitLabel(new Violation.Unit.Column("AETERM", 3, null)));
        assertEquals("group", RunExecutor.unitLabel(new Violation.Unit.Group(List.of("A"))));
    }


    @Test
    void aDiagnosticCarriesItsPathAndRangeOrNeither()
    {
        RuleDiagnostic located = new RuleDiagnostic("E1", RuleDiagnostic.Severity.ERROR, "bad",
                RuleDiagnostic.YamlPath.of("Check/expression"),
                new RuleDiagnostic.TextRange(2, 3, 4, 5), RuleDiagnostic.Document.DOCS);
        Analysis.Diagnostic d = RunExecutor.toDiagnostic(located);
        assertEquals(new Analysis.Diagnostic("E1", "ERROR", "bad", located.path().toString(),
                new Analysis.Range(2, 3, 4, 5), "DOCS"), d);
        Analysis.Diagnostic bare = RunExecutor.toDiagnostic(
                new RuleDiagnostic("W1", RuleDiagnostic.Severity.WARNING, "w", null, null));
        assertEquals(new Analysis.Diagnostic("W1", "WARNING", "w", null, null, "CHECK"), bare);
    }


    @Test
    void theFamilyIsTheCheckPathsDirectoryOrNothing()
    {
        assertEquals("CDISC", PackageCoverage.familyOf(RemoteRepo.CHECK_B));
        assertNull(PackageCoverage.familyOf("rules-src/docs/CDISC/CDISC-CG0270.yaml"),
                "not a check path");
        assertNull(PackageCoverage.familyOf(CorpusLayout.CHECKS + "/CDISC/sub/X.yaml"),
                "not <FAMILY>/<ID>.yaml");
    }


    @Test
    void theBufferRulesOwnCoverageCountsInItsPackage(@TempDir Path aRoot) throws IOException
    {
        // the buffer is a member of the package the scenario runs from, so the absence it reports
        // itself covers the scenario's #reported-absent name — no other rule of the branch needed
        String presence = RunServiceTest.presenceRule("CDISC-CG9901", "TS", "ALL");
        RunReport covered = RunExecutor.execute(job(aRoot, presence,
                reportedAbsent("TS").replace("CDISC-CG0270", "CDISC-CG9901"), null));
        assertNotEquals(RunExecutor.REPORTED_ABSENT, covered.code(), covered.detail());
        RunReport uncovered = RunExecutor.execute(job(aRoot, presence,
                reportedAbsent("TA").replace("CDISC-CG0270", "CDISC-CG9901"), null));
        assertEquals(RunExecutor.REPORTED_ABSENT, uncovered.code(), uncovered.detail());
    }


    @Test
    void aDatasetLevelFindingProposesACountAndTheConfirmedTextPasses(@TempDir Path aRoot)
        throws IOException
    {
        // a presence rule is judged per dataset, not per record: "take actual as expected"
        // proposes the count and no record location, and the confirmed text then passes
        String presence = RunServiceTest.presenceRule("CDISC-CG9901", "TS", "ALL");
        String cdt = RemoteRepo.INITIAL_FILES.get(RemoteRepo.SCENARIO_B_VALID)
                .replace("CDISC-CG0270", "CDISC-CG9901");
        RunReport r = RunExecutor.execute(job(aRoot, presence, cdt, null));
        assertEquals("FAIL", r.outcome(), r.detail());
        RunReport.Expectations e = r.expectations();
        assertNotNull(e, r.toString());
        assertEquals("violation", e.expect());
        assertEquals(1, e.count());
        assertEquals(0, e.ats(), "no record to locate");
        assertEquals(List.of("#expectViolationCount 1"), e.lines());
        String written = CdtService.withExpectations(cdt, e.lines(), e.expect());
        RunReport confirmed = RunExecutor.execute(job(aRoot, presence, written, null));
        assertEquals("PASS", confirmed.outcome(), confirmed.detail());
    }
}
