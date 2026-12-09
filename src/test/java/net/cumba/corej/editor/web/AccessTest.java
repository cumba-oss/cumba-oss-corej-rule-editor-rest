package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.Workspace;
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
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

/** The workspace gate: lock, the retired-workspace retry, and what a second retirement answers. */
@SuppressWarnings("PMD.CloseResource") // every Workspace is owned by the service under test
class AccessTest
{

    private static final long USER = 8;

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private WorkspaceService service;

    private Access access;

    private Stores stores;

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        EditorProperties props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        stores = Stores.of(props);
        service = stores.workspaces(props);
        access = stores.access(props, service, new FakeForge());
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
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/api/status");
        r.setSession(session);
        return r;
    }


    /** Bounded wait until {@code aThread} is queued on the workspace's lock (the decisive read). */
    private static void awaitQueued(Workspace aWorkspace, Thread aThread)
        throws InterruptedException
    {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!aWorkspace.lock().hasQueuedThread(aThread))
        {
            // a request that ended without queuing never will: fail now, not at the deadline
            assertTrue(aThread.isAlive(), "the request ended without queuing on the lock");
            assertTrue(System.nanoTime() < deadline, "the request never queued on the lock");
            Thread.sleep(5);
        }
    }


    @Test
    void aWorkspaceRetiredOnBothAttemptsIsAServerFaultNotBusy() throws Exception
    {
        // RS12: one retirement is retried; a second in a row is "a real fault" (the code's own
        // comment) and was answered 503 WORKSPACE_BUSY, telling the client to retry
        SessionUser user = new SessionUser(USER, "mw", "Michael", "mw@x.test", AccessMode.EDIT,
                "main");
        MockHttpServletRequest request = request();
        AtomicBoolean ran = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Workspace first = service.workspace(USER, "main", null);
        Thread call = new Thread(() ->
        {
            try
            {
                access.workspace(user, request, (ws, c) ->
                {
                    ran.set(true);
                    return "ran";
                });
            }
            catch (IOException | RuntimeException e)
            {
                failure.set(e);
            }
        });
        Workspace second;
        first.lock().lock();
        try
        {
            call.start();
            awaitQueued(first, call);
            service.delete(USER); // retires the first while the request waits for it
            second = service.workspace(USER, "main", null);
            second.lock().lock();
        }
        finally
        {
            first.lock().unlock();
        }
        try
        {
            awaitQueued(second, call); // the retry took the current one and waits again
            service.delete(USER);
        }
        finally
        {
            second.lock().unlock();
        }
        call.join(20_000);
        assertFalse(call.isAlive());
        assertFalse(ran.get(), "the operation never ran on a retired workspace");
        EditorException e = assertInstanceOf(EditorException.class, failure.get());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, e.status());
        assertEquals("WORKSPACE_RETIRED", e.code());
    }


    @Test
    void aWorkspaceRetiredOnceIsRetriedOnTheCurrentOne() throws Exception
    {
        // the control: one retirement while waiting ⇒ the request runs on the fresh workspace
        SessionUser user = new SessionUser(USER, "mw", "Michael", "mw@x.test", AccessMode.EDIT,
                "main");
        MockHttpServletRequest request = request();
        AtomicReference<Workspace> ranOn = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Workspace first = service.workspace(USER, "main", null);
        Thread call = new Thread(() ->
        {
            try
            {
                access.workspace(user, request, (ws, c) ->
                {
                    ranOn.set(ws);
                    return "ran";
                });
            }
            catch (IOException | RuntimeException e)
            {
                failure.set(e);
            }
        });
        first.lock().lock();
        try
        {
            call.start();
            awaitQueued(first, call);
            service.delete(USER);
        }
        finally
        {
            first.lock().unlock();
        }
        call.join(60_000);
        assertNull(failure.get());
        assertTrue(first.isRetired());
        assertFalse(ranOn.get().isRetired());
    }


    @Test
    void anInterruptedWaitForTheLockIsBusyAndKeepsTheInterrupt() throws IOException
    {
        SessionUser user = new SessionUser(USER, "mw", "Michael", "mw@x.test", AccessMode.EDIT,
                "main");
        service.workspace(USER, "main", null); // cloned before the interrupt is raised
        AtomicBoolean ran = new AtomicBoolean();
        EditorException e;
        boolean stillInterrupted;
        Thread.currentThread().interrupt();
        try
        {
            e = assertThrows(EditorException.class,
                    () -> access.workspace(user, request(), (ws, c) -> ran.getAndSet(true)));
        }
        finally
        {
            stillInterrupted = Thread.interrupted();
        }
        assertTrue(stillInterrupted, "the interrupt is restored for the caller");
        assertEquals(Access.WORKSPACE_BUSY, e.code());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertFalse(ran.get());
    }


    @Test
    void aReadOnlyPrincipalNeverReachesAWorkspaceOnAnyPath() throws Exception
    {
        // RO-C3 (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.3): the bug was that EVERY
        // session request went through the get-or-create of a workspace. A read-only principal is
        // refused before the workspaces are touched, and everything it may do is answered from
        // the shared store.
        SessionUser reader = new SessionUser(9, "rv", "", "rv@x.test", AccessMode.READ_ONLY,
                "main");
        MockHttpServletRequest request = request();
        stores.store().refreshNow(null);

        EditorException direct = assertThrows(EditorException.class,
                () -> access.workspace(reader, request, (ws, c) -> "ran"));
        assertEquals("READ_ONLY", direct.code());
        assertEquals(HttpStatus.FORBIDDEN, direct.status());
        assertEquals("READ_ONLY",
                assertThrows(EditorException.class,
                        () -> access.change(reader, request, "main", "x", (ws, c) -> "ran"))
                                .code());
        assertEquals("READ_ONLY", assertThrows(EditorException.class,
                () -> access.createBranch(reader, request, "mine", "main", "x")).code());

        String tip = remote.tip("main").name();
        assertEquals(tip, access.read(reader, request, Access.View::head));
        boolean anonymous = access.read(reader, request, Access.View::anonymous);
        assertFalse(anonymous, "a session's view, not the anonymous snapshot");
        boolean clean = access.read(reader, request, v -> v.changes().isEmpty());
        assertTrue(clean, "a view of the store has nothing uncommitted");
        assertEquals(tip, access.session(reader, request, (ws, here) -> "from a workspace",
                here -> here.commit().name()), "answered from the view, never a workspace");
        access.fetch(reader, request);
        access.switchTo(reader, request, RefKey.branch("main"), "main", tip);

        assertNull(service.peek(9), "no workspace was opened");
        assertEquals(List.of(), service.userIdsOnDisk(), "and none exists on disk");
    }


    @Test
    void aRequestReadsOneCommitThoughAFetchCompletesInTheMiddleOfIt() throws Exception
    {
        // test 5 (a) at the gate: a request resolves the store's state, the ref's commit and the
        // commit's tree ONCE. Here a colleague pushes and the store is fetched between the
        // request's first and its second blob read: both blobs are the first commit's.
        SessionUser reader = new SessionUser(9, "rv", "", "rv@x.test", AccessMode.READ_ONLY,
                "main");
        MockHttpServletRequest request = request();
        stores.store().refreshNow(null);
        String c1 = remote.tip("main").name();
        String[] seen = new String[3];
        access.read(reader, request, v ->
        {
            seen[0] = text(v, RemoteRepo.CHECK_F);
            try
            {
                remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: c2\n"), "c2");
            }
            catch (GitAPIException e)
            {
                throw new IllegalStateException(e);
            }
            stores.store().refreshNow(null);
            seen[1] = text(v, RemoteRepo.CHECK_F);
            seen[2] = v.head();
            return null;
        });
        assertTrue(seen[0].contains("FDA-SD1142"), seen[0]);
        assertEquals(seen[0], seen[1], "the second blob is the first commit's too");
        assertEquals(c1, seen[2]);
        assertEquals("Core: c2\n", access.read(reader, request, v -> text(v, RemoteRepo.CHECK_F)),
                "the next request reads the new commit");
        assertEquals(remote.tip("main").name(), access.read(reader, request, Access.View::head));
    }


    private static String text(Access.View aView, String aPath) throws IOException
    {
        return new String(aView.source().read(aPath).orElseThrow(), StandardCharsets.UTF_8);
    }


    @Test
    void withoutASessionAndWithoutTheAnonymousSnapshotEveryReadIs401()
    {
        MockHttpServletRequest none = new MockHttpServletRequest("GET", "/api/tree");
        EditorException read = assertThrows(EditorException.class,
                () -> access.read(null, none, v -> "read"));
        assertEquals(HttpStatus.UNAUTHORIZED, read.status());
        assertEquals("UNAUTHENTICATED", read.code());
        assertTrue(read.getMessage().contains("no anonymous read access"), read.getMessage());
        EditorException reader = assertThrows(EditorException.class,
                () -> access.requireReader(null));
        assertEquals("UNAUTHENTICATED", reader.code());
    }


    @Test
    void withoutASessionWhileTheConfiguredModeServesNothingEveryReadIsAnonymousReadOff()
    {
        // ANR-C8: configured, but no snapshot (never started here, as after a NOT_PUBLIC probe)
        EditorProperties props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true);
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        props.getAnonymous().setEnabled(true);
        Access configured = stores.access(props, service, new FakeForge());
        MockHttpServletRequest none = new MockHttpServletRequest("GET", "/api/tree");
        EditorException read = assertThrows(EditorException.class,
                () -> configured.read(null, none, v -> "read"));
        assertEquals(HttpStatus.UNAUTHORIZED, read.status());
        assertEquals("ANONYMOUS_READ_OFF", read.code());
        assertEquals("ANONYMOUS_READ_OFF",
                assertThrows(EditorException.class, () -> configured.requireReader(null)).code());
    }
}
