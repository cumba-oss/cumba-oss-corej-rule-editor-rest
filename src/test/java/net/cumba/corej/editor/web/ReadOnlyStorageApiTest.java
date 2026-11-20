package net.cumba.corej.editor.web;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.forge.ForgeUser;
import net.cumba.corej.editor.forge.RepositoryAccess;
import net.cumba.corej.editor.git.RefTrees;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestStore;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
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
 * PLAN-bugfix-rule-editor-no-storage-for-readonly, the bug itself: a user without write access
 * costs the server no storage of their own — no workspace at login (test 1), none through any read,
 * switch or run (test 2), and none however many of them there are (test 3, with a sensitivity arm
 * of editors, who do get a workspace each). Every assertion on the disk is relative to what the
 * root held before the test, so the tests do not depend on their order in the shared context.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
class ReadOnlyStorageApiTest
{

    private static final String STORE = ".store.git";

    private static final String RUNS = ".runs";

    /**
     * The marker of the one-off clean-up of pre-store workspaces: ONE small file per instance,
     * written (off the request thread) after the store's very first fetch — whichever test's login
     * that is. It is no user's storage, so the census leaves it out.
     */
    private static final String MIGRATED = ".p30-migrated";

    /** The empty directory every workspace's {@code core.hooksPath} names. */
    private static final String HOOKS = ".hooks-disabled";

    private static final AtomicInteger IDS = new AtomicInteger(4000);

    /** The fixture's FDA rule as a colleague changed it on a branch under review. */
    private static final String REVIEWED_F = """
            Core:
              Id: "FDA-SD1142"
              Status: "Published"
            Description: "Dataset size exceeds the limit (under review)."
            Check:
              expression: >-
                dataset_size() > 5 and var_label("DOMAIN") != ""
            """;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root", () -> root().toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
        aRegistry.add("editor.metadata-store", () ->
        {
            try
            {
                return TestStore.file().toString();
            }
            catch (IOException e)
            {
                throw new IllegalStateException(e);
            }
        });
        aRegistry.add("editor.run.timeout", () -> "PT120S");
        aRegistry.add("editor.run.max-heap", () -> "256m");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private WorkspaceService workspaces;

    @Autowired
    private RefTrees trees;

    /** Every read this test class made through {@link #ok}: the census counts its population. */
    private int reads;

    private static Path root()
    {
        return ApiTestSupport.root().resolve("workspaces-readonly-storage");
    }


    /** A new forge user with a token of their own: read-only, or allowed to push. */
    private String[] user(boolean aWrite)
    {
        int id = IDS.incrementAndGet();
        String login = (aWrite ? "ed" : "ro") + id;
        String token = login + "-token";
        forge.grant(token,
                new FakeForge.Grant(new ForgeUser(id, login, login, login + "@example.test"),
                        new RepositoryAccess(true, aWrite, RemoteRepo.DEFAULT_BRANCH, true),
                        aWrite));
        return new String[]
        {
                login, token, String.valueOf(id)
        };
    }


