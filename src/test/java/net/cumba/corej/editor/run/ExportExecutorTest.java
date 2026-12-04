package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.cumba.corej.authoring.RuleIdMapPackaging;
import net.cumba.corej.editor.testing.PackageFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The export inside the worker, in process (PLAN-feature-rule-editor-packaging PK-Q6): the fixture
 * tree exports as the corpus driver generated it, and every refusal the corpus build would raise is
 * a problem of the report — the authoring API's codes and the editor's own (an unreadable or
 * duplicate rule file of a selected family, a missing or unreadable packaging input) — with no zip.
 */
class ExportExecutorTest
{

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private int jobs;

    /** Every package of the golden's full tree. */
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


    /** Exports {@code aFiles} as the worker would; the zip is read into {@code aZip}. */
    private ExportReport export(Map<String, String> aFiles, List<ExportJob.PackageRef> aSelection,
            boolean anIncludeDraft)
        throws IOException
    {
        Path job = dir.resolve("job" + jobs++);
        Path input = job.resolve("input");
        for (Map.Entry<String, String> f : aFiles.entrySet())
        {
            Path p = input.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, f.getValue(), StandardCharsets.UTF_8);
        }
        Files.createDirectories(input);
        Path output = Files.createDirectories(job.resolve("output"));
        return ExportExecutor.execute(
                new ExportJob(input.toString(), aSelection, anIncludeDraft, output.toString()));
    }


    private Map<String, byte[]> lastZip() throws IOException
    {
        return PackageFixtures.unzip(Files.readAllBytes(
                dir.resolve("job" + (jobs - 1)).resolve("output").resolve(ExportJob.ZIP)));
    }


    private boolean lastZipExists()
    {
        return Files
                .exists(dir.resolve("job" + (jobs - 1)).resolve("output").resolve(ExportJob.ZIP));
    }


    private static void assertGolden(String aTree, Map<String, byte[]> aZip)
    {
        Map<String, byte[]> golden = PackageFixtures.tree(aTree);
        assertEquals(golden.keySet(), aZip.keySet());
        golden.forEach((f, b) -> assertArrayEquals(b, aZip.get(f), f));
    }


    private static Set<String> codes(ExportReport aReport)
    {
        Set<String> out = new TreeSet<>();
        aReport.problems().forEach(p -> out.add(p.code()));
        return out;
    }


    @Test
    void theFixtureExportsAsTheCorpusDriverGeneratedIt() throws IOException
    {
        ExportReport release = export(PackageFixtures.fixture(), all(), false);
        assertTrue(release.valid(), release.problems().toString());
        assertGolden("expected-release", lastZip());
        assertEquals(List.of("rules-draft-sdtmig-3-2.json", "rules-draft-sdtmig-3-3.json",
                "rules-draft-sdtmig-3-4.json"), release.excluded());
        assertEquals(Map.of("CDISC-AD0041", List.of("rules-cdisc-adamig-1-3.json")),
                release.parked());
        assertEquals(7, release.packages().size());
        assertTrue(release.loadErrors().isEmpty(), release.loadErrors().toString());

        ExportReport full = export(PackageFixtures.fixture(), all(), true);
        assertTrue(full.valid(), full.problems().toString());
        assertGolden("expected-full", lastZip());
    }


    @Test
    void aMissingOrUnreadablePackagingInputIsAProblemAndNoZip() throws IOException
    {
        Map<String, String> noStandards = PackageFixtures.fixture();
        noStandards.remove(PackageFixtures.STANDARDS);
        ExportReport r = export(noStandards, all(), false);
        assertEquals(Set.of(ExportExecutor.PACKAGING_INPUT), codes(r));
        assertFalse(lastZipExists());

        Map<String, String> badLicense = PackageFixtures.fixture();
        badLicense.put(ExportExecutor.LICENSE, "no licence here\n");
        assertEquals(Set.of(ExportExecutor.PACKAGING_INPUT),
                codes(export(badLicense, all(), false)));

        Map<String, String> badMarker = PackageFixtures.fixture();
        badMarker.put(RuleIdMapPackaging.BASELINE_FILE, "key\tvalue\nbaseline\tsoon\n");
        assertEquals(Set.of(ExportExecutor.PACKAGING_INPUT),
                codes(export(badMarker, all(), false)));

        Map<String, String> badStandards = PackageFixtures.fixture();
        badStandards.put(PackageFixtures.STANDARDS, "{\"nothing\": {}}");
        assertEquals(Set.of(ExportExecutor.PACKAGING_INPUT),
                codes(export(badStandards, all(), false)));
    }


    @Test
    void anUnreadableOrDuplicateRuleOfASelectedFamilyIsAProblem() throws IOException
    {
        Map<String, String> files = PackageFixtures.fixture();
        files.put("rules-src/checks/COREJ/COREJ-SDTM-0902.yaml", "Core: [\n");
        files.put("rules-src/checks/COREJ/COREJ-SDTM-0903.yaml",
                files.get("rules-src/checks/COREJ/COREJ-SDTM-0900.yaml"));
        ExportReport r = export(files, all(), false);
        // the duplicate is necessarily named for another id: RULE_FILE_NAME beside it
        assertEquals(Set.of(ExportExecutor.RULE_UNREADABLE, ExportExecutor.DUPLICATE_RULE_ID,
                ExportExecutor.RULE_FILE_NAME), codes(r), r.problems().toString());
        assertFalse(lastZipExists());

        // the same files under a family no selected package is of: they reach no package
        List<ExportJob.PackageRef> cdisc = all().stream().filter(p -> "CDISC".equals(p.family()))
                .toList();
        ExportReport other = export(files, cdisc, false);
        assertTrue(other.valid(), other.problems().toString());
    }


    /**
     * Lane-2 review M1 (b): the server copies only the selected families' directories, so a rule
     * filed under another family's directory than its id's would silently leave its package — the
     * worker refuses it whenever either family is selected (no corpus guard holds the two equal).
     */
    @Test
    void aRuleFiledUnderAnotherFamilysDirectoryIsAProblem() throws IOException
    {
        String from = "rules-src/checks/COREJ/COREJ-SDTM-0900.yaml";
        String to = "rules-src/checks/CDISC/COREJ-SDTM-0900.yaml";
        Map<String, String> files = PackageFixtures.fixture();
        files.put(to, files.remove(from));
        ExportReport r = export(files, all(), false);
        assertEquals(Set.of(ExportExecutor.FAMILY_DIRECTORY), codes(r), r.problems().toString());
        assertEquals(to, r.problems().get(0).file());
        assertEquals("COREJ-SDTM-0900", r.problems().get(0).ruleId());
        assertFalse(lastZipExists());
        for (String family : List.of("COREJ", "CDISC"))
        {
            List<ExportJob.PackageRef> one = all().stream().filter(p -> family.equals(p.family()))
                    .toList();
            assertEquals(Set.of(ExportExecutor.FAMILY_DIRECTORY), codes(export(files, one, false)),
                    family + " alone");
        }
        List<ExportJob.PackageRef> neither = all().stream().filter(p -> "DRAFT".equals(p.family()))
                .toList();
        assertTrue(export(files, neither, true).valid(), "neither family selected: not reached");

        // a docs sidecar likewise
        Map<String, String> docs = PackageFixtures.fixture();
        docs.put("rules-src/docs/CDISC/COREJ-SDTM-0014.yaml",
                docs.remove(PackageFixtures.DOCS_0014));
        assertEquals(Set.of(ExportExecutor.FAMILY_DIRECTORY), codes(export(docs, all(), false)));
    }


    /**
     * Confirmation look on the lane-2 fold (MEDIUM): a file named for one rule and naming another
     * is refused when either id's family or its directory is selected — the server picks an
     * export's files by their names and their ids, so a mismatch is never trusted; a duplicate id
     * from another family's directory is a problem whenever the id's family is selected.
     */
    @Test
    void aFileNamedForAnotherIdIsAProblem() throws IOException
    {
        String from = "rules-src/checks/COREJ/COREJ-SDTM-0900.yaml";
        String renamed = "rules-src/checks/COREJ/COREJ-SDTM-0960.yaml";
        Map<String, String> files = PackageFixtures.fixture();
        files.put(renamed, files.remove(from));
        ExportReport r = export(files, all(), false);
        assertEquals(Set.of(ExportExecutor.RULE_FILE_NAME), codes(r), r.problems().toString());
        assertEquals(renamed, r.problems().get(0).file());
        assertEquals("COREJ-SDTM-0900", r.problems().get(0).ruleId());
        assertFalse(lastZipExists());
        List<ExportJob.PackageRef> cdisc = all().stream().filter(p -> "CDISC".equals(p.family()))
                .toList();
        assertTrue(export(files, cdisc, false).valid(), "COREJ not selected: not reached");

        // a CDISC rule's duplicate filed under COREJ (an id edited without a move): every problem
        Map<String, String> duplicate = PackageFixtures.fixture();
        String copy = "rules-src/checks/COREJ/COREJ-SDTM-0961.yaml";
        duplicate.put(copy, duplicate.get("rules-src/checks/CDISC/CDISC-CG0027.yaml"));
        ExportReport d = export(duplicate, cdisc, false);
        assertEquals(Set.of(ExportExecutor.FAMILY_DIRECTORY, ExportExecutor.RULE_FILE_NAME,
                ExportExecutor.DUPLICATE_RULE_ID), codes(d), d.problems().toString());
        d.problems().forEach(p -> assertEquals(copy, p.file()));
    }


    @Test
    void theAuthoringRefusalsAreProblems() throws IOException
    {
        Map<String, String> files = PackageFixtures.fixture();
        files.put("rules-src/checks/COREJ/COREJ-SDTM-0904.yaml",
                files.get("rules-src/checks/COREJ/COREJ-SDTM-0900.yaml")
                        .replace("COREJ-SDTM-0900", "COREJ-SDTM-0904")
                        .replace("    Version: \"3.4\"\n", ""));
        List<ExportJob.PackageRef> selection = new ArrayList<>(all());
        selection.add(new ExportJob.PackageRef("COREJ", "SDTMIG", "9.9"));
        selection.add(new ExportJob.PackageRef("COREJ", "SDTMIG", "3-4"));
        ExportReport r = export(files, selection, false);
        assertEquals(Set.of("INCOMPLETE_STANDARDS", "UNKNOWN_PACKAGE"), codes(r),
                r.problems().toString());

        ExportReport draftOnly = export(PackageFixtures.fixture(),
                List.of(new ExportJob.PackageRef("DRAFT", "SDTMIG", "3.4")), false);
        assertEquals(Set.of("NOTHING_TO_EXPORT"), codes(draftOnly));
        assertEquals(List.of("rules-draft-sdtmig-3-4.json"), draftOnly.excluded());
    }


    @Test
    void aRuleTheEngineLoadsWithAnErrorIsReportedNotRefused() throws IOException
    {
        Map<String, String> files = PackageFixtures.fixture();
        String rule = files.get("rules-src/checks/COREJ/COREJ-SDTM-0900.yaml")
                .replace("COREJ-SDTM-0900", "COREJ-SDTM-0905").replace(
                        "not empty(--STAT) and --STAT != \"NOT DONE\"", "no_such_function(--STAT)");
        files.put("rules-src/checks/COREJ/COREJ-SDTM-0905.yaml", rule);
        ExportReport r = export(files, all(), false);
        assertTrue(r.valid(), r.problems().toString());
        assertEquals(Set.of("COREJ-SDTM-0905"),
                new TreeSet<>(r.loadErrors().stream().map(ExportReport.Problem::ruleId).toList()),
                r.loadErrors().toString());
        assertTrue(
                r.loadErrors().stream().allMatch(p -> ExportExecutor.LOAD_ERROR.equals(p.code())));
        assertTrue(lastZipExists());
    }


    @Test
    void aPackageFileNameThatIsNoPlainNameIsRefusedBeforeAnythingIsWritten() throws IOException
    {
        Map<String, String> files = PackageFixtures.fixture();
        files.put("rules-src/checks/COREJ/COREJ-SDTM-0906.yaml",
                files.get("rules-src/checks/COREJ/COREJ-SDTM-0900.yaml")
                        .replace("COREJ-SDTM-0900", "COREJ-SDTM-0906")
                        .replace("Name: \"SDTMIG\"", "Name: \"SDTM/IG\""));
        ExportReport r = export(files, List.of(new ExportJob.PackageRef("COREJ", "SDTM/IG", "3.4")),
                false);
        assertEquals(Set.of(ExportExecutor.LOAD_FAILED), codes(r), r.problems().toString());
        assertEquals("rules-corej-sdtm/ig-3-4.json", r.problems().get(0).file());
        assertFalse(lastZipExists());
        assertFalse(Files.exists(
                dir.resolve("job" + (jobs - 1)).resolve("output").resolve(ExportExecutor.TREE)),
                "nothing was written");
    }
}
