package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.CSRF_HEADER;
import static net.cumba.corej.editor.web.ApiTestSupport.JSON;
import static net.cumba.corej.editor.web.ApiTestSupport.json;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.run.PoolFill;
import net.cumba.corej.editor.run.RunService;
import net.cumba.corej.editor.testing.PackageFixtures;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * PLAN-feature-rule-editor-packaging P3 (RV-Q42-Q43 M1): the export of a branch equals the release
 * tree the CORPUS DRIVER generated from the same files — {@code packages.json}, the package files
 * and {@code LICENSE} byte for byte, {@code source/} excluded by name (PK-C8) — the uncommitted
 * overlay included: the branch holds three fixture files older, the test saves them as an editor
 * would, so an export that ignored the overlay could not match. The golden carries a synthetic
 * post-baseline id-map row (PK-C9). Read-only sessions and anonymous callers export too (PK-Q5,
 * PK-C7); a selection the build would refuse is {@code 400 PACKAGE_INVALID} with its problems.
 */
class PackageExportTest extends PackageApiSupport
{

    @Autowired
    private AnonymousClone anonymous;

    @Autowired
    private RunService runs;

    /** Every package of the golden's full tree, as the export selects it. */
    private static String selection(boolean anIncludeDraft, String... someExtra)
    {
        JsonNode manifest = JSON
                .readTree(new String(PackageFixtures.tree("expected-full").get("packages.json"),
                        StandardCharsets.UTF_8));
        List<String> refs = new ArrayList<>();
        for (JsonNode p : manifest.path("packages"))
        {
            refs.add("{\"family\":\"" + p.path("family").asString() + "\",\"standard\":\""
                    + p.path("standard").asString() + "\",\"version\":\""
                    + p.path("version").asString() + "\"}");
        }
        refs.addAll(List.of(someExtra));
        return "{\"packages\":[" + String.join(",", refs) + "],\"includeDraft\":" + anIncludeDraft
                + "}";
    }


    private MvcResult export(@Nullable Session aSession, String aBody) throws Exception
    {
        MockHttpSession session = aSession == null ? new MockHttpSession() : aSession.session();
        String csrf = aSession == null ? ApiTestSupport.csrf(mvc, session) : aSession.csrf();
        return mvc.perform(post("/api/packages/export").session(session).header(CSRF_HEADER, csrf)
                .contentType(MediaType.APPLICATION_JSON).content(aBody)).andReturn();
    }


    private static Map<String, byte[]> zip(MvcResult aResult) throws Exception
    {
        assertEquals(200, aResult.getResponse().getStatus(),
                aResult.getResponse().getContentAsString());
        assertEquals("application/zip", aResult.getResponse().getContentType());
        return PackageFixtures.unzip(aResult.getResponse().getContentAsByteArray());
    }


    /** The zip equals the golden tree: the same files, each byte for byte. */
    private static void assertGolden(String aTree, Map<String, byte[]> aZip)
    {
        Map<String, byte[]> golden = PackageFixtures.tree(aTree);
        assertEquals(golden.keySet(), aZip.keySet(), "the files of " + aTree);
        for (Map.Entry<String, byte[]> e : golden.entrySet())
        {
            assertArrayEquals(e.getValue(), aZip.get(e.getKey()),
                    () -> e.getKey() + " differs from " + aTree + ":\n"
                            + new String(aZip.get(e.getKey()), StandardCharsets.UTF_8));
        }
    }


