package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** §5.1.5: untouched AND nothing uncommitted or unpushed ⇒ deleted; anything else ⇒ kept. */
@SuppressWarnings("PMD.CloseResource") // every Workspace is owned by the service under test
class WorkspaceRetentionTest
{

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private WorkspaceService service;

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        service = new WorkspaceService(tmp.resolve("workspaces"), remote.url());
    }


    @AfterEach
    void tearDown()
    {
        service.closeAll();
        remote.close();
    }


    private Workspace open(long aUser)
    {
        return service.workspace(aUser, "main", null);
    }


    @Test
    void anUntouchedCleanWorkspaceIsDeletedAfterTheRetentionPeriod() throws IOException
    {
        open(8);
        open(9);
        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(90));
        WorkspaceRetention.Report now = retention.sweep(Instant.now());
        assertEquals(List.of(), now.deleted());
        assertEquals(2, now.kept().size());
        assertTrue(now.bytesInUse() > 0);

        WorkspaceRetention.Report later = retention.sweep(Instant.now().plus(Duration.ofDays(91)));
        assertEquals(2, later.deleted().size());
        assertFalse(Files.exists(service.directoryFor(8)));
        assertFalse(Files.exists(service.directoryFor(9)));
        assertEquals(0, later.bytesInUse());
    }


    @Test
    void uncommittedOrUnpushedWorkIsNeverDeleted() throws IOException
    {
        Workspace uncommitted = open(8);
        uncommitted.createBranch("f", null);
        uncommitted.write(RemoteRepo.CHECK_A, "x".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(uncommitted.read(RemoteRepo.CHECK_A).orElseThrow()));

        Workspace unpushed = open(9);
        unpushed.createBranch("g", null);
        unpushed.write(RemoteRepo.CHECK_A, "y".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(unpushed.read(RemoteRepo.CHECK_A).orElseThrow()));
        unpushed.commit("local only", "U9", "u9@x.test");

        Workspace pushed = open(10);
        pushed.createBranch("h", null);
        pushed.write(RemoteRepo.CHECK_A, "z".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(pushed.read(RemoteRepo.CHECK_A).orElseThrow()));
        pushed.commit("pushed", "U10", "u10@x.test");
        pushed.push(null);

        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(1));
        WorkspaceRetention.Report r = retention.sweep(Instant.now().plus(Duration.ofDays(400)));
        assertEquals(List.of(10L), r.deleted(), "only the pushed-and-clean one goes");
        assertEquals(List.of(8L, 9L), r.kept());
        assertTrue(Files.exists(service.directoryFor(8)));
        assertTrue(Files.exists(service.directoryFor(9)));
    }


    @Test
    void zeroDaysDisablesTheSweepAndTheHooksDirMustStayEmpty() throws IOException
    {
        open(8);
        WorkspaceRetention off = new WorkspaceRetention(service, Duration.ZERO);
        assertEquals(List.of(), off.sweep(Instant.now().plus(Duration.ofDays(9999))).deleted());
        assertTrue(Files.exists(service.directoryFor(8)));

        Files.writeString(service.hooksDir().resolve("pre-commit"), "#!/bin/sh\n");
        IOException e = assertThrows(IOException.class,
                () -> new WorkspaceService(tmp.resolve("workspaces"), remote.url()));
        assertTrue(e.getMessage().contains("EMPTY"), e.getMessage());
    }


    @Test
    void aNegativeRetentionIsRefusedAtStartup()
    {
        // RS2 / RS-Q2 (a): with a negative retention lastUsed + retention was never after now, so
        // every clean, pushed, unlocked workspace went on each sweep — a mass re-clone on a typo
        open(8);
        IllegalArgumentException direct = assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceRetention(service, Duration.ofDays(-1)));
        assertTrue(direct.getMessage().contains("editor.workspace.retention-days"),
                direct.getMessage());
        EditorProperties props = new EditorProperties();
        props.getWorkspace().setRetentionDays(-1);
        IllegalArgumentException configured = assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceRetention(service, props));
        assertTrue(configured.getMessage().contains("-1"), configured.getMessage());
        props.getWorkspace().setRetentionDays(0);
        new WorkspaceRetention(service, props); // 0 still disables, and is accepted
        assertTrue(Files.exists(service.directoryFor(8)));
    }


    @Test
    void unpushedCommitsOnTheDefaultBranchKeepTheWorkspace() throws IOException, GitAPIException
    {
        // RS8 / RS-Q4 (a): the API refuses commits on the default branch, but a local one made
        // outside it is unpushed work all the same — never deleted, whoever made it
        Workspace ws = open(8);
        Files.writeString(ws.directory().resolve("local.txt"), "local\n");
        try (Git git = Git.open(ws.directory().toFile()))
        {
            git.add().addFilepattern("local.txt").call();
            git.commit().setMessage("local on main").setAuthor("U8", "u8@x.test")
                    .setCommitter("U8", "u8@x.test").call();
        }
        assertEquals("main", ws.currentBranch());
        assertTrue(ws.unpushed("main").unpushed(), "precondition: main is ahead of origin/main");
        assertTrue(ws.status().isClean(), "precondition: nothing uncommitted");

        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(1));
        WorkspaceRetention.Report r = retention.sweep(Instant.now().plus(Duration.ofDays(400)));
        assertEquals(List.of(), r.deleted());
        assertEquals(List.of(8L), r.kept());
        assertTrue(Files.exists(service.directoryFor(8)));
    }


    @Test
    void workspacesReopenFromDiskAfterARestart() throws IOException
    {
        Workspace first = open(8);
        first.createBranch("f", null);
        service.closeAll();
        WorkspaceService restarted = new WorkspaceService(tmp.resolve("workspaces"), remote.url());
        try
        {
            Workspace again = restarted.workspace(8, "main", null);
            assertEquals("f", again.currentBranch(), "the next session resumes the branch");
            assertEquals(List.of(8L), restarted.userIdsOnDisk());
        }
        finally
        {
            restarted.closeAll();
        }
    }


    @Test
    void aWorkspaceInUseIsKeptAndADeletedOneIsRetired() throws Exception
    {
        // security review L10: the check and the deletion happen in ONE lock hold; a workspace
        // whose lock a request holds is in use
        Workspace ws = open(8);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread request = new Thread(() ->
        {
            ws.lock().lock();
            try
            {
                locked.countDown();
                release.await();
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
            finally
            {
                ws.lock().unlock();
            }
        });
        request.start();
        locked.await();
        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(1));
        Instant late = Instant.now().plus(Duration.ofDays(400));
        assertEquals(List.of(8L), retention.sweep(late).kept(), "held by a request: kept");
        assertFalse(ws.isRetired());
        release.countDown();
        request.join(10_000);
        assertEquals(List.of(8L), retention.sweep(late).deleted());
        assertTrue(ws.isRetired(), "a request still holding the old object finds it retired");
        assertFalse(Files.exists(service.directoryFor(8)));
    }


    @Test
    void handingOutAWorkspaceWritesNothingOutsideItsLock() throws Exception
    {
        // review drift: workspace() wrote .git/config (the identity) and the last-use marker
        // BEFORE the caller took the lock, racing a push's config save under it
        Workspace ws = open(8);
        Path config = ws.directory().resolve(".git/config");
        Path marker = ws.directory().resolve(".git").resolve(Workspace.LAST_USED_MARKER);
        Files.setLastModifiedTime(marker, FileTime.from(Instant.EPOCH));
        byte[] configBefore = Files.readAllBytes(config);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread push = new Thread(() ->
        {
            ws.lock().lock();
            try
            {
                held.countDown();
                release.await();
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
            finally
            {
                ws.lock().unlock();
            }
        });
        push.start();
        held.await();
        try
        {
            assertSame(ws, open(8), "the same workspace, handed out while another holds it");
            assertArrayEquals(configBefore, Files.readAllBytes(config), "config untouched");
            assertEquals(FileTime.from(Instant.EPOCH), Files.getLastModifiedTime(marker),
                    "marker untouched");
            assertThrows(IllegalStateException.class, () -> ws.markUsedBy("U8", "u8@x.test"),
                    "marking needs the lock");
        }
        finally
        {
            release.countDown();
            push.join(10_000);
        }
        ws.lock().lock();
        try
        {
            ws.markUsedBy("U8", "u8@x.test");
        }
        finally
        {
            ws.lock().unlock();
        }
        assertTrue(Files.readString(config).contains("U8"), "the identity, under the lock");
        assertNotEquals(FileTime.from(Instant.EPOCH), Files.getLastModifiedTime(marker));
    }

    /** What a {@code System.Logger} records (it is backed by java.util.logging here). */
    static final class LogCapture extends Handler implements AutoCloseable
    {

        private final Logger logger;

        private final @Nullable Level previous;

        final List<LogRecord> records = new CopyOnWriteArrayList<>();

        LogCapture(Class<?> aSource)
        {
            logger = Logger.getLogger(aSource.getName());
            previous = logger.getLevel();
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }


        @Override
        public void publish(LogRecord aRecord)
        {
            records.add(aRecord);
        }


        @Override
        public void flush()
        {
            // records are kept in memory
        }


        @Override
        public void close()
        {
            logger.removeHandler(this);
            logger.setLevel(previous);
        }
    }

    @Test
    void theScheduledSweepLogsItsOutcomeInMebibytes() throws IOException
    {
        Workspace ws = open(8);
        // three MiB of untracked weight, so the logged figure is no rounding accident
        Files.write(ws.directory().resolve("weight.bin"), new byte[3 * 1024 * 1024]);
        long bytes = WorkspaceRetention.size(service.directoryFor(8));
        try (LogCapture log = new LogCapture(WorkspaceRetention.class))
        {
            new WorkspaceRetention(service, Duration.ofDays(90)).scheduledSweep();
            assertEquals(1, log.records.size());
            LogRecord r = log.records.get(0);
            assertEquals(Level.INFO, r.getLevel());
            assertTrue(r.getMessage().startsWith("workspace retention:"), r.getMessage());
            assertArrayEquals(new Object[]
            {
                    0, 1, bytes / (1024 * 1024)
            }, r.getParameters());
            assertEquals(3L, bytes / (1024 * 1024), "precondition: three whole MiB");
        }
    }


    @Test
    void aFailedScheduledSweepIsLoggedNotThrown() throws IOException
    {
        // a numbered directory that is no workspace cannot be opened: the sweep fails
        Files.createDirectories(service.directoryFor(77));
        try (LogCapture log = new LogCapture(WorkspaceRetention.class))
        {
            new WorkspaceRetention(service, Duration.ofDays(1)).scheduledSweep();
            assertEquals(1, log.records.size());
            LogRecord r = log.records.get(0);
            assertEquals(Level.WARNING, r.getLevel());
            assertEquals("workspace retention sweep failed", r.getMessage());
            assertInstanceOf(IOException.class, r.getThrown());
            assertTrue(r.getThrown().getMessage().startsWith("opening the workspace of user 77"),
                    r.getThrown().getMessage());
        }
    }


    @Test
    void aSweepLeavesNoLockHeld() throws IOException
    {
        Workspace ws = open(8);
        new WorkspaceRetention(service, Duration.ofDays(90)).sweep(Instant.now());
        assertFalse(ws.lock().isLocked(), "the check released the lock it took");
    }


    @Test
    void theSizeCountsFilesOnly() throws IOException
    {
        Path dir = Files.createDirectories(tmp.resolve("sized").resolve("sub"));
        Files.write(dir.resolve("a.bin"), new byte[10]);
        Files.write(dir.getParent().resolve("b.bin"), new byte[5]);
        assertEquals(15, WorkspaceRetention.size(dir.getParent()));
        assertEquals(0, WorkspaceRetention.size(tmp.resolve("nowhere")));
    }


    @Test
    void aWorkspaceOnlyOnDiskIsSweptAfterARestart() throws IOException
    {
        open(8);
        service.closeAll();
        WorkspaceService restarted = new WorkspaceService(tmp.resolve("workspaces"), remote.url());
        try
        {
            WorkspaceRetention.Report r = new WorkspaceRetention(restarted, Duration.ofDays(1))
                    .sweep(Instant.now().plus(Duration.ofDays(400)));
            assertEquals(List.of(8L), r.deleted());
            assertFalse(Files.exists(restarted.directoryFor(8)));
        }
        finally
        {
            restarted.closeAll();
        }
    }


    @Test
    void aWorkspaceThatCannotBeOpenedFailsByItsUser() throws IOException
    {
        Files.createDirectories(service.directoryFor(77));
        IOException e = assertThrows(IOException.class, () -> service.openQuietly(77));
        assertTrue(e.getMessage().startsWith("opening the workspace of user 77 failed"),
                e.getMessage());
    }


    @Test
    void aWorkspaceOnlyOnDiskCanBeDeleted() throws IOException
    {
        open(9);
        service.closeAll();
        WorkspaceService restarted = new WorkspaceService(tmp.resolve("workspaces"), remote.url());
        try
        {
            restarted.delete(9);
            assertFalse(Files.exists(restarted.directoryFor(9)));
            assertEquals(List.of(), restarted.userIdsOnDisk());
        }
        finally
        {
            restarted.closeAll();
        }
    }


    @Test
    void closeAllForgetsTheWorkspacesAndReleasesTheirFiles() throws IOException
    {
        Workspace ws = open(8);
        String prefix = WorkspaceTest.prefixOf(ws.directory());
        assertTrue(WorkspaceTest.openFilesUnder(prefix) > 0, "precondition: a pack is open");
        service.closeAll();
        assertEquals(null, service.peek(8), "forgotten");
        assertEquals(0, WorkspaceTest.openFilesUnder(prefix), "closed");
        assertTrue(Files.exists(service.directoryFor(8)), "the directory stays on disk");
    }


    @Test
    void aDeletedWorkspaceReleasesItsFiles() throws IOException
    {
        Workspace ws = open(8);
        String prefix = WorkspaceTest.prefixOf(ws.directory());
        assertTrue(WorkspaceTest.openFilesUnder(prefix) > 0, "precondition: a pack is open");
        service.delete(8);
        assertEquals(0, WorkspaceTest.openFilesUnder(prefix),
                "nothing of the deleted tree stays open");
    }
}
