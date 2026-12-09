package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.body;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.EvictedSessions;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;

/**
 * §5.1.6 through the API: with {@code editor.anonymous.enabled=true} and a public repository, the
 * read endpoints serve the snapshot without a session — {@code GET /api/status} included, as the
 * snapshot's view with {@code anonymous: true}; nothing is ever written through them; and the mode
 * switches off when the repository turns private, the reads then answering
 * {@code 401 ANONYMOUS_READ_OFF} while the session-only surface keeps answering
 * {@code UNAUTHENTICATED} (PLAN-feature-rule-editor-anonymous-read-ui.md ANR-C7, ANR-C8). The mode
 * not configured at all answers {@code UNAUTHENTICATED} everywhere ({@code ApiTest}).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
class AnonymousApiTest
{

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-anon").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "true");
        aRegistry.add("editor.anonymous.searches-per-minute", () -> "4");
        aRegistry.add("editor.anonymous.max-search-results", () -> "1");
        // a real eviction for the status contract test: a user's third session ends their oldest
        aRegistry.add("editor.limits.max-sessions-per-user", () -> "2");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private AnonymousClone anonymous;

    @Autowired
    private EvictedSessions evicted;

    private final MockHttpSession session = new MockHttpSession();

    @Test
    void anonymousReadsServeTheSnapshotAndNothingElse() throws Exception
    {
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        mvc.perform(get("/api/info")).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymousRead").value(true));
        mvc.perform(get("/api/explorer")).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymous").value(true))
                .andExpect(jsonPath("$.branch").value("main"))
                .andExpect(jsonPath("$.families[0].rules[0].id").value(RemoteRepo.RULE_A))
                .andExpect(jsonPath("$.families[0].rules[0].marker").value("CLEAN"));
        mvc.perform(get("/api/files/content").param("path", RemoteRepo.CHECK_A))
                .andExpect(status().isOk()).andExpect(jsonPath("$.path").value(RemoteRepo.CHECK_A));
        mvc.perform(get("/api/files").param("path", "rules-src/docs/CDISC"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[0].name").value(RemoteRepo.RULE_A + ".yaml"));
        mvc.perform(get("/api/search").param("q", "aeterm")).andExpect(status().isOk())
                .andExpect(jsonPath("$.hits[0].id").value(RemoteRepo.RULE_B));
        // the engine catalogues are reads too (RV-O12-M-A M1: cdt-directives was missing)
        mvc.perform(get("/api/engine/functions")).andExpect(status().isOk());
        mvc.perform(get("/api/engine/cdt-directives")).andExpect(status().isOk())
                .andExpect(jsonPath("$.directives[0].name").value("#!RuleTest"));
        // the grid's text operations are reads too: served while anonymous read is on
        mvc.perform(post("/api/cdt/parse").header(ApiTestSupport.CSRF_HEADER, csrf())
                .session(session).contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":" + Json.write(RemoteRepo.SCENARIO_B_INVALID_TEXT) + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.datasets[0].name").value("AE"));
        mvc.perform(get("/api/files/content").param("path", "rules-src/checks/../pom.xml"))
                .andExpect(status().isBadRequest());

        // never written through, and the session-only surface stays closed
        MvcResult w = mvc.perform(put("/api/files/content").contentType(MediaType.APPLICATION_JSON)
                .content("{\"path\":\"" + RemoteRepo.CHECK_A + "\",\"content\":\"x\","
                        + "\"branch\":\"main\",\"head\":\"x\",\"blob\":null}"))
                .andReturn();
        assertEquals(403, w.getResponse().getStatus(), "no CSRF token: refused before anything");
        mvc.perform(get("/api/branches")).andExpect(status().isUnauthorized());
        // the new-rule template reads the view but needs edit mode: an anonymous viewer has none
        mvc.perform(get("/api/templates/rule").param("id", "COREJ-SDTM-0103"))
                .andExpect(status().isUnauthorized());

        // the repository turns private: the next refresh switches anonymous read off
        forge.setAnonymousVisibility(ForgeClient.Visibility.NOT_PUBLIC);
        anonymous.scheduledRefresh();
        mvc.perform(get("/api/info")).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymousRead").value(false));
        MvcResult closed = mvc.perform(get("/api/explorer")).andExpect(status().isUnauthorized())
                .andReturn();
        assertEquals("ANONYMOUS_READ_OFF", body(closed).path("code").asString(),
                "the mode went off, said as such (ANR-C8)");
        assertEquals("ANONYMOUS_READ_OFF", body(mvc.perform(get("/api/engine/cdt-directives"))
                .andExpect(status().isUnauthorized()).andReturn()).path("code").asString());
        assertEquals("ANONYMOUS_READ_OFF", body(
                mvc.perform(get("/api/status")).andExpect(status().isUnauthorized()).andReturn())
                        .path("code").asString());
        // ... and the POSTs too, decided before their body is read (security review M2)
        MvcResult closedPost = mvc
                .perform(post("/api/cdt/parse").header(ApiTestSupport.CSRF_HEADER, csrf())
                        .session(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\": [["))
                .andExpect(status().isUnauthorized()).andReturn();
        assertEquals("ANONYMOUS_READ_OFF", body(closedPost).path("code").asString());
        // ... while a signed-in user keeps reading: the shared store serves them on the probe of
        // their own token, whatever the anonymous mode does (test 9, the anonymous arm)
        MockHttpSession reader = ApiTestSupport.login(mvc, "rv", FakeForge.READ_TOKEN);
        mvc.perform(get("/api/explorer").session(reader)).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymous").value(false))
                .andExpect(jsonPath("$.families[0].rules[0].id").value(RemoteRepo.RULE_A));
        mvc.perform(get("/api/explorer")).andExpect(status().isUnauthorized());
    }


    @Test
    void anonymousStatusIsTheSnapshotsView() throws Exception
    {
        // ANR-C7: the view an anonymous client builds on, from the same endpoint a session reads
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        AnonymousClone.Snapshot snapshot = anonymous.snapshot().orElseThrow();
        MvcResult r = mvc.perform(get("/api/status")).andExpect(status().isOk()).andReturn();
        JsonNode st = body(r);
        assertEquals(snapshot.branch(), st.path("branch").asString());
        assertEquals(snapshot.branch(), st.path("defaultBranch").asString());
        assertEquals(snapshot.commit().name(), st.path("head").asString());
        assertTrue(st.path("readOnly").asBoolean());
        assertEquals(0, st.path("uncommitted").size());
        assertEquals(0, st.path("ignored").size());
        assertFalse(st.path("unpushed").path("unpushed").asBoolean(true), st.toString());
        assertEquals(0, st.path("unpushed").path("aheadCount").asInt(-1), st.toString());
        assertEquals("BRANCH", st.path("refKind").asString());
        assertFalse(st.path("workspace").asBoolean(true));
        assertTrue(st.path("anonymous").asBoolean(false), st.toString());

        // a session's status says anonymous: false ...
        MockHttpSession reader = ApiTestSupport.login(mvc, "rv", FakeForge.READ_TOKEN);
        mvc.perform(get("/api/status").session(reader)).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymous").value(false))
                .andExpect(jsonPath("$.workspace").value(false));
        // ... and once it expired (not evicted), its cookie no longer authenticates: the mode is
        // on, so the same request reads the anonymous snapshot - what a client holding a session
        // must take as the session lost (ANR-C10)
        String expiredId = reader.getId();
        reader.invalidate();
        mvc.perform(get("/api/status").with(staleCookie(expiredId))).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymous").value(true))
                .andExpect(jsonPath("$.branch").value(snapshot.branch()));
        mvc.perform(get("/api/explorer").with(staleCookie(expiredId))).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymous").value(true));
        // GET /api/session stays session-only
        mvc.perform(get("/api/session")).andExpect(status().isUnauthorized());
    }


    @Test
    void anEvictedCookieReadsTheAnonymousStatusAndLearnsTheEvictionFromTheSession() throws Exception
    {
        // review RV-ANR-CR M1: while the mode is on, a read endpoint answers an ended session's
        // cookie with the anonymous view and leaves the tombstone for GET /api/session
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        ApiTestSupport.Account author = ApiTestSupport.account(forge, false, false);
        MockHttpSession oldest = ApiTestSupport.login(mvc, author);
        String oldestId = oldest.getId();
        ApiTestSupport.login(mvc, author);
        ApiTestSupport.login(mvc, author); // the per-user cap of 2: the oldest is ended
        assertTrue(oldest.isInvalid(), "the session limit ended the oldest session");

        mvc.perform(get("/api/status").with(staleCookie(oldestId))).andExpect(status().isOk())
                .andExpect(jsonPath("$.anonymous").value(true));
        MvcResult told = mvc.perform(get("/api/session").with(staleCookie(oldestId)))
                .andExpect(status().isUnauthorized()).andReturn();
        assertEquals("SESSION_EVICTED", body(told).path("code").asString(),
                "the anonymous status read did not consume the tombstone");
        assertEquals("USER_LIMIT", body(told).path("reason").asString());
        assertEquals("UNAUTHENTICATED",
                code(mvc.perform(get("/api/session").with(staleCookie(oldestId)))), "told once");
    }


    @Test
    void configuredButOffTellsReadsFromSessionOnlyEndpoints() throws Exception
    {
        // ANR-C8: one method-aware matcher decides; the eviction answer keeps precedence
        forge.setAnonymousVisibility(ForgeClient.Visibility.NOT_PUBLIC);
        anonymous.refresh();
        try
        {
            assertFalse(anonymous.available());
            assertTrue(anonymous.configured());
            String token = csrf();
            assertEquals("ANONYMOUS_READ_OFF",
                    code(mvc.perform(get("/api/search").param("q", "x"))));
            assertEquals("ANONYMOUS_READ_OFF",
                    code(mvc.perform(post("/api/analyse").header(ApiTestSupport.CSRF_HEADER, token)
                            .session(session).contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))));
            // a session-only GET and POST: a login is what they need, whatever the mode does
            assertEquals("UNAUTHENTICATED", code(mvc.perform(get("/api/branches"))));
            assertEquals("UNAUTHENTICATED", code(mvc.perform(get("/api/session"))));
            assertEquals("UNAUTHENTICATED",
                    code(mvc.perform(post("/api/commit").header(ApiTestSupport.CSRF_HEADER, token)
                            .session(session).contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))));
            // the method decides too: a read path under a method that is no read
            assertEquals("UNAUTHENTICATED",
                    code(mvc.perform(post("/api/explorer").header(ApiTestSupport.CSRF_HEADER, token)
                            .session(session).contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))));
            // an evicted session's cookie is told SESSION_EVICTED first, once
            evicted.add("evicted-anon-test", AccessMode.EDIT, EvictedSessions.Reason.EDIT_LIMIT);
            assertEquals("SESSION_EVICTED",
                    code(mvc.perform(get("/api/explorer").with(staleCookie("evicted-anon-test")))));
            assertEquals("ANONYMOUS_READ_OFF",
                    code(mvc.perform(get("/api/explorer").with(staleCookie("evicted-anon-test")))));
        }
        finally
        {
            forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
            anonymous.refresh();
        }
    }


    private static String code(ResultActions aResult) throws Exception
    {
        MvcResult r = aResult.andExpect(status().isUnauthorized()).andReturn();
        return body(r).path("code").asString();
    }


    /** What a browser sends after its session ended: the old id, which the server cannot find. */
    private static RequestPostProcessor staleCookie(String aSessionId)
    {
        return r ->
        {
            r.setRequestedSessionId(aSessionId);
            r.setRequestedSessionIdValid(false);
            return r;
        };
    }


    @Test
    @SuppressWarnings("PMD.AvoidUsingHardCodedIP") // documentation range (RFC 5737)
    void anonymousSearchesAreCappedAndRateLimited() throws Exception
    {
        // security review L12: limit=1000 was served to anybody, as often as asked
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        anonymous.refresh();
        MockHttpServletRequestBuilder all = get("/api/search").param("noScenarios", "false")
                .param("q", "e").param("limit", "1000").with(r ->
                {
                    r.setRemoteAddr("192.0.2.10");
                    return r;
                });
        MvcResult capped = mvc.perform(all).andExpect(status().isOk()).andReturn();
        assertEquals(1, body(capped).path("hits").size(), "capped to max-search-results");
        assertTrue(body(capped).path("total").asInt() > 1, body(capped).toString());
        for (int i = 1; i < 4; i++)
        {
            mvc.perform(all).andExpect(status().isOk());
        }
        MvcResult limited = mvc.perform(all).andExpect(status().isTooManyRequests()).andReturn();
        assertEquals("RATE_LIMITED", body(limited).path("code").asString());
        mvc.perform(get("/api/search").param("q", "e").with(r ->
        {
            r.setRemoteAddr("192.0.2.11");
            return r;
        })).andExpect(status().isOk());
    }


    private String csrf() throws Exception
    {
        return ApiTestSupport.csrf(mvc, session);
    }
}
