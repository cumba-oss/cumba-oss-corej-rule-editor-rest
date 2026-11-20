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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.git.EvictionTombstones;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.git.Workspace;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.session.ActiveSessions;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.BeforeEach;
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
 * PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4, at the API: an editor costs no storage until
 * their FIRST WRITE (test 7), every refusal that needs no workspace comes before one is made, the
 * cap answers {@code 503 WORKSPACE_CAPACITY}, and after an eviction the user continues where their
 * workspace was — never silently on another branch (test 14). The instance of this context holds
 * ONE author workspace at most, and evicts without an idle time.
 */
@SpringBootTest(properties =
{
        "editor.workspace.max-count=1", "editor.workspace.evict-idle=PT0S"
})
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
@SuppressWarnings("PMD.CloseResource") // every Workspace is owned by the WorkspaceService
class LazyWorkspaceApiTest
{

    private static final AtomicInteger BRANCHES = new AtomicInteger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-lazy").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private WorkspaceService workspaces;

    @Autowired
    private EvictionTombstones tombstones;

    @Autowired
    private ActiveSessions sessions;

    /** The cap is one: every test starts with no workspace on disk. */
    @BeforeEach
    void noWorkspaceOnDisk() throws IOException
    {
        for (long id : workspaces.userIdsOnDisk())
        {
            workspaces.delete(id);
        }
    }


