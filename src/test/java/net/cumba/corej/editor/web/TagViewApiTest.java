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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.web.ApiTestSupport.Account;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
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
 * PLAN-bugfix-rule-editor-no-storage-for-readonly test 8: a tag is reviewable by every session and
 * writable by none. A session that switches to a tag gets a view of the tag's tree — the commit the
 * tag peels to — and nothing on disk moves, an editor's workspace included; every write answers
 * {@code 409 TAG_VIEW}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
class TagViewApiTest
{

    private static final AtomicInteger TAGS = new AtomicInteger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-tag-view").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private WorkspaceService workspaces;

    /** A release as a colleague cut it: the tagged commit, with the tree it holds. */
    private record Release(String tag, String commit, String text)
    {
    }

    private static String rule(String aNote)
    {
        return """
                Core:
                  Id: "FDA-SD1142"
                  Status: "Published"
                Description: "Dataset size exceeds the limit (%s)."
                Check:
                  expression: >-
                    dataset_size() > 5 and var_label("DOMAIN") != ""
                """.formatted(aNote);
    }


    /**
     * An ANNOTATED tag on a commit of its own branch, after which that branch moves on: the tag's
     * tree is no branch's tip, so content read "at the tag" can only come from the tag.
     */
    private static Release release() throws IOException, GitAPIException
    {
        int n = TAGS.incrementAndGet();
        String tag = "v" + n + ".0";
        String branch = "release-" + n;
        String text = rule("as released in " + tag);
        ApiTestSupport.remote().commitAndPush(branch, Map.of(RemoteRepo.CHECK_F, text),
                "release " + tag);
        ObjectId commit = ApiTestSupport.remote().tagAndPush(tag, branch, true);
        ApiTestSupport.remote().commitAndPush(branch,
                Map.of(RemoteRepo.CHECK_F, rule("after " + tag)), "after " + tag);
        return new Release(tag, commit.name(), text);
    }


