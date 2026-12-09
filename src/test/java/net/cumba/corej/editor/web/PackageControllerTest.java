package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.cumba.corej.authoring.AuthoredRuleAssembler;
import net.cumba.corej.authoring.AuthoredRuleAssembler.StandardVersion;
import net.cumba.corej.editor.corpus.CorpusAnalysisIndex;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.run.ExportJob;
import net.cumba.corej.editor.run.ExportReport;
import net.cumba.corej.editor.run.RunService;
import net.cumba.corej.editor.testing.MapSource;
import net.cumba.corej.editor.testing.PackageFixtures;
import net.cumba.corej.editor.web.dto.Dtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.util.FileSystemUtils;
import tools.jackson.databind.JsonNode;

/**
 * PLAN-feature-rule-editor-packaging P3: the package listing, the structured write of
 * {@code rules-src/package-standards.json} (PK-C4: one standard's entry, the house format, the
 * stamp, the create check) and the template prefill, through the API over the package-export
 * fixture. The free-text save keeps refusing the standards file (RV-Q42-Q43 H1), while status,
 * commit and discard cover it.
 */
class PackageControllerTest extends PackageApiSupport
{

    @Autowired
    private AnonymousClone anonymous;

    @Autowired
    private CorpusAnalysisIndex index;

    @Autowired
    private PackageController controller;

    @Autowired
    private RunService runs;

    private static final String ADAMIG_FULL = "{\"1-0\":[\"sdtmig/3-1-2\"],\"1-1\":[\"sdtmig/3-2\"],"
            + "\"1-2\":[\"sdtmig/3-3\"],\"1-3\":[\"sdtmig/3-4\"]}";

    private static JsonNode find(JsonNode aPackages, String aFile)
    {
        for (JsonNode p : aPackages.path("packages"))
        {
            if (aFile.equals(p.path("file").asString()))
            {
                return p;
            }
        }
        throw new AssertionError("no package " + aFile + " in " + aPackages);
    }


    private static Set<String> files(JsonNode aPackages)
    {
        Set<String> out = new TreeSet<>();
        aPackages.path("packages").forEach(p -> out.add(p.path("file").asString()));
        return out;
    }


    /** The golden's package files: what the corpus driver generated from the fixture. */
    private static Set<String> goldenPackages()
    {
        Set<String> out = new TreeSet<>(PackageFixtures.tree("expected-full").keySet());
        out.remove("packages.json");
        out.remove("LICENSE");
        return out;
    }


    private String write(Session aSession, String aStandard, String aPrimary, String aCompanions,
            String aExtra)
        throws Exception
    {
        JsonNode listing = ok(get("/api/packages").session(aSession.session()));
        String blob = listing.path("standardsBlob").asString();
        return "{" + stamp(aSession) + ",\"blob\":\"" + blob + "\",\"standard\":\"" + aStandard
                + "\",\"primary\":" + aPrimary
                + (aCompanions == null ? "" : ",\"companionByVersion\":" + aCompanions) + aExtra
                + "}";
    }


    private Path standardsFileOf(Session aSession)
    {
        return workspaces().resolve(String.valueOf(aSession.account().id()))
                .resolve(PackageFixtures.STANDARDS);
    }


    private static String fixtureStandards()
    {
        return PackageFixtures.fixture().get(PackageFixtures.STANDARDS);
    }


