package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.CSRF_HEADER;
import static net.cumba.corej.editor.web.ApiTestSupport.account;
import static net.cumba.corej.editor.web.ApiTestSupport.body;
import static net.cumba.corej.editor.web.ApiTestSupport.csrf;
import static net.cumba.corej.editor.web.ApiTestSupport.freshClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.List;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.ActiveSessions;
import net.cumba.corej.editor.testing.FakeForge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;

/**
 * The session limits through the HTTP API (PLAN-feature-rule-editor-session-limits P2–P3): the
 * login answers {@code 503 SESSIONS_FULL} at a cap; an evicted client's next call that needs a
 * session answers {@code 401 SESSION_EVICTED} once (mode and reason), then {@code UNAUTHENTICATED};
 * a stale cookie never blocks the re-login (RV-Q42-Q43 M1); a read-only session lives
 * {@code editor.limits.read-only-session-timeout}.
 *
 * <p>
 * {@code evict-idle-session} is {@code 0} here, so every edit session is idle enough to be evicted
 * (the idle rule itself is {@code ActiveSessionsTest}'s). Every test ends its sessions, so the
 * shared context starts each test with none.
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
class SessionLimitsApiTest
{

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-session-limits").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
        aRegistry.add("editor.limits.max-edit-sessions", () -> "2");
        aRegistry.add("editor.limits.max-read-only-sessions", () -> "1");
        aRegistry.add("editor.limits.max-sessions-per-user", () -> "2");
        aRegistry.add("editor.limits.evict-idle-session", () -> "0");
        aRegistry.add("editor.limits.read-only-session-timeout", () -> "PT1H");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private ActiveSessions sessions;

    private final List<MockHttpSession> opened = new ArrayList<>();

    @AfterEach
    void endEverySession()
    {
        for (MockHttpSession s : opened)
        {
            if (!s.isInvalid())
            {
                s.invalidate();
            }
        }
        assertEquals(0, sessions.live(AccessMode.EDIT) + sessions.live(AccessMode.READ_ONLY),
                "the next test starts with no session");
    }


    /** The SPA's login (CSRF, then POST) from a fresh client; answers the login's response. */
    private MvcResult tryLogin(MockHttpSession aSession, ApiTestSupport.Account aAccount,
            RequestPostProcessor... aExtra)
        throws Exception
    {
        opened.add(aSession);
        var csrfRequest = get("/api/session/csrf").session(aSession);
        var loginRequest = post("/api/session/login").with(freshClient()).session(aSession);
        for (RequestPostProcessor p : aExtra)
        {
            csrfRequest = csrfRequest.with(p);
            loginRequest = loginRequest.with(p);
        }
        String token = body(mvc.perform(csrfRequest).andReturn()).path("token").asString();
        return mvc
                .perform(loginRequest.header(CSRF_HEADER, token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"login\":\""
                                + aAccount.login() + "\",\"token\":\"" + aAccount.token() + "\"}"))
                .andReturn();
    }


    private MockHttpSession login(ApiTestSupport.Account aAccount) throws Exception
    {
        MockHttpSession session = new MockHttpSession();
        MvcResult r = tryLogin(session, aAccount);
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return session;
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


    private MvcResult identity(MockHttpSession aSession, RequestPostProcessor aCookie)
        throws Exception
    {
        return mvc.perform(get("/api/session").session(aSession).with(aCookie)).andReturn();
    }


    @Test
    void aReadOnlyLoginBeyondItsCapIsRefused() throws Exception
    {
        login(account(forge, false, false));
        MvcResult refused = tryLogin(new MockHttpSession(), account(forge, false, false));
        assertEquals(503, refused.getResponse().getStatus());
        JsonNode problem = body(refused);
        assertEquals("SESSIONS_FULL", problem.path("code").asString());
        assertEquals("READ_ONLY", problem.path("mode").asString());
        assertEquals(1, problem.path("limit").asInt());
        assertEquals(1, sessions.live(AccessMode.READ_ONLY), "nothing changed");
    }


    @Test
    void anEvictedClientIsToldOnceThenUnauthenticated() throws Exception
    {
        ApiTestSupport.Account first = account(forge, true, false);
        MockHttpSession evicted = login(first);
        String evictedId = evicted.getId();
        login(account(forge, true, false));
        login(account(forge, true, false)); // the edit cap of 2: the least recently used goes
        assertTrue(evicted.isInvalid(), "the idle edit session was ended");
        assertTrue(sessions.away(first.id()));

        MvcResult told = identity(evicted, staleCookie(evictedId));
        assertEquals(401, told.getResponse().getStatus());
        JsonNode problem = body(told);
        assertEquals("SESSION_EVICTED", problem.path("code").asString());
        assertEquals("EDIT", problem.path("mode").asString());
        assertEquals("EDIT_LIMIT", problem.path("reason").asString());
        assertTrue(told.getResponse().getContentType().startsWith("application/problem+json"),
                told.getResponse().getContentType());

        MvcResult again = identity(evicted, staleCookie(evictedId));
        assertEquals(401, again.getResponse().getStatus());
        assertEquals("UNAUTHENTICATED", body(again).path("code").asString());
    }


    @Test
    void thePerUserCapEndsTheUsersOwnOldestSession() throws Exception
    {
        ApiTestSupport.Account author = account(forge, true, false);
        MockHttpSession oldest = login(author);
        String oldestId = oldest.getId();
        MockHttpSession second = login(author);
        MockHttpSession third = login(author);
        assertTrue(oldest.isInvalid());
        assertFalse(second.isInvalid() || third.isInvalid());
        assertEquals(2, sessions.live(author.id()));
        JsonNode problem = body(identity(oldest, staleCookie(oldestId)));
        assertEquals("SESSION_EVICTED", problem.path("code").asString());
        assertEquals("USER_LIMIT", problem.path("reason").asString());
    }


    /**
     * T2 lane 1 MEDIUM-1: the evicted client's first call is usually a mutating one (the SPA
     * analyses as the author types) carrying the dead session's CSRF token — it fails the CSRF
     * check before the entry point, and still answers SESSION_EVICTED once. A login with the stale
     * token keeps its 403 CSRF and consumes nothing (M1).
     */
    @Test
    void anEvictedClientsStaleCsrfTokenIsToldSessionEvicted() throws Exception
    {
        ApiTestSupport.Account author = account(forge, true, false);
        MockHttpSession evicted = login(author);
        String staleToken = csrf(mvc, evicted);
        String evictedId = evicted.getId();
        login(account(forge, true, false));
        login(account(forge, true, false));
        assertTrue(evicted.isInvalid());

        MvcResult staleLogin = mvc
                .perform(post("/api/session/login").with(freshClient()).with(staleCookie(evictedId))
                        .session(new MockHttpSession()).header(CSRF_HEADER, staleToken)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"login\":\""
                                + author.login() + "\",\"token\":\"" + author.token() + "\"}"))
                .andReturn();
        assertEquals(403, staleLogin.getResponse().getStatus());
        assertEquals("CSRF", body(staleLogin).path("code").asString());

        MvcResult analyse = mvc.perform(post("/api/analyse").with(staleCookie(evictedId))
                .session(new MockHttpSession()).header(CSRF_HEADER, staleToken)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertEquals(401, analyse.getResponse().getStatus());
        JsonNode problem = body(analyse);
        assertEquals("SESSION_EVICTED", problem.path("code").asString());
        assertEquals("EDIT_LIMIT", problem.path("reason").asString());

        MvcResult again = mvc.perform(post("/api/analyse").with(staleCookie(evictedId))
                .session(new MockHttpSession()).header(CSRF_HEADER, staleToken)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertEquals(403, again.getResponse().getStatus(), "told once");
        assertEquals("CSRF", body(again).path("code").asString());
    }


    /** RV-Q42-Q43 M1: the stale cookie reaches no tombstone on the permitAll paths. */
    @Test
    void aStaleCookieNeverBlocksTheRelogin() throws Exception
    {
        ApiTestSupport.Account author = account(forge, true, false);
        MockHttpSession evicted = login(author);
        String evictedId = evicted.getId();
        login(account(forge, true, false));
        login(account(forge, true, false));
        assertTrue(evicted.isInvalid());

        MvcResult again = tryLogin(new MockHttpSession(), author, staleCookie(evictedId));
        assertEquals(200, again.getResponse().getStatus(), "the CSRF fetch and the login are open: "
                + again.getResponse().getContentAsString());
        assertFalse(sessions.away(author.id()));
    }


    /** SL-Q5 (a): a read-only session lives the read-only timeout, an edit session the server's. */
    @Test
    void aReadOnlySessionLivesTheReadOnlyTimeout() throws Exception
    {
        MockHttpSession reader = login(account(forge, false, false));
        assertEquals(3600, reader.getMaxInactiveInterval());
        MockHttpSession author = login(account(forge, true, false));
        assertEquals(8 * 3600, author.getMaxInactiveInterval());
    }


    @Test
    void aSessionThatNeedsNoTombstoneIsUnauthenticated() throws Exception
    {
        MvcResult r = mvc.perform(get("/api/session").session(new MockHttpSession())
                .with(staleCookie("never-evicted"))).andReturn();
        assertEquals(401, r.getResponse().getStatus());
        assertEquals("UNAUTHENTICATED", body(r).path("code").asString());
        assertEquals(200, mvc.perform(get("/api/session/csrf").session(new MockHttpSession()))
                .andReturn().getResponse().getStatus());
        csrf(mvc, new MockHttpSession());
    }
}
