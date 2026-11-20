package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.git.BranchInfo;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.Stores;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

/** The repository endpoints without the MVC stack, against a local bare remote. */
class RepositoryControllerTest
{

    private static final SessionUser USER = new SessionUser(8, "mw", "Michael", "mw@x.test",
            AccessMode.EDIT, "main");

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private WorkspaceService service;

    private Stores stores;

    private RepositoryController controller;

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        EditorProperties props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        // every fetch a test asks for reaches the remote (the default answers a second fetch
        // within 30 s from the store as it is)
        props.getSharedStore().setMinFetchInterval(java.time.Duration.ZERO);
        stores = Stores.of(props);
        service = stores.workspaces(props);
        FakeForge forge = new FakeForge();
        controller = new RepositoryController(stores.access(props, service, forge), forge, props);
    }


    @AfterEach
    void tearDown()
    {
        service.closeAll();
        stores.close();
        remote.close();
    }


    private static MockHttpServletRequest request()
    {
        MockHttpSession session = new MockHttpSession();
        Stores.logIn(session, "mw", "main");
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/api/branches");
        r.setSession(session);
        return r;
    }


    private static List<String> names(List<BranchInfo> aBranches)
    {
        return aBranches.stream().map(BranchInfo::name).toList();
    }


    @Test
    void theBranchListFetchesOnlyWhenAsked() throws IOException, GitAPIException
    {
        service.workspace(USER.id(), "main", null); // cloned before the remote moves on
        remote.commitAndPush("fresh", Map.of("README.md", "# fresh\n"), "a branch pushed later");
        assertFalse(names(controller.branches(USER, false, request()).branches()).contains("fresh"),
                "without a fetch the clone has not seen it");
        assertTrue(names(controller.branches(USER, true, request()).branches()).contains("fresh"),
                "fetch=true refreshes from the remote first");
    }
}