    @Test
    void theListingNamesThePackagesTheCorpusDriverFindsWithDeclarationsAndTheMarker()
        throws Exception
    {
        Session editor = editorOnBranch();
        JsonNode before = ok(get("/api/packages").session(editor.session()));
        assertEquals(PackageFixtures.BRANCH, before.path("branch").asString());
        assertEquals(List.of("CDISC", "COREJ", "DRAFT"),
                ApiTestSupport.JSON.convertValue(before.path("families"), List.class));
        assertEquals(goldenPackages(), files(before), "the corpus driver's packages, no more");
        JsonNode corej34 = find(before, "rules-corej-sdtmig-3-4.json");
        assertEquals(1, corej34.path("ruleCount").asInt(), "the branch's 0014 lacks its 3.4 leg");
        assertFalse(corej34.path("uncommitted").asBoolean());
        assertTrue(corej34.path("released").asBoolean());
        assertFalse(find(before, "rules-draft-sdtmig-3-4.json").path("released").asBoolean());
        JsonNode adam = find(before, "rules-cdisc-adamig-1-3.json");
        assertEquals(1, adam.path("ruleCount").asInt(), "the parked CDISC-AD0041 is not counted");
        assertEquals(1, adam.path("standards").size(), "the branch declares no 1-3 companion");
        assertEquals("adam/adamig-1-3", adam.path("standards").get(0).path("id").asString());
        assertFalse(before.path("standardsBlob").isNull());
        assertTrue(before.path("standards").path("ADaMIG").path("note").asString()
                .startsWith("companionByVersion is the table"), before.toString());
        assertEquals("sdtmig/{version}",
                before.path("standards").path("SDTMIG").path("primary").get(0).asString());

        // the overlay: an uncommitted rule change marks its packages, the others stay clean
        save(editor, PackageFixtures.CHECK_0014,
                PackageFixtures.fixture().get(PackageFixtures.CHECK_0014));
        JsonNode after = ok(get("/api/packages").session(editor.session()));
        JsonNode corej34After = find(after, "rules-corej-sdtmig-3-4.json");
        assertEquals(2, corej34After.path("ruleCount").asInt());
        assertTrue(corej34After.path("uncommitted").asBoolean());
        assertFalse(find(after, "rules-corej-sdtmig-3-3.json").path("uncommitted").asBoolean(),
                "0014's 3.3 leg is unchanged");
    }


    @Test
    void anonymousAndReadOnlyReadTheListingOfTheDefaultBranch() throws Exception
    {
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        JsonNode anon = ok(get("/api/packages"));
        assertEquals("main", anon.path("branch").asString());
        assertEquals(goldenPackages(), files(anon));
        assertEquals(2, find(anon, "rules-corej-sdtmig-3-4.json").path("ruleCount").asInt());
        Session reader = session(false);
        JsonNode read = ok(get("/api/packages").session(reader.session()));
        assertEquals(goldenPackages(), files(read));
        assertEquals(2, find(read, "rules-cdisc-adamig-1-3.json").path("standards").size(),
                "the default branch declares the 1-3 companion");
    }