    private JsonNode ok(MockHttpServletRequestBuilder aRequest) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }


    private JsonNode refused(MockHttpServletRequestBuilder aRequest, int aStatus, String aCode)
        throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(aStatus, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode problem = body(r);
        assertEquals(aCode, problem.path("code").asString(), problem.toString());
        return problem;
    }


    private static String stamp(JsonNode aAt)
    {
        return "\"branch\":\"" + aAt.path("branch").asString() + "\",\"head\":\""
                + aAt.path("head").asString() + "\"";
    }


    private static String stamp(String aBranch, String aHead)
    {
        return "\"branch\":\"" + aBranch + "\",\"head\":\"" + aHead + "\"";
    }


    private JsonNode status(MockHttpSession aSession) throws Exception
    {
        return ok(get("/api/status").session(aSession));
    }


    /** A save of the fixture's rule A, stamped as given, expecting the blob the session reads. */
    private MockHttpServletRequestBuilder save(MockHttpSession aSession, String aCsrf,
            String aStamp, String aContent)
        throws Exception
    {
        String blob = ok(
                get("/api/files/content").param("path", RemoteRepo.CHECK_A).session(aSession))
                        .path("blob").asString();
        return json(put("/api/files/content"), aSession, aCsrf, "{\"path\":\"" + RemoteRepo.CHECK_A
                + "\",\"content\":\"" + aContent + "\"," + aStamp + ",\"blob\":\"" + blob + "\"}");
    }


    private JsonNode switchTo(MockHttpSession aSession, String aCsrf, String aBranch)
        throws Exception
    {
        return ok(json(post("/api/branches/switch"), aSession, aCsrf,
                "{\"name\":\"" + aBranch + "\"," + stamp(status(aSession)) + "}"));
    }


    private void logout(MockHttpSession aSession, String aCsrf) throws Exception
    {
        MvcResult r = mvc.perform(json(post("/api/session/logout"), aSession, aCsrf, "{}"))
                .andReturn();
        assertEquals(204, r.getResponse().getStatus());
    }


    /** A branch a colleague pushed, with a commit of its own. */
    private static String colleagueBranch() throws IOException, GitAPIException
    {
        String name = "lazy-" + BRANCHES.incrementAndGet();
        ApiTestSupport.remote().commitAndPush(name,
                Map.of(RemoteRepo.CHECK_F, "Core: " + name + "\n"), "work on " + name);
        return name;
    }


    private Path directory(ApiTestSupport.Account aAccount)
    {
        return workspaces.directoryFor(aAccount.id());
    }


    @Test
    void anEditorCostsNoStorageUntilTheFirstWriteAndRefusalsNeedNoWorkspace() throws Exception
    {
        String feature = colleagueBranch();
        ApiTestSupport.Account editor = account(forge, true, true);
        MockHttpSession s = login(mvc, editor);
        String csrf = csrf(mvc, s);

        // reads, the picker, a switch: as a read-only session, nothing on disk
        JsonNode onMain = status(s);
        assertFalse(onMain.path("readOnly").asBoolean(), "an editor");
        assertEquals("main", onMain.path("branch").asString());
        assertFalse(onMain.path("unpushed").path("unpushed").asBoolean());
        assertFalse(onMain.path("workspace").asBoolean(), "it reads the shared store so far");
        ok(get("/api/explorer").session(s));
        ok(get("/api/branches").param("fetch", "true").session(s));
        assertFalse(Files.exists(directory(editor)), "no workspace after login and reads");

        // a write on the default branch is refused from the view: still nothing on disk
        refused(save(s, csrf, stamp(onMain), "Core: on main\\n"), 409, "DEFAULT_BRANCH");
        // and so are the changes that need a workspace to exist first
        refused(json(post("/api/branches/delete"), s, csrf, "{\"name\":\"" + feature + "\"}"), 404,
                "NOT_FOUND");
        refused(json(post("/api/branches"), s, csrf,
                "{\"name\":\"" + feature + "\"," + stamp(onMain) + "}"), 409, "BRANCH_EXISTS");
        refused(json(post("/api/branches"), s, csrf, "{\"name\":\"MAIN\"," + stamp(onMain) + "}"),
                409, "DEFAULT_BRANCH");
        refused(json(post("/api/branches"), s, csrf,
                "{\"name\":\"bad name\"," + stamp(onMain) + "}"), 400, "BAD_REQUEST");
        assertFalse(Files.exists(directory(editor)));

        JsonNode switched = switchTo(s, csrf, feature);
        assertEquals(feature, switched.path("current").asString());
        JsonNode onFeature = status(s);
        assertEquals(ApiTestSupport.remote().tip(feature).name(),
                onFeature.path("head").asString());
        assertFalse(Files.exists(directory(editor)), "a switch moves the view, nothing else");

        // a stale stamp is refused BEFORE a workspace is made for it (RV-RENR-CL L1)
        JsonNode stale = refused(save(s, csrf,
                stamp(feature, "0000000000000000000000000000000000000000"), "Core: stale\\n"), 409,
                "STALE");
        assertEquals(onFeature.path("head").asString(), stale.path("head").asString());
        refused(save(s, csrf, stamp("main", onMain.path("head").asString()), "Core: other\\n"), 409,
                "STALE");
        assertFalse(Files.exists(directory(editor)));
        assertEquals(List.of(), workspaces.userIdsOnDisk());

        // the first write makes the workspace: on the branch in view, at the stamped commit
        JsonNode written = ok(save(s, csrf, stamp(onFeature), "Core: mine\\n"));
        assertEquals(feature, written.path("branch").asString());
        assertEquals(onFeature.path("head").asString(), written.path("head").asString());
        assertEquals(List.of(editor.id()), workspaces.userIdsOnDisk());
        Workspace ws = workspaces.peek(editor.id());
        assertEquals(feature, ws.currentBranch());
        assertEquals("../../../" + SharedStore.DIR + "/objects\n",
                Files.readString(directory(editor).resolve(".git/objects/info/alternates")));
        JsonNode after = status(s);
        assertTrue(after.path("workspace").asBoolean(), "the status says so");
        assertEquals(RemoteRepo.CHECK_A, after.path("uncommitted").get(0).path("path").asString(),
                "from now on the session works on its workspace");
        assertEquals("Core: mine\n",
                ok(get("/api/files/content").param("path", RemoteRepo.CHECK_A).session(s))
                        .path("content").asString());
    }


    @Test
    void aBranchCreatedFirstMakesTheWorkspaceToo() throws Exception
    {
        ApiTestSupport.Account editor = account(forge, true, true);
        MockHttpSession s = login(mvc, editor);
        String csrf = csrf(mvc, s);
        String name = "mine-" + BRANCHES.incrementAndGet();
        JsonNode created = ok(json(post("/api/branches"), s, csrf,
                "{\"name\":\"" + name + "\"," + stamp(status(s)) + "}"));
        assertEquals(name, created.path("current").asString());
        assertEquals(List.of(editor.id()), workspaces.userIdsOnDisk());
        assertEquals(name, status(s).path("branch").asString());
    }


    @Test
    void atTheCapAnotherAuthorsFirstSaveIsRefusedAndNothingIsWritten() throws Exception
    {
        String feature = colleagueBranch();
        ApiTestSupport.Account first = account(forge, true, true);
        MockHttpSession a = login(mvc, first);
        String csrfA = csrf(mvc, a);
        switchTo(a, csrfA, feature);
        ok(save(a, csrfA, stamp(status(a)), "Core: unsaved work of the first\\n"));

        ApiTestSupport.Account second = account(forge, true, true);
        MockHttpSession b = login(mvc, second);
        String csrfB = csrf(mvc, b);
        switchTo(b, csrfB, feature);
        JsonNode at = status(b);
        JsonNode full = refused(save(b, csrfB, stamp(at), "Core: the second's\\n"), 503,
                "WORKSPACE_CAPACITY");
        assertTrue(full.path("detail").asString().contains("Your edits are kept in this tab"),
                full.toString());
        assertEquals(1, full.path("maxCount").asInt());
        assertFalse(Files.exists(directory(second)), "nothing was written for the refused one");
        assertEquals(List.of(first.id()), workspaces.userIdsOnDisk());
        assertEquals("Core: unsaved work of the first\n",
                ok(get("/api/files/content").param("path", RemoteRepo.CHECK_A).session(a))
                        .path("content").asString(),
                "the first author's work is intact");
        // the refused session still reads, from the shared tree
        assertEquals(at.path("head").asString(), status(b).path("head").asString());

        // even with the first author logged out their workspace stays: it holds unsaved work
        logout(a, csrfA);
        refused(save(b, csrfB, stamp(at), "Core: the second's\\n"), 503, "WORKSPACE_CAPACITY");
        assertTrue(Files.exists(directory(first)));
    }


    @Test
    void afterAnEvictionTheUserContinuesOnTheirBranchNeverSilentlyOnAnother() throws Exception
    {
        // an editor works on feat-x: pushed, clean
        ApiTestSupport.Account evicted = account(forge, true, true);
        MockHttpSession a = login(mvc, evicted);
        String csrfA = csrf(mvc, a);
        JsonNode onMain = status(a);
        String featX = "feat-x-" + BRANCHES.incrementAndGet();
        ok(json(post("/api/branches"), a, csrfA,
                "{\"name\":\"" + featX + "\"," + stamp(onMain) + "}"));
        ok(save(a, csrfA, stamp(status(a)), "Core: feat-x\\n"));
        JsonNode committed = ok(json(post("/api/commit"), a, csrfA,
                "{\"message\":\"work on feat-x\"," + stamp(status(a)) + "}"));
        ok(json(post("/api/push"), a, csrfA, "{" + stamp(committed) + "}"));
        String head = committed.path("head").asString();
        assertTrue(sessions.live(evicted.id()) > 0, "precondition: a live session");
        logout(a, csrfA);
        assertTrue(sessions.away(evicted.id()), "the logout ended it");

        // another author's first write needs the one slot: the first workspace is evicted
        ApiTestSupport.Account other = account(forge, true, true);
        MockHttpSession b = login(mvc, other);
        String csrfB = csrf(mvc, b);
        String theirs = "theirs-" + BRANCHES.incrementAndGet();
        ok(json(post("/api/branches"), b, csrfB,
                "{\"name\":\"" + theirs + "\"," + stamp(status(b)) + "}"));
        assertEquals(List.of(other.id()), workspaces.userIdsOnDisk());
        EvictionTombstones.Tombstone t = tombstones.read(evicted.id()).orElseThrow();
        assertEquals(featX, t.branch());
        assertEquals(head, t.head());
        logout(b, csrfB);

        // a NEW session of the evicted user: told, and looking at feat-x
        MockHttpSession again = login(mvc, evicted);
        String csrf = csrf(mvc, again);
        JsonNode info = ok(get("/api/session").session(again));
        assertEquals(featX, info.path("notice").path("branch").asString());
        assertEquals(head, info.path("notice").path("head").asString());
        assertEquals(0, info.path("notice").path("lostBranches").size());
        assertEquals(0, info.path("notice").path("lostUncommitted").asInt());
        assertFalse(info.path("notice").path("reason").asString().isBlank());
        JsonNode at = status(again);
        assertEquals(featX, at.path("branch").asString(), "the view is the evicted branch");
        assertEquals(head, at.path("head").asString());

        // a save stamped for the default branch (a tab that has not reloaded) must not land there
        JsonNode moved = refused(
                save(again, csrf, stamp("main", onMain.path("head").asString()), "Core: lost?\\n"),
                409, "WORKSPACE_EVICTED");
        assertEquals(featX, moved.path("branch").asString(), "the answer names where to continue");
        assertFalse(Files.exists(directory(evicted)), "nothing was created for the refused save");
        assertTrue(tombstones.read(evicted.id()).isPresent());

        // after the reload: the save creates the workspace on feat-x and clears the tombstone
        JsonNode written = ok(save(again, csrf, stamp(at), "Core: feat-x, continued\\n"));
        assertEquals(featX, written.path("branch").asString());
        assertEquals(featX, workspaces.peek(evicted.id()).currentBranch());
        assertTrue(tombstones.read(evicted.id()).isEmpty(), "cleared by the re-creation");
        assertTrue(ok(get("/api/session").session(again)).path("notice").isNull(),
                "and the notice is gone");
    }


    @Test
    void aDismissedNoticeNoLongerRefusesWrites() throws Exception
    {
        String was = colleagueBranch();
        String other = colleagueBranch();
        ApiTestSupport.Account user = account(forge, true, true);
        // as the retention leaves it for a workspace without work: the forge still has the branch
        tombstones.record(user.id(),
                new EvictionTombstones.Tombstone(was, ApiTestSupport.remote().tip(was).name(),
                        java.time.Instant.now(), "deleted after 1 day without use", List.of(), 0));
        MockHttpSession s = login(mvc, user);
        String csrf = csrf(mvc, s);
        assertEquals(was, status(s).path("branch").asString(), "the session continues there");
        switchTo(s, csrf, other); // the user chooses another branch
        JsonNode at = status(s);
        refused(save(s, csrf, stamp(at), "Core: elsewhere\\n"), 409, "WORKSPACE_EVICTED");

        // without the CSRF token: refused like every mutating request
        assertEquals(403, mvc.perform(post("/api/session/notice/dismiss").session(s)).andReturn()
                .getResponse().getStatus());
        assertEquals(204, mvc.perform(json(post("/api/session/notice/dismiss"), s, csrf, "{}"))
                .andReturn().getResponse().getStatus());
        assertTrue(tombstones.read(user.id()).isEmpty());
        assertTrue(ok(get("/api/session").session(s)).path("notice").isNull());
        ok(save(s, csrf, stamp(at), "Core: elsewhere\\n"));
        assertEquals(other, workspaces.peek(user.id()).currentBranch());
        // a second dismissal has nothing to do and says so the same way
        assertEquals(204, mvc.perform(json(post("/api/session/notice/dismiss"), s, csrf, "{}"))
                .andReturn().getResponse().getStatus());
    }


    @Test
    void aNewBranchIsNeverRefusedForATombstoneAndClearsIt() throws Exception
    {
        // RV-P30 L2: a clean-retention tombstone answered POST /api/branches with 409
        // WORKSPACE_EVICTED, which the SPA handles for saves only. A NEW branch is the user's
        // explicit choice of where to write, never a silent landing elsewhere.
        String was = colleagueBranch();
        ApiTestSupport.Account user = account(forge, true, true);
        tombstones.record(user.id(),
                new EvictionTombstones.Tombstone(was, ApiTestSupport.remote().tip(was).name(),
                        java.time.Instant.now(), "deleted after 1 day without use", List.of(), 0));
        MockHttpSession s = login(mvc, user);
        String csrf = csrf(mvc, s);
        switchTo(s, csrf, "main");
        String name = "fresh-" + BRANCHES.incrementAndGet();
        JsonNode created = ok(json(post("/api/branches"), s, csrf,
                "{\"name\":\"" + name + "\"," + stamp(status(s)) + "}"));
        assertEquals(name, created.path("current").asString());
        assertEquals(name, workspaces.peek(user.id()).currentBranch());
        assertTrue(tombstones.read(user.id()).isEmpty(), "the new workspace cleared it");
    }


    @Test
    void aTombstoneWhoseBranchTheForgeDeletedRefusesNothing() throws Exception
    {
        // RV-P30 L2: there is no branch to send the user back to; the notice alone tells them
        String other = colleagueBranch();
        ApiTestSupport.Account user = account(forge, true, true);
        tombstones.record(user.id(),
                new EvictionTombstones.Tombstone("gone-from-the-forge",
                        "0000000000000000000000000000000000000001", java.time.Instant.now(),
                        "deleted after 7 days without use", List.of("gone-from-the-forge"), 2));
        MockHttpSession s = login(mvc, user);
        String csrf = csrf(mvc, s);
        assertEquals("main", status(s).path("branch").asString(),
                "the branch is gone: the session starts on the default branch");
        JsonNode notice = ok(get("/api/session").session(s)).path("notice");
        assertEquals("gone-from-the-forge", notice.path("branch").asString());
        assertEquals(2, notice.path("lostUncommitted").asInt(), "the notice still tells the loss");
        switchTo(s, csrf, other);
        ok(save(s, csrf, stamp(status(s)), "Core: on another branch\\n"));
        assertEquals(other, workspaces.peek(user.id()).currentBranch());
        assertTrue(tombstones.read(user.id()).isEmpty());
    }


    @Test
    void aReadOnlySessionGetsNoNoticeAndItsViewStaysOnTheDefaultBranch() throws Exception
    {
        // RV-P30 L3: the retention removes an old per-login clone of a user who never could write
        // (or a former author's workspace) and leaves a tombstone; a read-only session owns no
        // workspace, so it is neither moved to that branch nor told about one
        String was = colleagueBranch();
        ApiTestSupport.Account reader = account(forge, false, true);
        tombstones.record(reader.id(),
                new EvictionTombstones.Tombstone(was, ApiTestSupport.remote().tip(was).name(),
                        java.time.Instant.now(), "deleted after 1 day without use", List.of(), 0));
        MockHttpSession s = login(mvc, reader);
        assertEquals("main", status(s).path("branch").asString(), "the view was not moved");
        assertTrue(ok(get("/api/session").session(s)).path("notice").isNull(), "and no notice");
        assertTrue(tombstones.read(reader.id()).isPresent(),
                "the marker stays for a later login with write access");
    }


    @Test
    void theInfoEndpointSaysTheConfiguredRetentionsInWords() throws Exception
    {
        // RV-P30 L1: the SPA's statement under the push actions hard-coded "7 days"
        JsonNode retention = ok(get("/api/info")).path("workspaceRetention");
        assertEquals("1 day", retention.path("clean").asString());
        assertEquals("7 days", retention.path("withWork").asString());
    }
}
