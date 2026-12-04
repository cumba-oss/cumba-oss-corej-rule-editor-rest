package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.account;
import static net.cumba.corej.editor.web.ApiTestSupport.body;
import static net.cumba.corej.editor.web.ApiTestSupport.csrf;
import static net.cumba.corej.editor.web.ApiTestSupport.json;
import static net.cumba.corej.editor.web.ApiTestSupport.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.file.Path;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.PackageFixtures;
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
 * What the package API tests share (PLAN-feature-rule-editor-packaging P3): one application context
 * over the package-export fixture's own remote ({@link PackageFixtures#remote()}), anonymous read
 * on, and the session flows — an editor or a reader on a branch, the saves of the overlay.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
abstract class PackageApiSupport
{

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> PackageFixtures.remote().url());
        aRegistry.add("editor.workspace-root", () -> workspaces().toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "true");
        aRegistry.add("editor.run.max-heap", () -> "512m");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    FakeForge forge;

    /** The workspace root of this context. */
    static Path workspaces()
    {
        return ApiTestSupport.root().resolve("workspaces-packages");
    }

    /** A session of a user, its CSRF token and its forge account. */
    record Session(MockHttpSession session, String csrf, ApiTestSupport.Account account)
    {
    }

    /** A new user of {@code aWrite} mode, logged in, looking at the default branch. */
    Session session(boolean aWrite) throws Exception
    {
        ApiTestSupport.Account a = account(forge, aWrite, true);
        MockHttpSession s = login(mvc, a);
        return new Session(s, csrf(mvc, s), a);
    }


    /** A new editor looking at {@link PackageFixtures#BRANCH}. */
    Session editorOnBranch() throws Exception
    {
        Session s = session(true);
        ok(get("/api/branches").param("fetch", "true").session(s.session()));
        JsonNode at = ok(get("/api/status").session(s.session()));
        ok(json(post("/api/branches/switch"), s.session(), s.csrf(), "{\"name\":\""
                + PackageFixtures.BRANCH + "\",\"kind\":\"BRANCH\"," + stamp(at) + "}"));
        return s;
    }


    /** The session's {@code "branch":…,"head":…} stamp. */
    String stamp(Session aSession) throws Exception
    {
        return stamp(ok(get("/api/status").session(aSession.session())));
    }


    static String stamp(JsonNode aStatus)
    {
        return "\"branch\":\"" + aStatus.path("branch").asString() + "\",\"head\":\""
                + aStatus.path("head").asString() + "\"";
    }


    /** Saves a file through the generic save, its blob read first (absent: a new file). */
    void save(Session aSession, String aPath, String aText) throws Exception
    {
        MvcResult read = mvc
                .perform(get("/api/files/content").param("path", aPath).session(aSession.session()))
                .andReturn();
        String blob = read.getResponse().getStatus() == 200
                ? "\"" + body(read).path("blob").asString() + "\""
                : "null";
        ok(json(put("/api/files/content"), aSession.session(), aSession.csrf(),
                "{\"path\":\"" + aPath + "\",\"content\":" + Json.write(aText) + ","
                        + stamp(aSession) + ",\"blob\":" + blob + "}"));
    }


    /** The answer of a request that must succeed. */
    JsonNode ok(MockHttpServletRequestBuilder aRequest) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }


    /** The problem of a request that must fail with {@code aStatus}. */
    JsonNode refused(MockHttpServletRequestBuilder aRequest, int aStatus) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(aStatus, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }
}