    private static Set<String> entries() throws IOException
    {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(root()))
        {
            try (Stream<Path> s = Files.list(root()))
            {
                s.forEach(p -> names.add(p.getFileName().toString()));
            }
        }
        names.remove(MIGRATED);
        return names;
    }


    private static Set<String> createdSince(Set<String> aBefore) throws IOException
    {
        Set<String> created = entries();
        created.removeAll(aBefore);
        return created;
    }


    /** The bytes under the root, without the top-level entries named. */
    private static long bytes(String... aWithout) throws IOException
    {
        Set<String> without = Set.of(aWithout);
        long total = 0;
        try (Stream<Path> top = Files.list(root()))
        {
            for (Path p : top.toList())
            {
                String name = p.getFileName().toString();
                if (without.contains(name) || MIGRATED.equals(name))
                {
                    continue;
                }
                try (Stream<Path> walk = Files.walk(p))
                {
                    for (Path f : walk.toList())
                    {
                        if (Files.isRegularFile(f))
                        {
                            total += Files.size(f);
                        }
                    }
                }
            }
        }
        return total;
    }


    /** Performs a read that must answer 200, and counts it. */
    private JsonNode ok(MockHttpServletRequestBuilder aRequest) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(200, r.getResponse().getStatus(),
                aRequest.buildRequest(mvc.getDispatcherServlet().getServletContext())
                        .getRequestURI() + " answered " + r.getResponse().getContentAsString());
        reads++;
        return body(r);
    }


    private JsonNode switchTo(MockHttpSession aSession, String aCsrf, String aName, String aKind)
        throws Exception
    {
        JsonNode at = ok(get("/api/status").session(aSession));
        JsonNode switched = ok(json(post("/api/branches/switch"), aSession, aCsrf,
                "{\"name\":\"" + aName + "\",\"kind\":\"" + aKind + "\",\"branch\":\""
                        + at.path("branch").asString() + "\",\"head\":\""
                        + at.path("head").asString() + "\"}"));
        assertEquals(aName, switched.path("current").asString());
        return switched;
    }


    /**
     * The reads a reviewer makes — the explorer of the default branch as the SPA loads it after the
     * login, then a branch under review; answers the commits whose TREE was read (the {@code head}
     * of each tree-reading answer).
     */
    private Set<String> review(MockHttpSession aSession, String aCsrf, String aBranch)
        throws Exception
    {
        Set<String> heads = new TreeSet<>();
        ok(get("/api/status").session(aSession));
        heads.add(ok(get("/api/explorer").session(aSession)).path("head").asString());
        switchTo(aSession, aCsrf, aBranch, "BRANCH");
        heads.add(ok(get("/api/explorer").session(aSession)).path("head").asString());
        heads.add(ok(get("/api/files").param("path", "rules-src/checks").session(aSession))
                .path("head").asString());
        heads.add(ok(get("/api/files/content").param("path", RemoteRepo.CHECK_A).session(aSession))
                .path("head").asString());
        ok(get("/api/search").param("q", "adsl").session(aSession));
        heads.add(ok(json(post("/api/analyse"), aSession, aCsrf,
                "{\"path\":\"" + RemoteRepo.CHECK_B + "\",\"content\":"
                        + Json.write(RemoteRepo.CHECK_B_TEXT + "# a buffer edit\n") + "}"))
                                .path("head").asString());
        ok(get("/api/branches").session(aSession));
        ok(get("/api/status").session(aSession));
        return heads;
    }


    @Test
    void aReadOnlyLoginCreatesNoWorkspaceDirectory() throws Exception
    {
        Set<String> before = entries();
        String[] reader = user(false);
        MockHttpSession session = login(mvc, reader[0], reader[1]);
        ok(get("/api/session").session(session));

        assertFalse(Files.exists(workspaces.directoryFor(Long.parseLong(reader[2]))),
                "a read-only login must not create a workspace of its own");
        assertFalse(workspaces.userIdsOnDisk().contains(Long.parseLong(reader[2])));
        Set<String> created = createdSince(before);
        assertTrue(Set.of(STORE, HOOKS).containsAll(created),
                "the login created " + created + " under the workspace root");
        assertTrue(Files.isDirectory(root().resolve(STORE).resolve("objects")),
                "the one shared store holds what the login fetched");
    }


    @Test
    void aReadOnlyUsersReadsSwitchesAndRunsCreateNothingOnDisk() throws Exception
    {
        ApiTestSupport.remote().commitAndPush("ro-colleague",
                Map.of(RemoteRepo.CHECK_F, REVIEWED_F), "review me");
        ApiTestSupport.remote().tagAndPush("ro-v1", "ro-colleague", true);
        Set<String> before = entries();
        String[] reader = user(false);
        MockHttpSession session = login(mvc, reader[0], reader[1]);
        String csrf = csrf(mvc, session);
        ok(get("/api/branches").param("fetch", "true").session(session));
        long outside = bytes(STORE, RUNS);

        review(session, csrf, "ro-colleague");
        JsonNode run = ok(json(post("/api/run"), session, csrf,
                "{\"path\":\"" + RemoteRepo.CHECK_B + "\",\"content\":"
                        + Json.write(RemoteRepo.CHECK_B_TEXT) + ",\"scenarioPath\":\""
                        + RemoteRepo.SCENARIO_B_INVALID + "\",\"scenarioContent\":"
                        + Json.write(RemoteRepo.SCENARIO_B_INVALID_TEXT) + "}"));
        assertEquals("PASS", run.path("report").path("outcome").asString(), run.toString());
        // a tag is reviewable like a branch; then back to the default branch
        switchTo(session, csrf, "ro-v1", "TAG");
        JsonNode onTag = ok(get("/api/status").session(session));
        assertEquals("TAG", onTag.path("refKind").asString());
        assertEquals(ApiTestSupport.remote().tip("ro-colleague").name(),
                onTag.path("head").asString(), "the tag's commit, not the tag object");
        assertEquals(REVIEWED_F,
                ok(get("/api/files/content").param("path", RemoteRepo.CHECK_F).session(session))
                        .path("content").asString(),
                "the tag's tree is what the reader reads");
        switchTo(session, csrf, RemoteRepo.DEFAULT_BRANCH, "BRANCH");
        ok(get("/api/branches").param("fetch", "true").session(session));

        assertFalse(Files.exists(workspaces.directoryFor(Long.parseLong(reader[2]))),
                "no read, switch or run may create a workspace for a read-only user");
        Set<String> created = createdSince(before);
        assertTrue(Set.of(STORE, RUNS, HOOKS).containsAll(created),
                "created under the workspace root: " + created);
        assertEquals(outside, bytes(STORE, RUNS),
                "not one byte outside the shared store and the transient run scratch");
        assertEquals(heads(ApiTestSupport.remote().bareDir()), heads(root().resolve(STORE)),
                "the store's branches are the remote's: no branch of the reader's own");
    }


    private static Set<String> heads(Path aGitDir) throws IOException
    {
        Set<String> heads = new TreeSet<>();
        try (Git g = Git.open(aGitDir.toFile()))
        {
            for (Ref r : g.getRepository().getRefDatabase().getRefsByPrefix(Constants.R_HEADS))
            {
                heads.add(r.getName() + " "
                        + (r.getObjectId() == null ? "" : r.getObjectId().name()));
            }
        }
        return heads;
    }


    @Test
    void theDiskDoesNotGrowWithTheNumberOfReadOnlyUsers() throws Exception
    {
        ApiTestSupport.remote().commitAndPush("census-a", Map.of("README.md", "# census a\n"),
                "census a");
        ApiTestSupport.remote().commitAndPush("census-b", Map.of("README.md", "# census b\n"),
                "census b");
        String[] branches =
        {
                "census-a", "census-b"
        };
        // the first session's fetch brings the two branches into the store: the baseline
        String[] first = user(false);
        MockHttpSession firstSession = login(mvc, first[0], first[1]);
        ok(get("/api/branches").param("fetch", "true").session(firstSession));
        review(firstSession, csrf(mvc, firstSession), branches[0]);
        Set<String> before = entries();
        long baseline = bytes(RUNS);
        long outsideTheStore = bytes(RUNS, STORE);
        Set<ObjectId> sourcesBefore = trees.commits();
        Set<String> commitsRead = new TreeSet<>();

        for (int n : new int[]
        {
                1, 5, 20
        })
        {
            int readsBefore = reads;
            int logins = 0;
            List<Long> ids = new ArrayList<>();
            for (int i = 0; i < n; i++)
            {
                String[] reader = user(false);
                MockHttpSession session = login(mvc, reader[0], reader[1]);
                logins++;
                ids.add(Long.parseLong(reader[2]));
                commitsRead.addAll(review(session, csrf(mvc, session), branches[i % 2]));
            }
            // the census counts its own population: nothing was skipped or answered an error
            assertEquals(n, logins);
            assertEquals(n * READS_PER_REVIEW, reads - readsBefore, "every read was counted");
            for (long id : ids)
            {
                assertFalse(Files.exists(workspaces.directoryFor(id)), "user " + id);
            }
            assertEquals(Set.of(), createdSince(before), n + " read-only users");
            assertEquals(baseline, bytes(RUNS),
                    n + " read-only users must not grow the disk by one byte");
        }

        // one tree per COMMIT read - the two branches and the login's default branch - however
        // many of the 26 sessions read it: no tree per user, none per session
        assertEquals(
                Set.of(ApiTestSupport.remote().tip("census-a").name(),
                        ApiTestSupport.remote().tip("census-b").name(),
                        ApiTestSupport.remote().tip(RemoteRepo.DEFAULT_BRANCH).name()),
                commitsRead, "precondition: the census read three commits");
        Set<String> sources = new TreeSet<>();
        trees.commits().forEach(c -> sources.add(c.name()));
        sourcesBefore.forEach(c -> sources.remove(c.name()));
        commitsRead.removeIf(c -> sourcesBefore.contains(ObjectId.fromString(c)));
        assertEquals(commitsRead, sources, "the census made no source but one per commit read");

        // sensitivity arm: the same harness sees editors, who DO get a workspace each
        int editors = 3;
        long smallest = Long.MAX_VALUE;
        List<Long> editorIds = new ArrayList<>();
        for (int i = 0; i < editors; i++)
        {
            String[] editor = user(true);
            MockHttpSession session = login(mvc, editor[0], editor[1]);
            String csrf = csrf(mvc, session);
            JsonNode at = ok(get("/api/status").session(session));
            JsonNode created = ok(json(post("/api/branches"), session, csrf,
                    "{\"name\":\"census-" + editor[0] + "\",\"branch\":\""
                            + at.path("branch").asString() + "\",\"head\":\""
                            + at.path("head").asString() + "\"}"));
            ok(json(put("/api/files/content"), session, csrf,
                    "{\"path\":\"rules-src/checks/DRAFT/DRAFT-" + editor[2]
                            + ".yaml\",\"content\":\"Core: census\\n\",\"branch\":\""
                            + created.path("current").asString() + "\",\"head\":\""
                            + created.path("head").asString() + "\",\"blob\":null}"));
            long id = Long.parseLong(editor[2]);
            editorIds.add(id);
            assertTrue(Files.isDirectory(workspaces.directoryFor(id)), "editor " + id);
            smallest = Math.min(smallest, size(workspaces.directoryFor(id)));
        }
        Set<String> expected = new TreeSet<>();
        editorIds.forEach(id -> expected.add(String.valueOf(id)));
        assertEquals(expected, createdSince(before), "exactly one workspace per editor");
        assertTrue(bytes(RUNS, STORE) - outsideTheStore >= editors * smallest,
                "the census sees the editors' workspaces grow the disk");
    }

    /** The reads of {@link #review}. */
    private static final int READS_PER_REVIEW = 11;

    private static long size(Path aDir) throws IOException
    {
        try (Stream<Path> walk = Files.walk(aDir))
        {
            long total = 0;
            for (Path f : walk.toList())
            {
                if (Files.isRegularFile(f))
                {
                    total += Files.size(f);
                }
            }
            return total;
        }
    }
}