    private JsonNode ok(MockHttpServletRequestBuilder aRequest) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }


    private String refused(MockHttpServletRequestBuilder aRequest, int aStatus) throws Exception
    {
        MvcResult r = mvc.perform(aRequest).andReturn();
        assertEquals(aStatus, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r).path("code").asString();
    }


    private static String stamp(JsonNode aStatus)
    {
        return "\"branch\":\"" + aStatus.path("branch").asString() + "\",\"head\":\""
                + aStatus.path("head").asString() + "\"";
    }


    private JsonNode switchTo(MockHttpSession aSession, String aCsrf, String aName, String aKind)
        throws Exception
    {
        JsonNode at = ok(get("/api/status").session(aSession));
        return ok(json(post("/api/branches/switch"), aSession, aCsrf,
                "{\"name\":\"" + aName + "\",\"kind\":\"" + aKind + "\"," + stamp(at) + "}"));
    }


    private String ruleText(MockHttpSession aSession) throws Exception
    {
        return ok(get("/api/files/content").param("path", RemoteRepo.CHECK_F).session(aSession))
                .path("content").asString();
    }


    private static JsonNode named(JsonNode aList, String aName)
    {
        for (JsonNode n : aList)
        {
            if (aName.equals(n.path("name").asString()))
            {
                return n;
            }
        }
        throw new AssertionError("no '" + aName + "' in " + aList);
    }


    @Test
    void aReadOnlySessionReviewsATagAtItsPeeledCommit() throws Exception
    {
        Release release = release();
        MockHttpSession reader = login(mvc, account(forge, false, true));
        String csrf = csrf(mvc, reader);
        ok(get("/api/branches").param("fetch", "true").session(reader));

        JsonNode switched = switchTo(reader, csrf, release.tag(), "TAG");
        assertEquals(release.tag(), switched.path("current").asString());
        assertEquals(release.commit(), switched.path("head").asString());
        JsonNode tag = named(switched.path("tags"), release.tag());
        assertTrue(tag.path("current").asBoolean(), "the picker marks the tag in view");
        assertEquals(release.commit(), tag.path("head").asString());
        for (JsonNode b : switched.path("branches"))
        {
            assertFalse(b.path("current").asBoolean(), "no branch is current: " + b);
            assertEquals("REMOTE", b.path("kind").asString());
        }

        JsonNode status = ok(get("/api/status").session(reader));
        assertEquals("TAG", status.path("refKind").asString());
        assertEquals(release.tag(), status.path("branch").asString());
        assertEquals(release.commit(), status.path("head").asString(),
                "the commit the tag peels to");
        try (Git bare = Git.open(ApiTestSupport.remote().bareDir().toFile()))
        {
            assertNotEquals(release.commit(),
                    bare.getRepository().exactRef(Constants.R_TAGS + release.tag()).getObjectId()
                            .name(),
                    "precondition: an annotated tag, whose own id is another object");
        }
        assertEquals(release.text(), ruleText(reader), "the tag's tree, no branch's");
        assertEquals("CLEAN", ok(get("/api/explorer").session(reader)).path("families").get(0)
                .path("rules").get(0).path("marker").asString());

        // a name that is a tag is not a branch, and the reverse
        assertEquals(
                "NOT_FOUND", refused(
                        json(post("/api/branches/switch"), reader, csrf, "{\"name\":\""
                                + release.tag() + "\",\"kind\":\"BRANCH\"," + stamp(status) + "}"),
                        404));
        assertEquals("NOT_FOUND", refused(json(post("/api/branches/switch"), reader, csrf,
                "{\"name\":\"main\",\"kind\":\"TAG\"," + stamp(status) + "}"), 404));
        assertEquals("STALE",
                refused(json(post("/api/branches/switch"), reader, csrf,
                        "{\"name\":\"main\",\"branch\":\"" + release.tag() + "\",\"head\":\""
                                + "0000000000000000000000000000000000000000\"}"),
                        409),
                "the stamp is checked against the tag in view");
        // without a kind a switch names a branch, as it always did
        assertEquals("main", ok(json(post("/api/branches/switch"), reader, csrf,
                "{\"name\":\"main\"," + stamp(status) + "}")).path("current").asString());
        assertEquals("BRANCH", ok(get("/api/status").session(reader)).path("refKind").asString());
    }


    @Test
    void anEditorLooksAtATagWhileTheWorkspaceStaysWhereItIsAndEveryWriteIsRefused() throws Exception
    {
        Release release = release();
        Account editor = account(forge, true, true);
        MockHttpSession session = login(mvc, editor);
        String csrf = csrf(mvc, session);
        // on a branch of her own, with a saved, uncommitted change
        JsonNode at = ok(get("/api/status").session(session));
        String branch = "work-" + editor.id();
        JsonNode created = ok(json(post("/api/branches"), session, csrf,
                "{\"name\":\"" + branch + "\"," + stamp(at) + "}"));
        JsonNode file = ok(
                get("/api/files/content").param("path", RemoteRepo.CHECK_F).session(session));
        String mine = rule("my uncommitted work");
        ok(json(put("/api/files/content"), session, csrf,
                "{\"path\":\"" + RemoteRepo.CHECK_F + "\",\"content\":" + Json.write(mine)
                        + ",\"branch\":\"" + branch + "\",\"head\":\""
                        + created.path("head").asString() + "\",\"blob\":\""
                        + file.path("blob").asString() + "\"}"));
        Path onDisk = workspaces.directoryFor(editor.id()).resolve(RemoteRepo.CHECK_F);
        assertEquals(mine, Files.readString(onDisk, StandardCharsets.UTF_8));

        // to the tag - with a dirty tree: nothing of the workspace is touched, so nothing is lost
        ok(get("/api/branches").param("fetch", "true").session(session));
        JsonNode switched = switchTo(session, csrf, release.tag(), "TAG");
        assertEquals(release.tag(), switched.path("current").asString());
        JsonNode onTag = ok(get("/api/status").session(session));
        assertEquals("TAG", onTag.path("refKind").asString());
        assertEquals(release.commit(), onTag.path("head").asString());
        assertEquals(0, onTag.path("uncommitted").size(), "a tag's view has nothing uncommitted");
        assertEquals(release.text(), ruleText(session), "reads answer the tag's tree");
        assertEquals(mine, Files.readString(onDisk, StandardCharsets.UTF_8),
                "the workspace's files did not move");
        assertEquals(branch, workspaces.peek(editor.id()).currentBranch(), "nor did its branch");

        // every write is refused while the session looks at the tag - with the tag's own stamp
        String tagStamp = stamp(onTag);
        JsonNode tagFile = ok(
                get("/api/files/content").param("path", RemoteRepo.CHECK_F).session(session));
        assertEquals(
                "TAG_VIEW", refused(
                        json(put("/api/files/content"), session, csrf,
                                "{\"path\":\"" + RemoteRepo.CHECK_F
                                        + "\",\"content\":\"Core: x\\n\"," + tagStamp
                                        + ",\"blob\":\"" + tagFile.path("blob").asString() + "\"}"),
                        409));
        assertEquals(mine, Files.readString(onDisk, StandardCharsets.UTF_8),
                "the save did not land in the workspace under the tag's name");
        assertEquals("TAG_VIEW", refused(
                json(post("/api/commit"), session, csrf, "{\"message\":\"m\"," + tagStamp + "}"),
                409));
        assertEquals("TAG_VIEW",
                refused(json(post("/api/push"), session, csrf, "{" + tagStamp + "}"), 409));
        assertEquals("TAG_VIEW", refused(json(post("/api/discard"), session, csrf,
                "{\"paths\":[\"" + RemoteRepo.CHECK_F + "\"]," + tagStamp + "}"), 409));
        assertEquals("TAG_VIEW", refused(json(post("/api/branches/update-from-default"), session,
                csrf, "{" + tagStamp + "}"), 409));

        // back to her branch: the workspace again, the uncommitted change still there
        JsonNode back = switchTo(session, csrf, branch, "BRANCH");
        assertEquals(branch, back.path("current").asString());
        JsonNode home = ok(get("/api/status").session(session));
        assertEquals("BRANCH", home.path("refKind").asString());
        assertEquals(RemoteRepo.CHECK_F, home.path("uncommitted").get(0).path("path").asString());
        assertEquals(mine, ruleText(session));
    }


    @Test
    void anEditorCreatesABranchFromATagView() throws Exception
    {
        // "Create a branch to change this content": the way out of a tag view to something
        // writable is open from the tag view itself, stamped with the tag in view
        Release release = release();
        Account editor = account(forge, true, true);
        MockHttpSession session = login(mvc, editor);
        String csrf = csrf(mvc, session);
        ok(get("/api/status").session(session));
        ok(get("/api/branches").param("fetch", "true").session(session));
        switchTo(session, csrf, release.tag(), "TAG");
        JsonNode onTag = ok(get("/api/status").session(session));
        String branch = "from-tag-" + editor.id();
        assertEquals("STALE",
                refused(json(post("/api/branches"), session, csrf,
                        "{\"name\":\"" + branch + "\",\"branch\":\"main\",\"head\":\""
                                + onTag.path("head").asString() + "\"}"),
                        409),
                "the stamp must be the tag in view, not the workspace underneath");
        JsonNode created = ok(json(post("/api/branches"), session, csrf,
                "{\"name\":\"" + branch + "\"," + stamp(onTag) + "}"));
        assertEquals(branch, created.path("current").asString());
        JsonNode after = ok(get("/api/status").session(session));
        assertEquals("BRANCH", after.path("refKind").asString());
        assertEquals(branch, after.path("branch").asString());
        assertEquals("LOCAL", named(created.path("branches"), branch).path("kind").asString());
    }
}