    /** An editor on the branch with the overlay saved: the fixture, partly uncommitted. */
    private Session editorWithTheOverlay() throws Exception
    {
        Session editor = editorOnBranch();
        Map<String, String> fixture = PackageFixtures.fixture();
        save(editor, PackageFixtures.CHECK_0014, fixture.get(PackageFixtures.CHECK_0014));
        save(editor, PackageFixtures.DOCS_0014, fixture.get(PackageFixtures.DOCS_0014));
        JsonNode listing = ok(get("/api/packages").session(editor.session()));
        ok(json(put("/api/packages/standards"), editor.session(), editor.csrf(), "{" + stamp(editor)
                + ",\"blob\":\"" + listing.path("standardsBlob").asString()
                + "\",\"standard\":\"ADaMIG\",\"primary\":[\"adam/adamig-{version}\"],"
                + "\"companionByVersion\":{\"1-0\":[\"sdtmig/3-1-2\"],\"1-1\":[\"sdtmig/3-2\"],"
                + "\"1-2\":[\"sdtmig/3-3\"],\"1-3\":[\"sdtmig/3-4\"]}}"));
        JsonNode status = ok(get("/api/status").session(editor.session()));
        Set<String> uncommitted = new TreeSet<>();
        status.path("uncommitted").forEach(f -> uncommitted.add(f.path("path").asString()));
        assertEquals(new TreeSet<>(PackageFixtures.OVERLAY), uncommitted);
        return editor;
    }


    @Test
    void anEditorsExportWithItsOverlayEqualsTheCorpusDriversTrees() throws Exception
    {
        Session editor = editorWithTheOverlay();
        MvcResult release = export(editor, selection(false));
        assertGolden("expected-release", zip(release));
        String disposition = release.getResponse().getHeader("Content-Disposition");
        assertTrue(
                disposition != null && disposition
                        .startsWith("attachment; filename=\"rules-" + PackageFixtures.BRANCH + "-"),
                disposition);
        JsonNode summary = JSON
                .readTree(release.getResponse().getHeader(PackageController.EXPORT_REPORT_HEADER));
        assertEquals(7, summary.path("packages").asInt(), summary.toString());
        assertEquals(9, summary.path("rules").asInt(), summary.toString());
        assertEquals(
                List.of("rules-draft-sdtmig-3-2.json", "rules-draft-sdtmig-3-3.json",
                        "rules-draft-sdtmig-3-4.json"),
                JSON.convertValue(summary.path("excluded"), List.class));
        assertEquals(List.of("CDISC-AD0041"),
                JSON.convertValue(summary.path("parked"), List.class));
        assertEquals(1, summary.path("parkedCount").asInt());

        // PK-C9: the synthetic post-baseline row ships, in the manifest and the survivor's packages
        Map<String, byte[]> full = zip(export(editor, selection(true)));
        assertGolden("expected-full", full);
        JsonNode manifest = JSON
                .readTree(new String(full.get("packages.json"), StandardCharsets.UTF_8));
        assertEquals("COREJ-SDTM-0900",
                manifest.path("ruleIdMap").path("COREJ-SDTM-0899").path("survivor").asString());
        assertFalse(manifest.path("ruleIdMap").has("COREJ-SDTM-0898"), "a pre-baseline row");
        assertFalse(manifest.has("corpus"), "PK-C8: no corpus provenance");
    }


    /**
     * The sensitivity of the comparison to the overlay, live: the same branch WITHOUT the saved
     * files exports something else — so an export that read HEAD instead of the working tree could
     * not pass {@link #anEditorsExportWithItsOverlayEqualsTheCorpusDriversTrees}.
     */
    @Test
    void withoutTheOverlayTheBranchExportsSomethingElse() throws Exception
    {
        Session editor = editorOnBranch();
        Map<String, byte[]> zip = zip(export(editor, selection(false)));
        Map<String, byte[]> golden = PackageFixtures.tree("expected-release");
        assertEquals(golden.keySet(), zip.keySet());
        List<String> differing = new ArrayList<>();
        golden.forEach((file, bytes) ->
        {
            if (!java.util.Arrays.equals(bytes, zip.get(file)))
            {
                differing.add(file);
            }
        });
        // each overlay file shows: the standards row (the manifest, the ADaMIG package), 0014's
        // docs (its 3.2 / 3.3 packages), its 3.4 leg (the 3.4 package)
        assertEquals(List.of("packages.json", "rules-cdisc-adamig-1-3.json",
                "rules-corej-sdtmig-3-2.json", "rules-corej-sdtmig-3-3.json",
                "rules-corej-sdtmig-3-4.json"), differing);
    }