    @Test
    void aNoOpWriteLeavesTheFileByteIdentical() throws Exception
    {
        Session editor = editorOnBranch();
        JsonNode w = ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                write(editor, "SDTMIG", "[\"sdtmig/{version}\"]", null, "")));
        assertFalse(w.path("changed").asBoolean());
        assertEquals(PackageFixtures.olderStandards(fixtureStandards()),
                Files.readString(standardsFileOf(editor), StandardCharsets.UTF_8));
        JsonNode status = ok(get("/api/status").session(editor.session()));
        assertEquals(0, status.path("uncommitted").size(), "nothing was written");
        // the affected packages: every package of SDTMIG, of every family
        List<String> affected = new ArrayList<>();
        w.path("affected").forEach(p -> affected.add(p.path("file").asString()));
        assertEquals(9, affected.size(), affected.toString());
        assertTrue(affected.stream().allMatch(f -> f.contains("-sdtmig-")), affected.toString());
    }


    @Test
    void anEditReproducesTheHouseFormatAndChangesOnlyTheEntrysLines() throws Exception
    {
        Session editor = editorOnBranch();
        JsonNode w = ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                write(editor, "ADaMIG", "[\"adam/adamig-{version}\"]", ADAMIG_FULL, "")));
        assertTrue(w.path("changed").asBoolean());
        // the branch's file lacked the 1-3 row: re-adding it gives the corpus's own bytes back
        assertEquals(fixtureStandards(),
                Files.readString(standardsFileOf(editor), StandardCharsets.UTF_8));
        assertEquals(1, w.path("affected").size(), w.toString());
        JsonNode adam = w.path("affected").get(0);
        assertEquals("rules-cdisc-adamig-1-3.json", adam.path("file").asString());
        assertEquals("sdtmig/3-4", adam.path("standards").get(1).path("id").asString());
        assertEquals("companion", adam.path("standards").get(1).path("role").asString());
        assertTrue(adam.path("uncommitted").asBoolean());
        JsonNode status = ok(get("/api/status").session(editor.session()));
        assertEquals(PackageFixtures.STANDARDS,
                status.path("uncommitted").get(0).path("path").asString(), status.toString());
    }


    /**
     * Lane-2 review L2: another entry hand-edited into a shape the form cannot read (a non-array
     * {@code primary}) but the corpus's reader loads — the write is stored and answered with its
     * affected packages, never a 500 after the file was written (whose retry would be 409 STALE).
     */
    @Test
    void anotherEntryTheFormCannotReadDoesNotFailAStoredWrite() throws Exception
    {
        Session editor = editorOnBranch();
        save(editor, PackageFixtures.CHECK_0014,
                PackageFixtures.fixture().get(PackageFixtures.CHECK_0014));
        Path file = standardsFileOf(editor);
        String text = Files.readString(file, StandardCharsets.UTF_8);
        String handEdited = text.replace("\"primary\": [\"sendig/{version}\"]",
                "\"primary\": \"sendig/{version}\"");
        assertNotEquals(text, handEdited, "the fixture's SENDIG entry");
        Files.writeString(file, handEdited, StandardCharsets.UTF_8);
        JsonNode w = ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                write(editor, "ADaMIG", "[\"adam/adamig-{version}\"]", ADAMIG_FULL, "")));
        assertTrue(w.path("changed").asBoolean());
        assertEquals("rules-cdisc-adamig-1-3.json",
                w.path("affected").get(0).path("file").asString(), w.toString());
        assertTrue(Files.readString(file, StandardCharsets.UTF_8)
                .contains("\"primary\": \"sendig/{version}\""), "the hand edit is kept");
    }


    /** Lane-2 review NIT: the header's lists are capped, {@code excluded} included. */
    @Test
    void theSummaryCapsEveryList()
    {
        List<String> excluded = new ArrayList<>();
        for (int i = 0; i < PackageController.SUMMARY_LIST_MAX + 10; i++)
        {
            excluded.add("rules-draft-x-" + i + ".json");
        }
        Dtos.ExportSummary summary = PackageController.summary(new ExportReport(ExportReport.DONE,
                null, null, List.of(), excluded, Map.of(), List.of(), List.of(), 1));
        assertEquals(PackageController.SUMMARY_LIST_MAX, summary.excluded().size());
        assertEquals(PackageController.SUMMARY_LIST_MAX + 10, summary.excludedCount());
    }


    /**
     * Lane-2 review NIT: a worker that reports a valid export but leaves no zip is the server's
     * failure, not "0 problems" in the selection.
     */
    @Test
    void aValidReportWithoutAZipIsAnAbortedExportNotAnInvalidOne()
    {
        ExportReport valid = new ExportReport(ExportReport.DONE, null, null, List.of(), List.of(),
                Map.of(), List.of(), List.of(), 1);
        EditorException e = assertThrows(EditorException.class, () -> PackageController
                .answer(valid, null, "rules-x.zip", new MockHttpServletResponse()));
        assertEquals("EXPORT_ABORTED", e.code());
        assertEquals(503, e.status().value());
        assertFalse(e.getMessage().contains("0 problems"), e.getMessage());
    }


    @Test
    void aNewStandardIsAppendedWithOnlyItsLinesAndTheNotesKept() throws Exception
    {
        Session editor = editorOnBranch();
        String old = PackageFixtures.olderStandards(fixtureStandards());
        ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(), write(editor,
                "SDTMIG-AP", "[\"sdtmig/ap-{version}\"]", "{\"1-0\":[\"sdtmig/3-4\"]}", "")));
        String now = Files.readString(standardsFileOf(editor), StandardCharsets.UTF_8);
        // the last entry's closing brace gains its comma; the new entry's lines follow it
        String tail = "    }\n  }\n}\n";
        assertTrue(old.endsWith(tail), old);
        String expected = old.substring(0, old.length() - tail.length()) + "    },\n"
                + "    \"SDTMIG-AP\": {\n" + "      \"primary\": [\"sdtmig/ap-{version}\"],\n"
                + "      \"companionByVersion\": {\n" + "        \"1-0\": [\"sdtmig/3-4\"]\n"
                + "      }\n" + "    }\n  }\n}\n";
        assertEquals(expected, now);
        assertEquals(count(old, "\"_note\""), count(now, "\"_note\""));
        assertTrue(now.startsWith("{\n  \"_about\": [\n    \"Which CDISC Library standards"));
    }


    private static int count(String aText, String aWord)
    {
        return aText.split(java.util.regex.Pattern.quote(aWord), -1).length - 1;
    }


    @Test
    void aMovedBlobOrHeadIsStale() throws Exception
    {
        Session editor = editorOnBranch();
        String body = write(editor, "SDTMIG", "[\"sdtmig/{version}\"]", null, "");
        assertEquals("STALE",
                refused(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                        body.replaceFirst("\"blob\":\"[0-9a-f]+\"", "\"blob\":\"0000\"")), 409)
                                .path("code").asString());
        assertEquals("STALE",
                refused(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                        body.replaceFirst("\"head\":\"[0-9a-f]+\"", "\"head\":\"0000\"")), 409)
                                .path("code").asString());
    }


    @Test
    void createRefusesAnExistingPackageAndAFamilyTheViewLacks() throws Exception
    {
        Session editor = editorOnBranch();
        for (String version : new String[]
        {
                "3.4", "3-4"
        })
        {
            JsonNode exists = refused(json(put("/api/packages/standards"), editor.session(),
                    editor.csrf(),
                    write(editor, "SDTMIG", "[\"sdtmig/{version}\"]", null,
                            ",\"create\":{\"family\":\"COREJ\",\"version\":\"" + version + "\"}")),
                    409);
            assertEquals("PACKAGE_EXISTS", exists.path("code").asString(), version);
            assertEquals("rules-corej-sdtmig-3-4.json", exists.path("file").asString());
        }
        JsonNode family = refused(json(put("/api/packages/standards"), editor.session(),
                editor.csrf(), write(editor, "SDTMIG", "[\"sdtmig/{version}\"]", null,
                        ",\"create\":{\"family\":\"FDA\",\"version\":\"3.4\"}")),
                400);
        assertEquals("PACKAGE_INVALID", family.path("code").asString());
        assertEquals("UNKNOWN_FAMILY", family.path("problems").get(0).path("code").asString());
        JsonNode created = ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                write(editor, "SDTMIG", "[\"sdtmig/{version}\"]", null,
                        ",\"create\":{\"family\":\"COREJ\",\"version\":\"3.5\"}")));
        JsonNode first = created.path("affected").get(0);
        assertEquals("rules-corej-sdtmig-3-5.json", first.path("file").asString());
        assertEquals(0, first.path("ruleCount").asInt());
        assertEquals("sdtmig/3-5", first.path("standards").get(0).path("id").asString());
        assertFalse(created.path("changed").asBoolean(), "SDTMIG's entry covers 3.5 already");
    }


    @Test
    void anEntryThePackagingCannotLoadIsRefused() throws Exception
    {
        Session editor = editorOnBranch();
        for (String[] bad : new String[][]
        {
                {
                        "SDTMIG", "[\"not a token\"]", null
                },
                {
                        "SDTMIG", "[]", null
                },
                {
                        "ADaMIG", "[\"adam/adamig-{version}\"]", "{\"1.3\":[\"sdtmig/3-4\"]}"
                },
                {
                        "_about", "[\"sdtmig/{version}\"]", null
                }
        })
        {
            JsonNode e = refused(json(put("/api/packages/standards"), editor.session(),
                    editor.csrf(), write(editor, bad[0], bad[1], bad[2], "")), 400);
            assertEquals("PACKAGE_INVALID", e.path("code").asString(), bad[1]);
            assertEquals("STANDARDS_ENTRY", e.path("problems").get(0).path("code").asString());
        }
        assertFalse(Files.exists(standardsFileOf(editor)), "no workspace was even made");
    }


    @Test
    void readOnlyAndAnonymousMayNotWriteTheStandards() throws Exception
    {
        Session reader = session(false);
        String body = "{" + stamp(reader) + ",\"blob\":null,\"standard\":\"SDTMIG\","
                + "\"primary\":[\"sdtmig/{version}\"]}";
        assertEquals("READ_ONLY",
                refused(json(put("/api/packages/standards"), reader.session(), reader.csrf(), body),
                        403).path("code").asString());
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        MockHttpSession nobody = new MockHttpSession();
        assertEquals("UNAUTHENTICATED", refused(json(put("/api/packages/standards"), nobody,
                ApiTestSupport.csrf(mvc, nobody), body), 401).path("code").asString());
    }


    @Test
    void theGenericSaveAndReadKeepRefusingTheStandardsFile() throws Exception
    {
        Session editor = editorOnBranch();
        JsonNode e = refused(json(put("/api/files/content"), editor.session(), editor.csrf(),
                "{\"path\":\"" + PackageFixtures.STANDARDS + "\",\"content\":\"{}\","
                        + stamp(editor) + ",\"blob\":null}"),
                400);
        assertEquals("BAD_PATH", e.path("code").asString());
        assertEquals("BAD_PATH",
                refused(get("/api/files/content").param("path", PackageFixtures.STANDARDS)
                        .session(editor.session()), 400).path("code").asString());
        assertFalse(Files.exists(standardsFileOf(editor)), "nothing was written");
    }


    @Test
    void discardRestoresAndCommitStagesTheStandardsFile() throws Exception
    {
        Session editor = editorOnBranch();
        String old = PackageFixtures.olderStandards(fixtureStandards());
        ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                write(editor, "ADaMIG", "[\"adam/adamig-{version}\"]", ADAMIG_FULL, "")));
        JsonNode discarded = ok(json(post("/api/discard"), editor.session(), editor.csrf(),
                "{" + stamp(editor) + ",\"paths\":[\"" + PackageFixtures.STANDARDS + "\"]}"));
        assertEquals(PackageFixtures.STANDARDS,
                discarded.path("discarded").get(0).path("path").asString());
        assertEquals(old, Files.readString(standardsFileOf(editor), StandardCharsets.UTF_8));

        ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(),
                write(editor, "ADaMIG", "[\"adam/adamig-{version}\"]", ADAMIG_FULL, "")));
        String headBefore = ok(get("/api/status").session(editor.session())).path("head")
                .asString();
        ok(json(post("/api/commit"), editor.session(), editor.csrf(),
                "{\"message\":\"declare the ADaMIG 1.3 companion\"," + stamp(editor) + "}"));
        JsonNode status = ok(get("/api/status").session(editor.session()));
        assertNotEquals(headBefore, status.path("head").asString());
        assertEquals(0, status.path("uncommitted").size(), status.toString());
        JsonNode listing = ok(get("/api/packages").session(editor.session()));
        JsonNode adam = find(listing, "rules-cdisc-adamig-1-3.json");
        assertEquals(2, adam.path("standards").size(), "HEAD declares the companion now");
        assertFalse(adam.path("uncommitted").asBoolean());
    }


    @Test
    void theTemplateNamesThePackageOfANewRule() throws Exception
    {
        Session editor = editorOnBranch();
        JsonNode t = ok(get("/api/templates/rule").param("id", "COREJ-SDTM-0950")
                .param("standard", "SDTMIG").param("version", "3.5").session(editor.session()));
        String text = t.path("checkText").asString();
        assertTrue(text.contains("  - Name: \"SDTMIG\"\n    Version: \"3.5\"\n"), text);
        assertEquals(List.of(new StandardVersion("SDTMIG", "3.5")),
                AuthoredRuleAssembler.standardsOf(AuthoredRuleAssembler.readYamlTree(text)));
        JsonNode tig = ok(get("/api/templates/rule").param("id", "DRAFT-000950")
                .param("standard", "TIG-SDTM").param("version", "1.0").session(editor.session()));
        assertEquals(List.of(new StandardVersion("TIG-SDTM", "1.0")),
                AuthoredRuleAssembler.standardsOf(
                        AuthoredRuleAssembler.readYamlTree(tig.path("checkText").asString())),
                "a TIG leg package: Name TIG, the leg in Substandard");
        for (Map<String, String> bad : List.of(Map.of("standard", "SDTMIG"),
                Map.of("version", "3.5"), Map.of("standard", "SDTM\"IG", "version", "3.5"),
                Map.of("standard", "SDTMIG", "version", "3.5\n")))
        {
            var r = get("/api/templates/rule").param("id", "COREJ-SDTM-0951")
                    .session(editor.session());
            bad.forEach(r::param);
            assertEquals("BAD_REQUEST", refused(r, 400).path("code").asString(), bad.toString());
        }
        // without the pair the template is the general one, unchanged
        assertEquals(
                net.cumba.corej.authoring.RuleTemplates.general("COREJ-SDTM-0952",
                        net.cumba.corej.authoring.CorpusLicenseText
                                .parse(PackageFixtures.fixture().get(TemplateController.LICENSE))),
                ok(get("/api/templates/rule").param("id", "COREJ-SDTM-0952")
                        .session(editor.session())).path("checkText").asString());
    }


    /**
     * Q43 review lane 3 (LOW2): {@link PackageController#idFamilies(CorpusAnalysisIndex.Index)} on
     * a built index — a file maps to the family of the id it names, not of its name: a check whose
     * id moved to another family, a docs sidecar by its {@code Core}, and {@code ""} for a file
     * that does not parse.
     */
    @Test
    void idFamiliesMapEachFileToTheFamilyOfTheIdItNames() throws Exception
    {
        String moved = CorpusLayout.checkPath("COREJ", "COREJ-SDTM-0950");
        String movedDocs = CorpusLayout.docsPath("COREJ", "COREJ-SDTM-0951");
        String broken = CorpusLayout.checkPath("FDA", "FDA-SD9999");
        String cdisc = PackageFixtures.fixture().get("rules-src/checks/CDISC/CDISC-CG0027.yaml");
        MapSource source = new MapSource(PackageFixtures.fixture())
                .put(moved, cdisc.replace("CDISC-CG0027", "CDISC-CG9950"))
                .put(CorpusLayout.checkPath("COREJ", "COREJ-SDTM-0951"),
                        cdisc.replace("CDISC-CG0027", "COREJ-SDTM-0951"))
                .put(movedDocs,
                        PackageFixtures.fixture().get(PackageFixtures.DOCS_0014)
                                .replace("COREJ-SDTM-0014", "CDISC-CG9960"))
                .put(broken, "Core: [\n");
        Map<String, String> families = PackageController.idFamilies(index
                .of(new Access.View(source, source, "main", "q43-id-families", false, Map::of)));
        assertEquals("CDISC", families.get(moved), "a check whose id left its family");
        assertEquals("CDISC", families.get(movedDocs), "a docs sidecar by its Core");
        assertEquals("", families.get(broken), "a file that does not parse");
        assertEquals("COREJ", families.get(PackageFixtures.CHECK_0014));
        assertEquals("COREJ", families.get(PackageFixtures.DOCS_0014));
        assertEquals("CDISC", families.get("rules-src/checks/CDISC/CDISC-CG0027.yaml"));
    }


    /**
     * Q43 review lane 3 (LOW2): with a working index the export's input holds a selected family's
     * files and NOT a file of an unrelated family — the null-index fallback (every family directory
     * copied) would pass the end-to-end export tests, so this pins the selective copy through the
     * controller's own {@code idFamilies} of the view.
     */
    @Test
    void withAWorkingIndexAnUnrelatedFamilysFileIsNotCopiedForTheExport() throws Exception
    {
        MapSource source = new MapSource(PackageFixtures.fixture());
        CorpusAnalysisIndex.Request request = CorpusAnalysisIndex
                .prepare(new Access.View(source, source, "main", "q43-copy", false, Map::of));
        RunService.PreparedExport prepared = runs.prepareExport(request.source(),
                List.of(new ExportJob.PackageRef("CDISC", "SDTMIG", "3.4")), false,
                controller.idFamilies(request));
        try
        {
            Path input = Path.of(prepared.job().inputRoot());
            assertTrue(
                    Files.isRegularFile(input.resolve("rules-src/checks/CDISC/CDISC-CG0027.yaml")),
                    "a selected family's check is copied");
            assertFalse(Files.exists(input.resolve(PackageFixtures.CHECK_0014)),
                    "an unrelated family's check is copied: the index-less fallback");
            assertFalse(Files.exists(input.resolve(PackageFixtures.DOCS_0014)),
                    "an unrelated family's docs sidecar is copied: the index-less fallback");
        }
        finally
        {
            FileSystemUtils.deleteRecursively(prepared.scratch());
        }
    }
}
