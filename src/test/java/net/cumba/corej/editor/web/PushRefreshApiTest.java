package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.account;
import static net.cumba.corej.editor.web.ApiTestSupport.body;
import static net.cumba.corej.editor.web.ApiTestSupport.csrf;
import static net.cumba.corej.editor.web.ApiTestSupport.json;
import static net.cumba.corej.editor.web.ApiTestSupport.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.git.StoreFixtures;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.lib.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

/**
 * PLAN-bugfix-rule-editor-no-storage-for-readonly 3.1 (RV-RO L5): after a push the shared store is
 * fetched at once, on the pusher's own token — reviewers see the pushed branch without anybody's
 * fetch, and the store knows the commits as having been on the forge. A failure of that fetch never
 * fails the push.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(
{
        ApiTestSupport.Fakes.class, PushRefreshApiTest.Seams.class
})
@ExtendWith(HomeStaysCleanExtension.class)
class PushRefreshApiTest
{

    /** The token every fetch into the store carried, in order. */
    private static final List<String> FETCH_TOKENS = new CopyOnWriteArrayList<>();

    /** While set, every fetch into the store fails in transport. */
    private static final AtomicBoolean FORGE_DOWN = new AtomicBoolean();

    private static final AtomicInteger BRANCHES = new AtomicInteger();

    /** A store whose fetches the tests see, and can fail. */
    @TestConfiguration
    static class Seams
    {

        @Bean
        @Primary
        SharedStore hookedStore(EditorProperties aProperties)
        {
            return StoreFixtures.hooked(aProperties, token ->
            {
                FETCH_TOKENS.add(token);
                if (FORGE_DOWN.get())
                {
                    throw new TransportException("planted: the forge is unreachable");
                }
            });
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-push").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private SharedStore store;

    @BeforeEach
    void forgeUp()
    {
        FORGE_DOWN.set(false);
    }


    private JsonNode ok(MockHttpServletRequestBuilder aRequest) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }


    private static String stamp(JsonNode aAt)
    {
        return "\"branch\":\"" + aAt.path("branch").asString() + "\",\"head\":\""
                + aAt.path("head").asString() + "\"";
    }


    /** An editor's own branch with one commit, not pushed yet; answers the commit's stamp. */
    private JsonNode committedOnANewBranch(MockHttpSession aSession, String aCsrf, String aBranch)
        throws Exception
    {
        ok(json(post("/api/branches"), aSession, aCsrf, "{\"name\":\"" + aBranch + "\","
                + stamp(ok(get("/api/status").session(aSession))) + "}"));
        String blob = ok(
                get("/api/files/content").param("path", RemoteRepo.CHECK_A).session(aSession))
                        .path("blob").asString();
        JsonNode written = ok(json(put("/api/files/content"), aSession, aCsrf,
                "{\"path\":\"" + RemoteRepo.CHECK_A + "\",\"content\":\"Core: " + aBranch + "\\n\","
                        + stamp(ok(get("/api/status").session(aSession))) + ",\"blob\":\"" + blob
                        + "\"}"));
        return ok(json(post("/api/commit"), aSession, aCsrf,
                "{\"message\":\"work on " + aBranch + "\"," + stamp(written) + "}"));
    }


    @Test
    void aPushReachesTheSharedStoreAtOnceOnThePushersToken() throws Exception
    {
        ApiTestSupport.Account editor = account(forge, true, true);
        MockHttpSession s = login(mvc, editor);
        String csrf = csrf(mvc, s);
        String branch = "pushed-" + BRANCHES.incrementAndGet();
        JsonNode committed = committedOnANewBranch(s, csrf, branch);
        String head = committed.path("head").asString();
        assertTrue(store.state().orElseThrow().ref(RefKey.branch(branch)).isEmpty(),
                "precondition: the forge, and so the store, lacks the branch");
        assertFalse(store.repository().getObjectDatabase().has(ObjectId.fromString(head)),
                "precondition: the commit is the workspace's own, not the store's");
        long seq = store.state().orElseThrow().seq();
        FETCH_TOKENS.clear();

        ok(json(post("/api/push"), s, csrf, "{" + stamp(committed) + "}"));

        assertEquals(List.of(editor.token()), FETCH_TOKENS,
                "one fetch after the push, on the pusher's own token (a private repository)");
        assertEquals(head,
                store.state().orElseThrow().ref(RefKey.branch(branch)).orElseThrow().name());
        assertNotEquals(seq, store.state().orElseThrow().seq(), "new content: readers re-probe");
        assertTrue(store.repository().getObjectDatabase().has(ObjectId.fromString(head)),
                "the pushed commit is in the store's own database: it was on the forge");

        // a reviewer sees it without a fetch of their own
        MockHttpSession reader = login(mvc, account(forge, false, true));
        FETCH_TOKENS.clear();
        JsonNode branches = ok(get("/api/branches").session(reader));
        assertEquals(List.of(), FETCH_TOKENS, "no fetch was needed");
        boolean listed = false;
        for (JsonNode b : branches.path("branches"))
        {
            listed |= branch.equals(b.path("name").asString())
                    && head.equals(b.path("head").asString());
        }
        assertTrue(listed, branches.toString());
    }


    @Test
    void aFetchThatFailsAfterThePushDoesNotFailThePush() throws Exception
    {
        ApiTestSupport.Account editor = account(forge, true, true);
        MockHttpSession s = login(mvc, editor);
        String csrf = csrf(mvc, s);
        String branch = "pushed-" + BRANCHES.incrementAndGet();
        JsonNode committed = committedOnANewBranch(s, csrf, branch);
        String head = committed.path("head").asString();
        FETCH_TOKENS.clear();
        FORGE_DOWN.set(true);

        JsonNode pushed = ok(json(post("/api/push"), s, csrf, "{" + stamp(committed) + "}"));

        assertEquals("OK", pushed.path("push").path("status").asString());
        assertEquals(head, ApiTestSupport.remote().tip(branch).name(), "the push happened");
        assertEquals(List.of(editor.token()), FETCH_TOKENS, "the fetch was tried, and failed");
        assertTrue(store.state().orElseThrow().ref(RefKey.branch(branch)).isEmpty(),
                "the store keeps its previous state");
        // the workspace itself knows the push: nothing is reported unpushed
        assertFalse(
                ok(get("/api/status").session(s)).path("unpushed").path("unpushed").asBoolean());
        FORGE_DOWN.set(false);
        ok(get("/api/branches").param("fetch", "true").session(s));
        assertEquals(head,
                store.state().orElseThrow().ref(RefKey.branch(branch)).orElseThrow().name(),
                "the next fetch brings it");
    }
}
