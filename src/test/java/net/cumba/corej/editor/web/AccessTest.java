package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.forge.ForgeCredentials;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.git.Workspace;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.SessionCredentials;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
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

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        EditorProperties props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        service = new WorkspaceService(props);
        access = new Access(service, new AnonymousClone(props, new FakeForge()),
                Duration.ofSeconds(30));
    }


    @AfterEach
    void tearDown()
    {
        service.closeAll();
        remote.close();
    }


    private static MockHttpServletRequest request()
    {
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(SessionCredentials.ATTRIBUTE,
                new SessionCredentials(new ForgeCredentials("mw", "token")));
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
}
