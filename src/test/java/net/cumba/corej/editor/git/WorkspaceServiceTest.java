package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.ActiveSessions;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestClock;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpSession;

/**
 * The editors' workspaces as a set (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4, test 7):
 * built in staging and published by a rename, capped, evicted only when nothing is lost and nobody
 * is looking.
 */
@SuppressWarnings("PMD.CloseResource") // every Workspace is owned by the service under test
class WorkspaceServiceTest
{

    /**
     * Called with the staging directory of a creation, before the rename; does nothing at first.
     */
    private final AtomicReference<WorkspaceService.CreationHook> hook = new AtomicReference<>(
            aStaging ->
            {
            });

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private EditorProperties props;

    private SharedStore store;

    private final ActiveSessions sessions = new ActiveSessions();

    private EvictionTombstones tombstones;

    private final TestClock clock = new TestClock();

    private final List<WorkspaceService> services = new ArrayList<>();

    /** A workspace's fetch: ask the remote now, through the store. */
    private StoreState forge()
    {
        return store.refreshNow(null);
    }


    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        store = new SharedStore(props);
        tombstones = new EvictionTombstones(props);
    }


    @AfterEach
    void tearDown()
    {
        services.forEach(WorkspaceService::closeAll);
        store.close();
        remote.close();
    }


    /** A service started now on the current properties: they are read here, once. */
    private WorkspaceService service() throws IOException
    {
        WorkspaceService s = new WorkspaceService(props, store, sessions, tombstones, clock,
                aStaging -> hook.get().built(aStaging));
        services.add(s);
        return s;
    }


    private ObjectId remoteTip() throws IOException
    {
        return remote.tip("main");
    }


    private Path root()
    {
        return props.workspaceRootPath();
    }


    private Workspace obtain(WorkspaceService aService, long aUser)
    {
        return aService.obtain(aUser, "main", "main", store.refreshNow(null));
    }


    /** Sets when the user's workspace was last used, on the service's clock. */
    private void usedAt(WorkspaceService aService, long aUser, Instant aAt) throws IOException
    {
        Files.setLastModifiedTime(
                aService.directoryFor(aUser).resolve(".git/" + Workspace.LAST_USED_MARKER),
                FileTime.from(aAt));
    }


    /** Leaves an uncommitted change in the user's workspace, on a branch of its own. */
    private void makeDirty(Workspace aWorkspace, String aBranch) throws IOException
    {
        aWorkspace.createBranch(aBranch, this::forge);
        aWorkspace.write(RemoteRepo.CHECK_A, "Core: unsaved\n".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(aWorkspace.read(RemoteRepo.CHECK_A).orElseThrow()));
    }


    private static EditorException refused(String aCode,
            org.junit.jupiter.api.function.Executable aCall)
    {
        EditorException e = assertThrows(EditorException.class, aCall);
        assertEquals(aCode, e.code(), e.getMessage());
        return e;
    }


    private List<String> stagingDirs() throws IOException
    {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root(),
                WorkspaceService.STAGING_PREFIX + "*"))
        {
            dirs.forEach(d -> names.add(d.getFileName().toString()));
        }
        return names;
    }

    // ---- creation --------------------------------------------------------------------------


    @Test
    void aWorkspaceIsBuiltInStagingBesideItsPlaceAndPublishedByTheRename() throws IOException
    {
        WorkspaceService service = service();
        List<String> seen = new CopyOnWriteArrayList<>();
        hook.set(aStaging ->
        {
            seen.add(aStaging.getFileName().toString());
            assertEquals(root(), aStaging.getParent(), "a sibling of the final directory");
            assertTrue(Workspace.exists(aStaging), "complete before it is published");
            assertFalse(service.published(7), "not published while it is built");
            assertEquals(List.of(), service.userIdsOnDisk(), "nor counted as a workspace");
        });
        Workspace ws = obtain(service, 7);
        assertEquals(1, seen.size());
        assertTrue(seen.get(0).startsWith(WorkspaceService.STAGING_PREFIX + "7-"), seen.get(0));
        assertTrue(service.published(7));
        assertEquals(service.directoryFor(7), ws.directory(), "opened at its final place");
        assertEquals(List.of(), stagingDirs(), "nothing is left in staging");
        assertSame(ws, obtain(service, 7), "the published workspace is the one handed out");
        assertEquals(1, seen.size(), "and nothing is built a second time");

        // on the shared store: the relative alternates path, and the store's tip is NOT in the
        // workspace's own object directory
        Path objects = ws.directory().resolve(".git/objects");
        assertEquals("../../../" + SharedStore.DIR + "/objects\n",
                Files.readString(objects.resolve("info/alternates")));
        ObjectId tip = remote.tip("main");
        assertEquals(tip, ws.head());
        assertFalse(Files.exists(
                objects.resolve(tip.name().substring(0, 2)).resolve(tip.name().substring(2))),
                "no loose copy of the store's tip");
        try (DirectoryStream<Path> packs = Files.newDirectoryStream(objects.resolve("pack")))
        {
            assertFalse(packs.iterator().hasNext(), "no pack: the history is the store's");
        }
    }


    @Test
    void aWorkspaceStartsOnTheBranchItsSessionLooksAt() throws IOException, GitAPIException
    {
        remote.commitAndPush("review-me", java.util.Map.of(RemoteRepo.CHECK_F, "Core: r\n"),
                "a colleague's branch");
        WorkspaceService service = service();
        Workspace ws = service.obtain(7, "main", "review-me", store.refreshNow(null));
        assertEquals("review-me", ws.currentBranch());
        assertEquals(remote.tip("review-me"), ws.head());
        assertEquals("main", ws.defaultBranch());
        assertTrue(ws.unpushed("review-me").hasTrackingRef(), "it tracks its remote branch");
        assertTrue(ws.status().isClean());
    }


    @Test
    void aHalfBuiltWorkspaceIsInvisibleUntilTheRename() throws Exception
    {
        WorkspaceService service = service();
        CountDownLatch built = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        hook.set(aStaging ->
        {
            built.countDown();
            await(release);
        });
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread creator = new Thread(() -> outcome.set(attempt(() -> obtain(service, 7))));
        creator.start();
        try
        {
            assertTrue(built.await(20, TimeUnit.SECONDS), "the creation reached the hook");
            // the decisive reads, while the workspace is complete on disk but not renamed
            assertFalse(service.published(7), "a read is answered from the shared tree meanwhile");
            assertNull(service.find(7));
            assertNull(service.peek(7));
        }
        finally
        {
            release.countDown();
            creator.join(20_000);
        }
        assertFalse(creator.isAlive());
        assertSame(outcome.get(), service.find(7), "after the rename it is the workspace");
    }


    @Test
    void aCreationThatFailsLeavesNothingBehind() throws IOException
    {
        WorkspaceService service = service();
        hook.set(aStaging ->
        {
            throw new IOException("planted: the disk is full");
        });
        EditorException e = refused("FORGE_UNAVAILABLE", () -> obtain(service, 7));
        assertTrue(e.getMessage().contains("planted: the disk is full"), e.getMessage());
        assertFalse(service.published(7));
        assertEquals(List.of(), stagingDirs(), "the staging directory was removed");
        hook.set(aStaging ->
        {
        });
        assertNotNull(obtain(service, 7), "and the next attempt is not blocked by it");
    }


    @Test
    void stagingDebrisOfACrashedCreationIsRemovedAtStartup() throws IOException
    {
        WorkspaceService first = service();
        obtain(first, 8);
        first.closeAll();
        Path debris = Files.createDirectories(
                root().resolve(WorkspaceService.STAGING_PREFIX + "9-crashed").resolve(".git"));
        Files.writeString(debris.resolve("config"), "half of a workspace\n");
        WorkspaceService restarted = service();
        assertEquals(List.of(), stagingDirs());
        assertEquals(List.of(8L), restarted.userIdsOnDisk(), "a published workspace stays");
        assertNotNull(restarted.find(8));
    }

    // ---- the cap ---------------------------------------------------------------------------


    @Test
    void atTheCapACreationIsRefusedBeforeAnythingIsWritten() throws IOException
    {
        props.getWorkspace().setMaxCount(2);
        WorkspaceService service = service();
        makeDirty(obtain(service, 1), "work-1");
        makeDirty(obtain(service, 2), "work-2");
        clock.advance(Duration.ofDays(30)); // long idle, their users away: only the work keeps them
        EditorException e = refused("WORKSPACE_CAPACITY", () -> obtain(service, 3));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertTrue(e.getMessage().contains("allows (2)"), e.getMessage());
        assertFalse(Files.exists(service.directoryFor(3)), "no directory for the refused author");
        assertEquals(List.of(), stagingDirs(), "nor a staging one");
        assertEquals(List.of(1L, 2L), service.userIdsOnDisk().stream().sorted().toList());
        assertEquals("Core: unsaved\n",
                new String(service.find(1).read(RemoteRepo.CHECK_A).orElseThrow(),
                        StandardCharsets.UTF_8),
                "the first two are intact");
        assertTrue(tombstones.read(1).isEmpty() && tombstones.read(2).isEmpty());
    }


    @Test
    void anUnpushedCommitKeepsAWorkspaceFromEvictionToo() throws IOException
    {
        props.getWorkspace().setMaxCount(1);
        WorkspaceService service = service();
        Workspace ws = obtain(service, 1);
        makeDirty(ws, "work-1");
        ws.commit("never pushed", "Michael", "mw@example.test");
        assertTrue(ws.status().isClean(), "precondition: clean, the work is a commit");
        clock.advance(Duration.ofDays(30));
        refused("WORKSPACE_CAPACITY", () -> obtain(service, 2));
        assertTrue(service.published(1));
    }


    @Test
    void theCapIsReadOnceAtStartup() throws IOException
    {
        props.getWorkspace().setMaxCount(1);
        WorkspaceService service = service();
        makeDirty(obtain(service, 1), "work-1");
        // RO-Q3: "configurable at startup" — a later change of the settings changes nothing
        props.getWorkspace().setMaxCount(5);
        props.getWorkspace().setMaxBytes(0);
        refused("WORKSPACE_CAPACITY", () -> obtain(service, 2));
        // a restart takes the new value
        assertNotNull(obtain(service(), 2));
    }


    @Test
    void twoCreationsForTheLastSlotMakeExactlyOneWorkspace() throws Exception
    {
        props.getWorkspace().setMaxCount(1);
        WorkspaceService service = service();
        AtomicInteger inHook = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        hook.set(aStaging ->
        {
            inHook.incrementAndGet();
            await(release);
        });
        StoreState state = store.refreshNow(null);
        List<Object> outcomes = new CopyOnWriteArrayList<>();
        List<Thread> creators = new ArrayList<>();
        for (long user : new long[]
        {
                1, 2
        })
        {
            Thread t = new Thread(
                    () -> outcomes.add(attempt(() -> service.obtain(user, "main", "main", state))));
            creators.add(t);
            t.start();
        }
        // the decisive state: one creation is built and parked before its rename, and the other
        // either waits for the permit (the cap holds) or is built too (it does not)
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (inHook.get() + service.waitingCreations() < 2)
        {
            assertTrue(System.nanoTime() < deadline, "the two creations never met");
            Thread.sleep(5);
        }
        release.countDown();
        for (Thread t : creators)
        {
            t.join(20_000);
            assertFalse(t.isAlive());
        }
        assertEquals(1, service.userIdsOnDisk().size(), "exactly one workspace at a cap of one");
        assertEquals(1, outcomes.stream().filter(Workspace.class::isInstance).count());
        assertEquals(List.of("WORKSPACE_CAPACITY"),
                outcomes.stream().filter(EditorException.class::isInstance)
                        .map(o -> ((EditorException) o).code()).toList(),
                "the other is refused: the first is in use (not idle), so nothing is evicted");
        assertEquals(List.of(), stagingDirs());
    }

    // ---- eviction --------------------------------------------------------------------------


    @Test
    void theLeastRecentlyUsedCleanWorkspaceOfAnAwayUserIsEvictedWithATombstone() throws IOException
    {
        props.getWorkspace().setMaxCount(2);
        WorkspaceService service = service();
        Workspace oldest = obtain(service, 1);
        ObjectId head = oldest.head();
        obtain(service, 2);
        usedAt(service, 1, clock.instant().minus(Duration.ofHours(5)));
        usedAt(service, 2, clock.instant().minus(Duration.ofHours(3)));

        obtain(service, 3);

        assertFalse(Files.exists(service.directoryFor(1)), "the least recently used one went");
        assertTrue(oldest.isRetired(), "a request that still held it finds it retired");
        assertEquals(List.of(2L, 3L), service.userIdsOnDisk().stream().sorted().toList());
        EvictionTombstones.Tombstone t = tombstones.read(1).orElseThrow();
        assertEquals("main", t.branch());
        assertEquals(head.name(), t.head());
        assertEquals(clock.instant(), t.at());
        assertEquals(WorkspaceService.EVICTED_REASON, t.reason());
        assertFalse(t.lostWork(), "an eviction never takes work");
        assertTrue(tombstones.read(2).isEmpty());

        // its user writes again: the workspace comes back and the tombstone goes
        usedAt(service, 2, clock.instant().minus(Duration.ofHours(3)));
        usedAt(service, 3, clock.instant().minus(Duration.ofHours(2)));
        obtain(service, 1);
        assertTrue(tombstones.read(1).isEmpty(), "cleared when the workspace is created again");
        assertTrue(tombstones.read(2).isPresent(), "and 2, now the least recently used, went");
    }


    @Test
    void aWorkspaceWhoseUserHasALiveSessionIsNotEvicted() throws IOException
    {
        props.getWorkspace().setMaxCount(2);
        WorkspaceService service = service();
        obtain(service, 1);
        obtain(service, 2);
        usedAt(service, 1, clock.instant().minus(Duration.ofHours(5)));
        usedAt(service, 2, clock.instant().minus(Duration.ofHours(3)));
        MockHttpSession live = new MockHttpSession();
        sessions.opened(live, 1, AccessMode.EDIT); // user 1 is logged in: the least recently used,
                                                   // but not away

        obtain(service, 3);

        assertTrue(service.published(1), "the live user's workspace stays under their open tabs");
        assertFalse(service.published(2), "the next one went instead");

        // with BOTH users logged in nothing can be evicted
        usedAt(service, 3, clock.instant().minus(Duration.ofHours(2)));
        sessions.opened(new MockHttpSession(), 3, AccessMode.EDIT);
        refused("WORKSPACE_CAPACITY", () -> obtain(service, 4));

        // the session ends: user 1 is away again
        live.invalidate();
        obtain(service, 4);
        assertFalse(service.published(1));
        assertTrue(service.published(3));
    }


    @Test
    void aWorkspaceUsedWithinEvictIdleIsNotEvicted() throws IOException
    {
        props.getWorkspace().setMaxCount(1);
        props.getWorkspace().setEvictIdle(Duration.ofHours(1));
        WorkspaceService service = service();
        obtain(service, 1);
        usedAt(service, 1, clock.instant().minus(Duration.ofMinutes(59)));
        refused("WORKSPACE_CAPACITY", () -> obtain(service, 2));
        usedAt(service, 1, clock.instant().minus(Duration.ofMinutes(60)));
        obtain(service, 2);
        assertFalse(service.published(1), "idle for evict-idle: evictable");
    }


    @Test
    void aWorkspaceInUseRightNowIsNotEvicted() throws IOException
    {
        props.getWorkspace().setMaxCount(1);
        WorkspaceService service = service();
        Workspace busy = obtain(service, 1);
        usedAt(service, 1, clock.instant().minus(Duration.ofHours(5)));
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() ->
        {
            busy.lock().lock();
            try
            {
                held.countDown();
                await(release);
            }
            finally
            {
                busy.lock().unlock();
            }
        });
        holder.start();
        try
        {
            await(held);
            refused("WORKSPACE_CAPACITY", () -> obtain(service, 2));
            assertTrue(service.published(1));
        }
        finally
        {
            release.countDown();
        }
    }


    @Test
    void theByteBudgetCountsTheWorkspacesAndEvictsLikeTheCount() throws IOException
    {
        props.getWorkspace().setMaxCount(0);
        props.getWorkspace().setMaxBytes(1); // any workspace fills it
        WorkspaceService service = service();
        obtain(service, 1); // nothing on disk yet: under the budget
        usedAt(service, 1, clock.instant().minus(Duration.ofHours(5)));
        MockHttpSession live = new MockHttpSession();
        sessions.opened(live, 1, AccessMode.EDIT);
        EditorException e = refused("WORKSPACE_CAPACITY", () -> obtain(service, 2));
        assertTrue(e.getMessage().contains("bytes"), e.getMessage());
        live.invalidate();
        obtain(service, 2); // 1 is evicted, and its bytes leave the budget
        assertEquals(List.of(2L), service.userIdsOnDisk());
        usedAt(service, 2, clock.instant().minus(Duration.ofHours(5)));
        obtain(service, 3);
        assertEquals(List.of(3L), service.userIdsOnDisk(),
                "the budget followed the eviction: it did not stay full for ever");
    }


    @Test
    void aSweepsMeasurementOfOneWorkspaceIsItsFigureInTheByteBudget() throws IOException
    {
        props.getWorkspace().setMaxCount(0);
        props.getWorkspace().setMaxBytes(1_000_000_000L);
        WorkspaceService service = service();
        obtain(service, 1);
        MockHttpSession live = new MockHttpSession();
        sessions.opened(live, 1, AccessMode.EDIT); // never evictable: the budget alone decides
        // the retention sweep reports what a kept workspace takes: here, the whole budget
        service.measured(1, 1_000_000_000L);
        refused("WORKSPACE_CAPACITY", () -> obtain(service, 2));
        service.measured(1, 0);
        obtain(service, 2);
        assertEquals(List.of(1L, 2L), service.userIdsOnDisk().stream().sorted().toList());
    }


    @Test
    void aSweepsFiguresNeverOverwriteAWorkspaceCreatedMeanwhile() throws IOException
    {
        // RV-P30 L5: the sweep listed the workspaces, then one was created, then the sweep
        // reported ONE total for what it had listed - and the new workspace's bytes were gone
        // from the budget
        props.getWorkspace().setMaxCount(0);
        props.getWorkspace().setMaxBytes(1_000_000_000L);
        WorkspaceService service = service();
        obtain(service, 1);
        sessions.opened(new MockHttpSession(), 1, AccessMode.EDIT);
        obtain(service, 2); // created while the sweep runs
        sessions.opened(new MockHttpSession(), 2, AccessMode.EDIT);
        service.measured(2, 1_000_000_000L); // what it takes: the whole budget
        service.measured(1, 5); // the sweep reports the workspace it had listed
        refused("WORKSPACE_CAPACITY", () -> obtain(service, 3));
        // a figure for a workspace that is gone is not kept (a delete during the sweep)
        service.delete(2);
        service.measured(2, 1_000_000_000L);
        obtain(service, 3);
        assertEquals(List.of(1L, 3L), service.userIdsOnDisk().stream().sorted().toList(),
                "the budget counts the workspaces that are there");
    }


    @Test
    void aNumberedDirectoryThatIsNoWorkspaceCountsForNoCapAndIsReplacedByItsUsersWorkspace()
        throws IOException
    {
        // RV-P30 M3: remains of a failed delete, an operator's mkdir
        props.getWorkspace().setMaxCount(1);
        WorkspaceService service = service();
        Path leftover = Files.createDirectories(service.directoryFor(7));
        Files.writeString(leftover.resolve("remains.txt"), "not a workspace\n");
        Files.createDirectories(service.directoryFor(99));
        assertEquals(List.of(), service.userIdsOnDisk(), "neither is a workspace");
        assertFalse(service.published(7));

        Workspace ws = obtain(service, 7); // not at the cap, and the leftover gives way
        assertEquals(remoteTip(), ws.head());
        assertFalse(Files.exists(leftover.resolve("remains.txt")));
        assertEquals(List.of(7L), service.userIdsOnDisk());
        assertTrue(Files.isDirectory(service.directoryFor(99)), "the other one is left alone");
        assertEquals(List.of(), stagingDirs());
    }


    @Test
    void aWorkspaceThatCannotBeOpenedNeverStopsAnEviction() throws IOException
    {
        // RV-P30 M3: the least recently used candidate has a broken repository - that aborted the
        // eviction, and with it every new author's first save at the cap
        props.getWorkspace().setMaxCount(2);
        WorkspaceService service = service();
        obtain(service, 1);
        usedAt(service, 1, clock.instant().minus(Duration.ofHours(3)));
        Path broken = Files.createDirectories(service.directoryFor(5).resolve(".git"));
        Files.setLastModifiedTime(broken.getParent(),
                FileTime.from(clock.instant().minus(Duration.ofHours(9))));
        assertEquals(List.of(1L, 5L), service.userIdsOnDisk().stream().sorted().toList(),
                "precondition: it counts for the cap (it takes the room)");

        obtain(service, 3);

        assertFalse(service.published(1), "the next candidate was evicted instead");
        assertTrue(Files.isDirectory(broken), "the broken one is never deleted by an eviction");
        assertTrue(service.published(3));
    }


    @Test
    void twoFirstWritesOfOneEditorMakeOneWorkspace() throws Exception
    {
        // RV-P30 L6: two tabs of one author save at once
        WorkspaceService service = service();
        AtomicInteger built = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        hook.set(aStaging ->
        {
            built.incrementAndGet();
            await(release);
        });
        StoreState state = store.refreshNow(null);
        List<Object> outcomes = new CopyOnWriteArrayList<>();
        List<Thread> writers = new ArrayList<>();
        for (int i = 0; i < 2; i++)
        {
            Thread t = new Thread(
                    () -> outcomes.add(attempt(() -> service.obtain(7, "main", "main", state))));
            writers.add(t);
            t.start();
        }
        // the decisive state: one request built the workspace and is parked before the rename;
        // the other waits for the permit (it then FINDS the workspace) - or built one too
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (built.get() + service.waitingCreations() < 2)
        {
            assertTrue(System.nanoTime() < deadline, "the two requests never met");
            Thread.sleep(5);
        }
        release.countDown();
        for (Thread t : writers)
        {
            t.join(20_000);
            assertFalse(t.isAlive());
        }
        assertEquals(1, built.get(), "built once");
        assertEquals(2, outcomes.size());
        assertSame(outcomes.get(0), outcomes.get(1), "both requests work on the one workspace");
        assertSame(service.peek(7), outcomes.get(0));
        assertEquals(List.of(), stagingDirs());
    }


    @Test
    void aCreationWaitedForTooLongSaysWhoseItMayBe() throws Exception
    {
        props.getLimits().setWorkspaceLockWait(Duration.ofMillis(50));
        WorkspaceService service = service();
        CountDownLatch built = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        hook.set(aStaging ->
        {
            built.countDown();
            await(release);
        });
        StoreState state = store.refreshNow(null);
        Thread first = new Thread(() -> attempt(() -> service.obtain(7, "main", "main", state)));
        first.start();
        try
        {
            await(built);
            EditorException busy = refused("WORKSPACE_BUSY",
                    () -> service.obtain(7, "main", "main", state));
            assertTrue(busy.getMessage().contains("yours for another request"),
                    "it may be the user's own, from another tab: " + busy.getMessage());
        }
        finally
        {
            release.countDown();
            first.join(20_000);
        }
    }


    private static void await(CountDownLatch aLatch)
    {
        try
        {
            assertTrue(aLatch.await(20, TimeUnit.SECONDS), "the latch was never released");
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }


    /** What a call answered: its result, or the exception it threw. */
    private static Object attempt(Supplier<Object> aCall)
    {
        try
        {
            return aCall.get();
        }
        catch (RuntimeException e)
        {
            return e;
        }
    }
}
