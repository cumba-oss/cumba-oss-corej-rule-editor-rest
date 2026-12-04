package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.account;
import static net.cumba.corej.editor.web.ApiTestSupport.body;
import static net.cumba.corej.editor.web.ApiTestSupport.csrf;
import static net.cumba.corej.editor.web.ApiTestSupport.json;
import static net.cumba.corej.editor.web.ApiTestSupport.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.authoring.CorpusLicenseText;
import net.cumba.corej.authoring.RuleTemplates;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.testing.FakeForge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

/**
 * PLAN-feature-rule-editor-add-rule-action test 3: the new-rule template endpoint checks a typed id
 * — its family's grammar (no suffix on a COREJ id, every publisher shape the corpus holds), the
 * view's check, docs and scenario trees, the client's open tabs — and warns, never refuses, when
 * the id is named in a register, the documentation or the test sources. A tag view and a read-only
 * session get no template. The strip endpoint answers the authoring API's strip.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
class TemplateApiTest
{

    private static final AtomicInteger BRANCHES = new AtomicInteger();

    /** An id the branch's register names, and nothing else. */
    private static final String RETIRED = "COREJ-SDTM-0042";

    /** A rule the branch has as a check file. */
    private static final String TAKEN = "COREJ-SDTM-0100";

    /** The fixture branch's {@code rules-src/LICENSE}: a licence of no real corpus. */
    private static final String LICENSE_TEXT = """
            The rule corpus in this directory is Copyright (C) 2030 Example Holder.

            It is free software under the Example Licence
            (see the Example Foundation)
            (SPDX-License-Identifier: MIT).
            """;

    /** {@link #LICENSE_TEXT} parsed, as the template reads it from the branch. */
    private static final CorpusLicenseText LICENSE = CorpusLicenseText.parse(LICENSE_TEXT);

    /** The header a new rule's files open with on the fixture branch. */
    private static final String HEADER = "# Copyright (C) 2030 Example Holder\n"
            + "# SPDX-License-Identifier: MIT\n";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-templates").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    private JsonNode ok(MockHttpServletRequestBuilder aRequest) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }


    private JsonNode refused(MockHttpServletRequestBuilder aRequest, int aStatus) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(aStatus, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }


    private static String stamp(JsonNode aStatus)
    {
        return "\"branch\":\"" + aStatus.path("branch").asString() + "\",\"head\":\""
                + aStatus.path("head").asString() + "\"";
    }

    /** A session looking at a branch of its own fixture files. */
    private record Looking(MockHttpSession session, String csrf, String branch)
    {
    }

    /**
     * A branch whose register names {@link #RETIRED} (and {@code COREJ-SDTM-0050-A} only), whose
     * documentation names bare CDISC ids, with checks of {@link #TAKEN} and {@code PMDA-AD0007-A},
     * a docs sidecar alone for {@code FDA-SD0003} and a scenario directory alone for
     * {@code PMDA-AD0002}; a session of {@code aWrite} looking at it.
     */
    private Looking onFixtureBranch(boolean aWrite) throws Exception
    {
        return onBranch(aWrite, Map.of(TemplateController.LICENSE, LICENSE_TEXT,
                "registers/retired-ids.tsv",
                "id\treason\n" + RETIRED + "\tretired 2026-11\n"
                        + "COREJ-SDTM-0042-A\tnot an id of ours\n",
                "documentation/notes.md", "The full stop is no part of COREJ-SDTM-0043.\n",
                "registers/siblings.tsv", "id\nCOREJ-SDTM-0050-A\n",
                "documentation/publisher-notes.md",
                "CG0570 was retired; see SEND-0119 and AD0042-B. PMDA-AD0043 and "
                        + "COREJ-SEND-0044 name no CDISC rule, nor does XCG0045.\n",
                CorpusLayout.checkPath("COREJ", TAKEN), HEADER + "Core:\n  Id: \"" + TAKEN + "\"\n",
                CorpusLayout.checkPath("PMDA", "PMDA-AD0007-A"),
                HEADER + "Core:\n  Id: \"PMDA-AD0007-A\"\n",
                CorpusLayout.docsPath("FDA", "FDA-SD0003"),
                HEADER + "Core: \"FDA-SD0003\"\nCitations:\n",
                CorpusLayout.scenarioDir("PMDA", "PMDA-AD0002") + "/invalid.cdt", "#!RuleTest\n"));
    }


    /**
     * A new branch with {@code aFiles} (over the seed's current HEAD, which may be an earlier
     * fixture branch); a session of {@code aWrite} on it.
     */
    private Looking onBranch(boolean aWrite, Map<String, String> aFiles) throws Exception
    {
        String branch = "templates-" + BRANCHES.incrementAndGet();
        ApiTestSupport.remote().commitAndPush(branch, aFiles, "template fixtures");
        return lookAt(branch, aWrite);
    }


    /** A session of {@code aWrite} switched to {@code aBranch}. */
    private Looking lookAt(String aBranch, boolean aWrite) throws Exception
    {
        MockHttpSession session = login(mvc, account(forge, aWrite, true));
        String csrf = csrf(mvc, session);
        ok(get("/api/branches").param("fetch", "true").session(session));
        JsonNode at = ok(get("/api/status").session(session));
        ok(json(post("/api/branches/switch"), session, csrf,
                "{\"name\":\"" + aBranch + "\",\"kind\":\"BRANCH\"," + stamp(at) + "}"));
        return new Looking(session, csrf, aBranch);
    }


    private static MockHttpServletRequestBuilder template(Looking aLooking, String aId,
            String... aOpenIds)
    {
        MockHttpServletRequestBuilder r = get("/api/templates/rule").param("id", aId)
                .session(aLooking.session());
        if (aOpenIds.length > 0)
        {
            r.param("openIds", aOpenIds);
        }
        return r;
    }


    @Test
    void aFreeIdGetsTheGeneralTemplateWithItsPaths() throws Exception
    {
        Looking editor = onFixtureBranch(true);
        JsonNode t = ok(template(editor, "COREJ-SDTM-0101"));
        assertEquals("COREJ", t.path("family").asString());
        assertEquals("rules-src/checks/COREJ/COREJ-SDTM-0101.yaml", t.path("checkPath").asString());
        assertEquals("rules-src/docs/COREJ/COREJ-SDTM-0101.yaml", t.path("docsPath").asString());
        assertEquals(CorpusLayout.SCENARIOS + "/corej/COREJ-SDTM-0101",
                t.path("scenarioDir").asString());
        assertEquals(RuleTemplates.general("COREJ-SDTM-0101", LICENSE),
                t.path("checkText").asString());
        assertEquals(RuleTemplates.generalDocs("COREJ-SDTM-0101", LICENSE),
                t.path("docsText").asString());
        assertTrue(
                t.path("checkText").asString().startsWith(HEADER)
                        && t.path("docsText").asString().startsWith(HEADER),
                "both files open with the branch's own licence header (PK-C2)");
        assertEquals(0, t.path("warnings").size(), t.toString());

        // every publisher shape the corpus holds, and a typed DRAFT id: nothing is minted
        for (String id : new String[]
        {
                "PMDA-AD0001B", "FDA-SD0002-A", "CDISC-SEND-0002.1", "DRAFT-000777"
        })
        {
            JsonNode other = ok(template(editor, id));
            assertTrue(other.path("checkText").asString().contains("  Id: \"" + id + "\"\n"), id);
        }
    }


    /**
     * A branch without {@code rules-src/LICENSE}, or with one that names no licence: the template
     * still comes, its files without a header, and a warning says why (PK-C2: the header is the
     * corpus's input, never a text of the authoring jar).
     */
    @Test
    void aBranchWithoutALicenceGetsHeaderlessFilesAndAWarning() throws Exception
    {
        String branch = "templates-" + BRANCHES.incrementAndGet();
        ApiTestSupport.remote().commitAndPush(branch,
                Map.of("documentation/none.md", "No licence here.\n"), "template fixtures");
        // the branch starts from the seed's HEAD, maybe a fixture branch that has the licence
        if (Files.exists(ApiTestSupport.remote().seedDir().resolve(TemplateController.LICENSE)))
        {
            ApiTestSupport.remote().seed().rm().addFilepattern(TemplateController.LICENSE).call();
            ApiTestSupport.remote().commitAndPush(branch, Map.of(), "no licence");
        }
        assertFalse(Files
                .exists(ApiTestSupport.remote().seedDir().resolve(TemplateController.LICENSE)));
        Looking bare = lookAt(branch, true);
        JsonNode t = ok(template(bare, "COREJ-SDTM-0105"));
        assertEquals(RuleTemplates.general("COREJ-SDTM-0105", null),
                t.path("checkText").asString());
        assertEquals(RuleTemplates.generalDocs("COREJ-SDTM-0105", null),
                t.path("docsText").asString());
        assertEquals(1, t.path("warnings").size(), t.toString());
        assertEquals("This branch has no rules-src/LICENSE: the new rule's files carry no licence"
                + " header.", t.path("warnings").get(0).asString());

        Looking reflowed = onBranch(true,
                Map.of(TemplateController.LICENSE, "Copyright (C) 2030 Example Holder.\n"));
        JsonNode r = ok(template(reflowed, "COREJ-SDTM-0106"));
        assertEquals(RuleTemplates.general("COREJ-SDTM-0106", null),
                r.path("checkText").asString());
        assertTrue(
                r.path("warnings").get(0).asString().startsWith(
                        "rules-src/LICENSE cannot be read as a licence (LICENSE line 5"),
                r.toString());
    }


    @Test
    void aMalformedIdIsRefusedNamingTheRuleAndItsReason() throws Exception
    {
        Looking editor = onFixtureBranch(true);
        JsonNode e = refused(template(editor, "COREJ-SDTM-0009-A"), 400);
        assertEquals("BAD_REQUEST", e.path("code").asString());
        assertEquals("COREJ-SDTM-0009-A: COREJ ids have no suffix", e.path("detail").asString());
        assertEquals("BAD_REQUEST",
                refused(template(editor, "OTHER-0001"), 400).path("code").asString());
    }


    @Test
    void anIdTheViewHasOrTheClientHoldsOpenIsRefused() throws Exception
    {
        Looking editor = onFixtureBranch(true);
        for (String id : new String[]
        {
                TAKEN, "FDA-SD0003", "PMDA-AD0002"
        })
        {
            assertEquals("RULE_EXISTS", refused(template(editor, id), 409).path("code").asString(),
                    id);
        }
        JsonNode open = refused(
                template(editor, "COREJ-SDTM-0102", "COREJ-SDTM-0005", "COREJ-SDTM-0102"), 409);
        assertEquals("RULE_EXISTS", open.path("code").asString());
        assertTrue(open.path("detail").asString().contains("unsaved tab"), open.toString());
        ok(template(editor, "COREJ-SDTM-0102", "COREJ-SDTM-0005"));
    }


    @Test
    void anIdNamedElsewhereInTheCorpusIsAWarningNeverARefusal() throws Exception
    {
        Looking editor = onFixtureBranch(true);
        JsonNode t = ok(template(editor, RETIRED));
        assertEquals(1, t.path("warnings").size(), t.toString());
        assertEquals(
                "This id is named in 1 corpus file (first: registers/retired-ids.tsv); it may "
                        + "be a retired or reserved id. Check your id registry before using it.",
                t.path("warnings").get(0).asString());
        // the full stop of a sentence is not part of the id
        assertEquals(1, ok(template(editor, "COREJ-SDTM-0043")).path("warnings").size());
        // an id is matched whole: COREJ-SDTM-0042-A names no COREJ-SDTM-0004 and no -0042 twice
        assertEquals(0, ok(template(editor, "COREJ-SDTM-0004")).path("warnings").size());
    }


    @Test
    void aForeignCodeAndADashTwinOfAnExistingCheckAreWarnings() throws Exception
    {
        // RV-P31 L5: the fixture branch has the check PMDA-AD0007-A
        Looking editor = onFixtureBranch(true);
        JsonNode foreign = ok(template(editor, "CDISC-SD0001"));
        assertEquals(1, foreign.path("warnings").size(), foreign.toString());
        assertEquals("CDISC ids use the codes AD, CG, SEND; SD is none of them.",
                foreign.path("warnings").get(0).asString());
        JsonNode twin = ok(template(editor, "PMDA-AD0007A"));
        assertEquals(1, twin.path("warnings").size(), twin.toString());
        assertEquals(
                "PMDA-AD0007A differs from the existing PMDA-AD0007-A only by dashes: it may "
                        + "be the same rule written another way.",
                twin.path("warnings").get(0).asString());
    }


    @Test
    void aSiblingNamesNotTheIdItExtends() throws Exception
    {
        // RV-P31 L4: the register names COREJ-SDTM-0050-A only, and nothing else names -0050, so
        // a matcher that stopped at the four digits (the corpus lint's COREJ-[A-Z]+-\d{4}) warns
        Looking editor = onFixtureBranch(true);
        JsonNode t = ok(template(editor, "COREJ-SDTM-0050"));
        assertEquals(0, t.path("warnings").size(), t.toString());
    }


    @Test
    void aBarePublisherIdNamesItsCdiscRule() throws Exception
    {
        // RV-P31 L3: the registers name most CDISC ids bare
        Looking editor = onFixtureBranch(true);
        for (String id : new String[]
        {
                "CDISC-CG0570", "CDISC-SEND-0119", "CDISC-AD0042-B"
        })
        {
            JsonNode t = ok(template(editor, id));
            assertEquals(1, t.path("warnings").size(), id + ": " + t);
            assertTrue(t.path("warnings").get(0).asString()
                    .contains("(first: documentation/publisher-notes.md)"), t.toString());
        }
        // a family's own prefix, another id's tail, a letter before: no bare CDISC name
        for (String id : new String[]
        {
                "CDISC-AD0043", "CDISC-SEND-0044", "CDISC-CG0045", "CDISC-AD0042"
        })
        {
            assertEquals(0, ok(template(editor, id)).path("warnings").size(), id);
        }
    }


    @Test
    void aTagViewAndAReadOnlySessionGetNoTemplate() throws Exception
    {
        Looking reader = onFixtureBranch(false);
        assertEquals("READ_ONLY",
                refused(template(reader, "COREJ-SDTM-0103"), 403).path("code").asString());

        Looking editor = onFixtureBranch(true);
        String tag = "t-" + editor.branch();
        ApiTestSupport.remote().tagAndPush(tag, editor.branch(), false);
        ok(get("/api/branches").param("fetch", "true").session(editor.session()));
        JsonNode at = ok(get("/api/status").session(editor.session()));
        ok(json(post("/api/branches/switch"), editor.session(), editor.csrf(),
                "{\"name\":\"" + tag + "\",\"kind\":\"TAG\"," + stamp(at) + "}"));
        assertEquals("TAG_VIEW",
                refused(template(editor, "COREJ-SDTM-0103"), 409).path("code").asString());
    }


    @Test
    void theStripAnswersTheAuthoringStrip() throws Exception
    {
        Looking editor = onFixtureBranch(true);
        String text = RuleTemplates.general("COREJ-SDTM-0104", LICENSE);
        JsonNode s = ok(json(post("/api/templates/strip"), editor.session(), editor.csrf(),
                ApiTestSupport.JSON.writeValueAsString(Map.of("text", text))));
        RuleTemplates.Stripped expected = RuleTemplates.strip(text);
        assertEquals(expected.text(), s.path("text").asString());
        assertEquals(expected.removed(), s.path("removed").asInt());
        assertTrue(expected.removed() > 80, "the template's empty leaves: " + expected.removed());
        assertEquals("BAD_REQUEST",
                refused(json(post("/api/templates/strip"), editor.session(), editor.csrf(), "{}"),
                        400).path("code").asString());
    }
}