    @Test
    void anAnonymousCallerExportsTheSnapshot() throws Exception
    {
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        assertGolden("expected-release", zip(export(null, selection(false))));
    }


    @Test
    void aReadOnlySessionExportsItsView() throws Exception
    {
        assertGolden("expected-release", zip(export(session(false), selection(false))));
    }


    @Test
    void anExportTheBuildWouldRefuseIsPackageInvalidWithEveryProblem() throws Exception
    {
        Session editor = editorOnBranch();
        // a rule whose Standards entry names no package: it would silently leave it
        save(editor, "rules-src/checks/COREJ/COREJ-SDTM-0901.yaml",
                PackageFixtures.fixture().get("rules-src/checks/COREJ/COREJ-SDTM-0900.yaml")
                        .replace("COREJ-SDTM-0900", "COREJ-SDTM-0901")
                        .replace("    Version: \"3.4\"\n", ""));
        MvcResult r = export(editor, selection(false,
                "{\"family\":\"COREJ\",\"standard\":\"SDTMIG\",\"version\":\"9.9\"}"));
        assertEquals(400, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode e = JSON.readTree(r.getResponse().getContentAsString());
        assertEquals("PACKAGE_INVALID", e.path("code").asString());
        Set<String> codes = new TreeSet<>();
        e.path("problems").forEach(p -> codes.add(p.path("code").asString()));
        assertEquals(Set.of("INCOMPLETE_STANDARDS", "UNKNOWN_PACKAGE"), codes, e.toString());
        assertEquals(3, e.path("excluded").size(), "the report travels with the refusal");
        assertNotEquals("application/zip", r.getResponse().getContentType());

        JsonNode nothing = refused(json(post("/api/packages/export"), editor.session(),
                editor.csrf(), "{\"packages\":[{\"family\":\"DRAFT\",\"standard\":\"SDTMIG\","
                        + "\"version\":\"3.4\"}],\"includeDraft\":false}"),
                400);
        assertEquals("NOTHING_TO_EXPORT", nothing.path("problems").get(0).path("code").asString());
        assertEquals("rules-draft-sdtmig-3-4.json", nothing.path("excluded").get(0).asString());
    }


    /** The golden's packages of one family, as the export selects them. */
    private static String selectionOf(String aFamily)
    {
        JsonNode manifest = JSON
                .readTree(new String(PackageFixtures.tree("expected-full").get("packages.json"),
                        StandardCharsets.UTF_8));
        List<String> refs = new ArrayList<>();
        for (JsonNode p : manifest.path("packages"))
        {
            if (aFamily.equals(p.path("family").asString()))
            {
                refs.add("{\"family\":\"" + aFamily + "\",\"standard\":\""
                        + p.path("standard").asString() + "\",\"version\":\""
                        + p.path("version").asString() + "\"}");
            }
        }
        assertFalse(refs.isEmpty(), "the golden has " + aFamily + " packages");
        return "{\"packages\":[" + String.join(",", refs) + "],\"includeDraft\":false}";
    }


    /** The problem codes of a {@code 400 PACKAGE_INVALID} export. */
    private static Set<String> refusedCodes(MvcResult aResult) throws Exception
    {
        assertEquals(400, aResult.getResponse().getStatus(),
                "refused, not a silent " + aResult.getResponse().getStatus() + ": "
                        + aResult.getResponse().getContentType());
        JsonNode e = JSON.readTree(aResult.getResponse().getContentAsString());
        assertEquals("PACKAGE_INVALID", e.path("code").asString(), e.toString());
        Set<String> codes = new TreeSet<>();
        e.path("problems").forEach(p -> codes.add(p.path("code").asString()));
        return codes;
    }


    /**
     * Confirmation look on the Q43 lane-2 fold (MEDIUM): a package's members follow their
     * {@code Core.Id}, not their file's name or directory — an author who changes a check's id to
     * another family's without moving it (no save-time guard) leaves it in an UNSELECTED family's
     * directory under an unselected name. The export picks the files by the id the view's index
     * knows, so the worker sees it and refuses it ({@code FAMILY_DIRECTORY},
     * {@code RULE_FILE_NAME}) — never a 200 without the rule the corpus build would ship.
     */
    @Test
    void aRuleWhoseIdLeftItsFamilysDirectoryIsRefusedNotDropped() throws Exception
    {
        String cdisc = PackageFixtures.fixture().get("rules-src/checks/CDISC/CDISC-CG0027.yaml");
        Session editor = editorOnBranch();
        save(editor, "rules-src/checks/COREJ/COREJ-SDTM-0950.yaml",
                cdisc.replace("CDISC-CG0027", "CDISC-CG9950"));
        Set<String> codes = refusedCodes(export(editor, selectionOf("CDISC")));
        assertTrue(codes.containsAll(Set.of("FAMILY_DIRECTORY", "RULE_FILE_NAME")),
                codes.toString());
    }


    /** The same for a docs sidecar: picked by the id it names ({@code Core}), not its name. */
    @Test
    void aDocsSidecarWhoseIdLeftItsFamilysDirectoryIsRefusedNotDropped() throws Exception
    {
        Session editor = editorOnBranch();
        save(editor, PackageFixtures.DOCS_0014, PackageFixtures.fixture()
                .get(PackageFixtures.DOCS_0014).replace("COREJ-SDTM-0014", "CDISC-CG9960"));
        Set<String> codes = refusedCodes(export(editor, selectionOf("CDISC")));
        assertTrue(codes.containsAll(Set.of("FAMILY_DIRECTORY", "RULE_FILE_NAME")),
                codes.toString());
    }


    /** The same, for a check that repeats a selected rule's id from an unselected directory. */
    @Test
    void aDuplicateIdInAnotherFamilysDirectoryIsRefusedNotHidden() throws Exception
    {
        Session editor = editorOnBranch();
        save(editor, "rules-src/checks/COREJ/COREJ-SDTM-0951.yaml",
                PackageFixtures.fixture().get("rules-src/checks/CDISC/CDISC-CG0027.yaml"));
        Set<String> codes = refusedCodes(export(editor, selectionOf("CDISC")));
        assertTrue(codes.contains("DUPLICATE_RULE_ID"), codes.toString());
    }


    /**
     * Lane-2 review M1 (a): a full pool is {@code 503 RUN_BUSY} BEFORE the view's input is copied —
     * for a signed-in reader and for an anonymous caller. The scratch root's mtime is the witness:
     * preparing an export creates (and on a refusal deletes) {@code .runs/<uuid>}, which moves it;
     * a refusal that never prepared leaves it as set.
     */
    @Test
    void aFullPoolIsRunBusyBeforeTheInputIsCopied() throws Exception
    {
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        Session reader = session(false);
        Path scratchRoot = workspaces().resolve(".runs");
        FileTime set = FileTime.fromMillis(86_400_000L);
        for (boolean anon : new boolean[]
        {
                false, true
        })
        {
            Files.setLastModifiedTime(scratchRoot, set);
            MvcResult r;
            try (PoolFill _ = PoolFill.fill(runs, anon))
            {
                r = export(anon ? null : reader, selection(false));
            }
            assertEquals(503, r.getResponse().getStatus(), r.getResponse().getContentAsString());
            assertEquals("RUN_BUSY",
                    JSON.readTree(r.getResponse().getContentAsString()).path("code").asString());
            assertEquals(set, Files.getLastModifiedTime(scratchRoot),
                    (anon ? "anonymous" : "signed-in")
                            + ": RUN_BUSY came after a scratch tree was made");
        }
    }


    @Test
    void aMalformedSelectionIsRefusedBeforeAnyWorker() throws Exception
    {
        Session reader = session(false);
        for (String body : new String[]
        {
                "{\"includeDraft\":true}",
                "{\"packages\":[{\"family\":\"CDISC\",\"standard\":\"SDTMIG\"}]}",
                "{\"packages\":[null]}"
        })
        {
            assertEquals("BAD_REQUEST", refused(
                    json(post("/api/packages/export"), reader.session(), reader.csrf(), body), 400)
                            .path("code").asString(),
                    body);
        }
    }
}
