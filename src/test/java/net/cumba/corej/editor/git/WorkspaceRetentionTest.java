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
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.ActiveSessions;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.Stores;
import net.cumba.corej.editor.testing.TestClock;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpSession;

/** §5.1.5: untouched AND nothing uncommitted or unpushed ⇒ deleted; anything else ⇒ kept. */
@SuppressWarnings("PMD.CloseResource") // every Workspace is owned by the service under test
class WorkspaceRetentionTest
{

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private WorkspaceService service;

    /** The shared store the workspaces are built on. */
    private SharedStore store;

    private final ActiveSessions sessions = new ActiveSessions();

    /** The tombstones under the same root, shared by the services and the sweeps of a test. */
    private EvictionTombstones tombstones;

    /** A workspace's fetch: ask the remote now, through the store. */
    private StoreState forge()
    {
        return store.refreshNow(null);
    }


    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        store = new SharedStore(tmp.resolve("workspaces").resolve(SharedStore.DIR), remote.url(),
                tmp.resolve("workspaces").resolve(WorkspaceService.HOOKS_DIR),
                Workspace.DEFAULT_GIT_TIMEOUT_SECONDS, Duration.ofSeconds(30),
                InstantSource.system(), SharedStore.NO_HOOK);
        tombstones = new EvictionTombstones(props());
        service = newService();
    }


    @AfterEach
    void tearDown()
    {
        service.closeAll();
        store.close();
        remote.close();
    }


    private EditorProperties props()
    {
        EditorProperties p = new EditorProperties();
        p.getRepository().setUrl(remote.url());
        p.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        p.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        return p;
    }


    /** A service over the workspaces on disk, as after a (re)start; nobody has a live session. */
    private WorkspaceService newService() throws IOException
    {
        EditorProperties p = props();
        return new WorkspaceService(p, store, sessions, tombstones, InstantSource.system());
    }


    /** The one-off migration as after it ran (its marker is there): the sweep may delete. */
    private LegacyWorkspaceMigration migrated(SharedStore aStore) throws IOException
    {
        Path root = tmp.resolve("workspaces");
        Files.createDirectories(root);
        Files.writeString(root.resolve(LegacyWorkspaceMigration.MARKER), "ran\n");
        return new LegacyWorkspaceMigration(service, aStore, sessions, Runnable::run);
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
        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(90),
                Duration.ZERO, sessions, tombstones);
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
        uncommitted.createBranch("f", this::forge);
        uncommitted.write(RemoteRepo.CHECK_A, "x".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(uncommitted.read(RemoteRepo.CHECK_A).orElseThrow()));

        Workspace unpushed = open(9);
        unpushed.createBranch("g", this::forge);
        unpushed.write(RemoteRepo.CHECK_A, "y".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(unpushed.read(RemoteRepo.CHECK_A).orElseThrow()));
        unpushed.commit("local only", "U9", "u9@x.test");

        Workspace pushed = open(10);
        pushed.createBranch("h", this::forge);
        pushed.write(RemoteRepo.CHECK_A, "z".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(pushed.read(RemoteRepo.CHECK_A).orElseThrow()));
        pushed.commit("pushed", "U10", "u10@x.test");
        pushed.push(null);

        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(1),
                Duration.ZERO, sessions, tombstones);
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
        WorkspaceRetention off = new WorkspaceRetention(service, Duration.ZERO, Duration.ZERO,
                sessions, tombstones);
        assertEquals(List.of(), off.sweep(Instant.now().plus(Duration.ofDays(9999))).deleted());
        assertTrue(Files.exists(service.directoryFor(8)));

        Files.writeString(service.hooksDir().resolve("pre-commit"), "#!/bin/sh\n");
        IOException e = assertThrows(IOException.class, this::newService);
        assertTrue(e.getMessage().contains("EMPTY"), e.getMessage());
    }


    @Test
    void aNegativeRetentionIsRefusedAtStartup() throws IOException
    {
        // RS2 / RS-Q2 (a): with a negative retention lastUsed + retention was never after now, so
        // every clean, pushed, unlocked workspace went on each sweep — a mass re-clone on a typo
        open(8);
        IllegalArgumentException direct = assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceRetention(service, Duration.ofDays(-1), Duration.ZERO, sessions,
                        tombstones));
        assertTrue(direct.getMessage().contains("editor.workspace.retention-clean"),
                direct.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRetention(service,
                Duration.ZERO, Duration.ofDays(-7), sessions, tombstones));
        // and the settings refuse it before a sweep is ever built, each under its own name
        EditorProperties props = props();
        for (String key : List.of("retention-clean", "retention-with-work", "retention-days"))
        {
            IllegalArgumentException configured = assertThrows(IllegalArgumentException.class, () ->
            {
                switch (key)
                {
                case "retention-clean" -> props.getWorkspace()
                        .setRetentionClean(Duration.ofDays(-1));
                case "retention-with-work" -> props.getWorkspace()
                        .setRetentionWithWork(Duration.ofDays(-1));
                default -> props.getWorkspace().setRetentionDays(-1);
                }
            });
            assertTrue(configured.getMessage().contains("editor.workspace." + key),
                    configured.getMessage());
            // the refused value is named: -1 (days), or the duration of minus one day
            assertTrue(
                    configured.getMessage()
                            .endsWith("retention-days".equals(key) ? "not -1" : "not PT-24H"),
                    configured.getMessage());
        }
        // 0 is accepted for each, and disables that retention
        props.getWorkspace().setRetentionClean(Duration.ZERO);
        props.getWorkspace().setRetentionWithWork(Duration.ZERO);
        Stores stores = Stores.of(props);
        WorkspaceRetention off = new WorkspaceRetention(service, props, sessions, tombstones,
                stores.store(), stores.trees(), migrated(stores.store()));
        assertDoesNotDelete(off);
        assertTrue(Files.exists(service.directoryFor(8)));
    }


    private static void assertDoesNotDelete(WorkspaceRetention aRetention)
    {
        try
        {
            assertEquals(List.of(),
                    aRetention.sweep(Instant.now().plus(Duration.ofDays(9999))).deleted());
        }
        catch (IOException e)
        {
            throw new java.io.UncheckedIOException(e);
        }
    }

    // ---- the two retentions (RO-Q4, RO-Q5 (c)) ---------------------------------------------

    /** When the workspaces of these tests were last used. */
    private static final Instant USED = Instant.parse("2026-11-01T09:00:00Z");

    private void usedAt(long aUser, Instant aAt) throws IOException
    {
        Files.setLastModifiedTime(
                service.directoryFor(aUser).resolve(".git").resolve(Workspace.LAST_USED_MARKER),
                FileTime.from(aAt));
    }


    private WorkspaceRetention asRuled()
    {
        return new WorkspaceRetention(service, Duration.ofDays(1), Duration.ofDays(7), sessions,
                tombstones);
    }


    /** A workspace with one unpushed commit on {@code feat} and one uncommitted file. */
    private CommitInfo withWork(long aUser) throws IOException
    {
        Workspace ws = open(aUser);
        ws.createBranch("feat", this::forge);
        ws.write(RemoteRepo.CHECK_A, "Core: committed\n".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(ws.read(RemoteRepo.CHECK_A).orElseThrow()));
        CommitInfo commit = ws.commit("never pushed", "U" + aUser, "u@x.test");
        ws.write(RemoteRepo.CHECK_B, "Core: not even committed\n".getBytes(StandardCharsets.UTF_8),
                Workspace.blobId(ws.read(RemoteRepo.CHECK_B).orElseThrow()));
        return commit;
    }


    @Test
    void aCleanWorkspaceIsDeletedAfterOneDayWithoutUse() throws IOException
    {
        open(8);
        usedAt(8, USED);
        WorkspaceRetention retention = asRuled();
        assertEquals(List.of(8L), retention.sweep(USED.plus(Duration.ofHours(23))).kept());
        assertTrue(tombstones.read(8).isEmpty());
        assertEquals(List.of(8L), retention.sweep(USED.plus(Duration.ofDays(1))).deleted(),
                "at one day");
        assertFalse(Files.exists(service.directoryFor(8)));
        EvictionTombstones.Tombstone t = tombstones.read(8).orElseThrow();
        assertEquals("main", t.branch());
        assertEquals(remote.tip("main").name(), t.head());
        assertEquals(USED.plus(Duration.ofDays(1)), t.at());
        assertEquals("deleted after 1 day without use", t.reason());
        assertFalse(t.lostWork(), "it held none");
    }


    @Test
    void unsavedWorkIsKeptThroughTheCleanRetentionAndDeletedAndLostAfterSevenDays()
        throws IOException
    {
        // RO-Q5 (c), owner: "7day not saved, it gets deleted and is lost"
        CommitInfo commit = withWork(9);
        usedAt(9, USED);
        WorkspaceRetention retention = asRuled();
        Instant almost = USED.plus(Duration.ofDays(6)).plus(Duration.ofHours(23));
        assertEquals(List.of(9L), retention.sweep(almost).kept(),
                "the clean retention never touches work, and seven days are not over");
        assertEquals("Core: not even committed\n",
                Files.readString(service.directoryFor(9).resolve(RemoteRepo.CHECK_B)),
                "the work is intact");
        assertTrue(tombstones.read(9).isEmpty());

        Instant over = USED.plus(Duration.ofDays(7)).plusSeconds(1);
        try (LogCapture log = new LogCapture(WorkspaceRetention.class))
        {
            assertEquals(List.of(9L), retention.sweep(over).deleted());
            assertTrue(log.records.stream()
                    .anyMatch(r -> r.getLevel() == Level.INFO && r.getMessage().contains("LOST")
                            && List.of(r.getParameters()).contains(List.of("feat"))),
                    "the loss is logged with the branches: " + log.records);
        }
        assertFalse(Files.exists(service.directoryFor(9)), "the directory, and the work, is gone");
        EvictionTombstones.Tombstone t = tombstones.read(9).orElseThrow();
        assertEquals("deleted after 7 days without use", t.reason());
        assertEquals(List.of("feat"), t.lostBranches());
        assertEquals(1, t.lostUncommitted());
        assertTrue(t.lostWork());
        assertEquals("feat", t.branch());
        assertEquals(commit.sha(), t.head());
        assertEquals(over, t.at());
    }


    @Test
    void aLiveSessionKeepsAWorkspaceWhateverItsAge() throws IOException
    {
        withWork(9);
        open(8);
        usedAt(9, USED);
        usedAt(8, USED);
        MockHttpSession editor = new MockHttpSession();
        MockHttpSession reader = new MockHttpSession();
        sessions.opened(editor, 9, AccessMode.EDIT);
        sessions.opened(reader, 8, AccessMode.READ_ONLY);
        Instant over = USED.plus(Duration.ofDays(7)).plusSeconds(1);
        WorkspaceRetention.Report r = asRuled().sweep(over);
        assertEquals(List.of(), r.deleted(), "their users are logged in");
        assertEquals(List.of(8L, 9L), r.kept().stream().sorted().toList());
        assertTrue(tombstones.read(9).isEmpty());
        editor.invalidate();
        assertEquals(List.of(9L), asRuled().sweep(over).deleted(), "until the session ends");
        assertTrue(Files.exists(service.directoryFor(8)), "the other user is still logged in");
    }


    @Test
    void aWorkspaceUsedAgainStartsItsRetentionAgain() throws IOException
    {
        open(8);
        usedAt(8, USED);
        usedAt(8, USED.plus(Duration.ofHours(20))); // a request used it
        WorkspaceRetention retention = asRuled();
        assertEquals(List.of(8L), retention.sweep(USED.plus(Duration.ofHours(30))).kept());
        assertEquals(List.of(8L), retention.sweep(USED.plus(Duration.ofHours(44))).deleted());
    }


    @Test
    void aReviewedBranchTheForgeDeletedNoLongerPinsItsWorkspace()
        throws IOException, GitAPIException
    {
        // RO-F19 (test 12, the retention arm): a branch switched to for a review and deleted on
        // the forge since counted as unpushed for ever, so this workspace was never reclaimed
        remote.commitAndPush("feat", Map.of(RemoteRepo.CHECK_F, "Core: feat\n"),
                "a colleague's work");
        Workspace ws = open(8);
        ws.fetch(this::forge);
        ws.switchBranch("feat");
        ws.switchBranch("main");
        remote.deleteRemoteBranch("feat");
        ws.fetch(this::forge); // prunes origin/feat
        usedAt(8, USED);
        assertEquals(List.of(8L), asRuled().sweep(USED.plus(Duration.ofDays(1))).deleted(),
                "everything in it was on the forge: it expires as a clean workspace");
        assertFalse(tombstones.read(8).orElseThrow().lostWork());
    }


    @Test
    void theDeprecatedRetentionDaysIsTheCleanRetentionAndSaysSoInTheLog() throws IOException
    {
        EditorProperties props = props();
        assertEquals(Duration.ofDays(1), props.getWorkspace().getRetentionClean(), "the default");
        assertEquals(Duration.ofDays(7), props.getWorkspace().getRetentionWithWork());
        assertEquals(null, props.getWorkspace().getRetentionDays(), "unset unless configured");
        Stores stores = Stores.of(props);
        try (LogCapture log = new LogCapture(WorkspaceRetention.class))
        {
            new WorkspaceRetention(service, props, sessions, tombstones, stores.store(),
                    stores.trees(), migrated(stores.store()));
            assertEquals(List.of(), log.records, "nothing to warn about");
            props.getWorkspace().setRetentionDays(3);
            assertEquals(Duration.ofDays(3), props.getWorkspace().getRetentionClean());
            WorkspaceRetention old = new WorkspaceRetention(service, props, sessions, tombstones,
                    stores.store(), stores.trees(), migrated(stores.store()));
            assertEquals(1, log.records.size(), log.records.toString());
            assertEquals(Level.WARNING, log.records.get(0).getLevel());
            assertTrue(log.records.get(0).getMessage().contains("retention-days is deprecated")
                    && log.records.get(0).getMessage().contains("retention-clean"));
            open(8);
            usedAt(8, USED);
            assertEquals(List.of(8L), old.sweep(USED.plus(Duration.ofDays(2))).kept());
            assertEquals(List.of(8L), old.sweep(USED.plus(Duration.ofDays(3))).deleted());
        }
    }


    @Test
    void aRetentionIsNamedInWholeUnits()
    {
        assertEquals("1 day", WorkspaceRetention.words(Duration.ofDays(1)));
        assertEquals("7 days", WorkspaceRetention.words(Duration.ofDays(7)));
        assertEquals("36 hours", WorkspaceRetention.words(Duration.ofHours(36)));
        assertEquals("1 hour", WorkspaceRetention.words(Duration.ofHours(1)));
        assertEquals("90 minutes", WorkspaceRetention.words(Duration.ofMinutes(90)));
        assertEquals("1 minute", WorkspaceRetention.words(Duration.ofSeconds(30)));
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

        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(1),
                Duration.ZERO, sessions, tombstones);
        WorkspaceRetention.Report r = retention.sweep(Instant.now().plus(Duration.ofDays(400)));
        assertEquals(List.of(), r.deleted());
        assertEquals(List.of(8L), r.kept());
        assertTrue(Files.exists(service.directoryFor(8)));
    }


    @Test
    void workspacesReopenFromDiskAfterARestart() throws IOException
    {
        Workspace first = open(8);
        first.createBranch("f", this::forge);
        service.closeAll();
        WorkspaceService restarted = newService();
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
        WorkspaceRetention retention = new WorkspaceRetention(service, Duration.ofDays(1),
                Duration.ZERO, sessions, tombstones);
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
    void theSweepDropsIdleTreesAndReportsTheSharedStoreWithAWarningAboveItsPackLimit()
        throws IOException, GitAPIException
    {
        TestClock clock = new TestClock();
        SharedStore store = new SharedStore(tmp.resolve("workspaces").resolve(SharedStore.DIR),
                remote.url(), tmp.resolve("hooks"), Workspace.DEFAULT_GIT_TIMEOUT_SECONDS,
                Duration.ofSeconds(30), clock, SharedStore.NO_HOOK);
        try
        {
            RefTrees trees = new RefTrees(c -> new SnapshotSource(store.repository(), c),
                    Duration.ofHours(2), clock);
            trees.source(store.refreshNow(null).heads().get("main"));
            remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: 2\n"), "two");
            trees.source(store.refreshNow(null).heads().get("main"));
            assertEquals(2, store.report().packs(), "precondition: two non-empty fetches");
            clock.advance(Duration.ofHours(3));

            try (LogCapture log = new LogCapture(WorkspaceRetention.class))
            {
                new WorkspaceRetention(service, Duration.ZERO, Duration.ZERO, sessions, tombstones,
                        store, trees, 1, () -> true).sweepSharedStore();
                assertEquals(Set.of(), trees.commits(), "both trees were idle 3 h");
                assertEquals(2, log.records.size());
                LogRecord info = log.records.get(0);
                assertEquals(Level.INFO, info.getLevel());
                assertTrue(info.getMessage().startsWith("shared store:"), info.getMessage());
                assertArrayEquals(new Object[]
                {
                        store.report().bytes() / (1024 * 1024), 2
                }, info.getParameters());
                LogRecord warning = log.records.get(1);
                assertEquals(Level.WARNING, warning.getLevel(), "2 packs, the limit is 1");
                assertTrue(warning.getMessage().contains("editor.shared-store.warn-packs"),
                        warning.getMessage());
                assertTrue(warning.getMessage().contains("do NOT run git gc"),
                        "the warning says what NOT to do about it: " + warning.getMessage());
                assertArrayEquals(new Object[]
                {
                        2, 1
                }, warning.getParameters());
            }
            try (LogCapture log = new LogCapture(WorkspaceRetention.class))
            {
                new WorkspaceRetention(service, Duration.ZERO, Duration.ZERO, sessions, tombstones,
                        store, trees, 2, () -> true).sweepSharedStore();
                new WorkspaceRetention(service, Duration.ZERO, Duration.ZERO, sessions, tombstones,
                        store, trees, 0, () -> true).sweepSharedStore();
                assertEquals(2, log.records.size(), "at the limit, and with the warning off");
                assertTrue(log.records.stream().allMatch(r -> r.getLevel() == Level.INFO));
            }
        }
        finally
        {
            store.close();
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
            new WorkspaceRetention(service, Duration.ofDays(90), Duration.ZERO, sessions,
                    tombstones).scheduledSweep();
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
    void aWorkspaceThatCannotBeOpenedIsKeptAndNeverStopsTheSweep() throws IOException
    {
        // RV-P30 M3: one numbered directory with a broken repository aborted the whole sweep, so
        // nothing behind it was ever reclaimed
        Path broken = Files.createDirectories(service.directoryFor(7).resolve(".git"));
        Files.setLastModifiedTime(broken.getParent(),
                FileTime.from(Instant.now().minus(Duration.ofDays(2))));
        open(8);
        open(9);
        try (LogCapture log = new LogCapture(WorkspaceRetention.class))
        {
            WorkspaceRetention.Report r = new WorkspaceRetention(service, Duration.ofDays(1),
                    Duration.ZERO, sessions, tombstones)
                            .sweep(Instant.now().plus(Duration.ofDays(2)));
            assertEquals(List.of(8L, 9L), r.deleted().stream().sorted().toList(),
                    "the workspaces beside the broken one are swept");
            assertEquals(List.of(7L), r.kept());
            List<LogRecord> warnings = log.records.stream()
                    .filter(l -> l.getLevel() == Level.WARNING).toList();
            assertEquals(1, warnings.size(), log.records.toString());
            assertTrue(warnings.get(0).getMessage().startsWith("workspace of user 7 kept"),
                    warnings.get(0).getMessage());
            assertInstanceOf(IOException.class, warnings.get(0).getThrown());
        }
        assertTrue(Files.exists(service.directoryFor(7)), "kept: it is not ours to judge");
    }


    @Test
    void aNumberedDirectoryWithoutARepositoryIsNoWorkspaceToTheSweep() throws IOException
    {
        Files.createDirectories(service.directoryFor(77));
        Files.setLastModifiedTime(service.directoryFor(77),
                FileTime.from(Instant.now().minus(Duration.ofDays(2))));
        try (LogCapture log = new LogCapture(WorkspaceRetention.class))
        {
            new WorkspaceRetention(service, Duration.ofDays(1), Duration.ZERO, sessions, tombstones)
                    .scheduledSweep();
            assertEquals(List.of(),
                    log.records.stream().filter(l -> l.getLevel() == Level.WARNING).toList(),
                    "nothing failed");
        }
        assertEquals(List.of(), service.userIdsOnDisk());
        assertTrue(Files.exists(service.directoryFor(77)), "and it is left alone");
    }


    @Test
    void nothingIsDeletedBeforeTheMigrationOfPreStoreWorkspacesRan() throws IOException
    {
        // RV-P30 M2: the migration starts the retention of what it keeps (it touches it). A sweep
        // that runs first - a private repository, nobody logged in since the upgrade - would
        // judge by a last use from before the upgrade
        withWork(9);
        open(8);
        usedAt(9, USED);
        usedAt(8, USED);
        Instant late = USED.plus(Duration.ofDays(30));
        WorkspaceRetention before = new WorkspaceRetention(service, Duration.ofDays(1),
                Duration.ofDays(7), sessions, tombstones, null, null, 0, () -> false);
        WorkspaceRetention.Report r = before.sweep(late);
        assertEquals(List.of(), r.deleted());
        assertEquals(List.of(8L, 9L), r.kept().stream().sorted().toList());
        assertTrue(r.bytesInUse() > 0, "it still measures");
        assertTrue(tombstones.read(8).isEmpty() && tombstones.read(9).isEmpty());
        assertEquals(List.of(8L, 9L), asRuled().sweep(late).deleted().stream().sorted().toList(),
                "after the migration the two retentions apply");
    }


    @Test
    void anExplicitRetentionDaysZeroStillMeansNeverForUnsavedWork() throws IOException
    {
        // RV-P30 M2 (coordinator): retention-days: 0 meant "never delete"; an installation that
        // set it must not find its users' unsaved work deleted by a NEW default of seven days
        EditorProperties props = props();
        props.getWorkspace().setRetentionDays(0);
        assertEquals(Duration.ZERO, props.getWorkspace().getRetentionClean());
        assertEquals(Duration.ZERO, props.getWorkspace().getRetentionWithWork(),
                "the old \"never\" covers unsaved work too");
        Stores stores = Stores.of(props);
        withWork(9);
        open(8);
        usedAt(9, USED);
        usedAt(8, USED);
        try (LogCapture log = new LogCapture(WorkspaceRetention.class))
        {
            WorkspaceRetention never = new WorkspaceRetention(service, props, sessions, tombstones,
                    stores.store(), stores.trees(), migrated(stores.store()));
            assertEquals(1, log.records.size());
            assertTrue(
                    String.valueOf(log.records.get(0).getParameters()[1]).contains("never deleted"),
                    "said at start: " + log.records);
            assertEquals(List.of(), never.sweep(USED.plus(Duration.ofDays(400))).deleted());
        }
        // an explicit retention-with-work wins over the old key
        props.getWorkspace().setRetentionWithWork(Duration.ofDays(3));
        assertEquals(Duration.ofDays(3), props.getWorkspace().getRetentionWithWork());
        // and any other retention-days leaves the new default for unsaved work
        props = props();
        props.getWorkspace().setRetentionDays(30);
        assertEquals(Duration.ofDays(7), props.getWorkspace().getRetentionWithWork());
    }


    @Test
    void aSweepLeavesNoLockHeld() throws IOException
    {
        Workspace ws = open(8);
        new WorkspaceRetention(service, Duration.ofDays(90), Duration.ZERO, sessions, tombstones)
                .sweep(Instant.now());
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
        WorkspaceService restarted = newService();
        try
        {
            WorkspaceRetention.Report r = new WorkspaceRetention(restarted, Duration.ofDays(1),
                    Duration.ZERO, sessions, tombstones)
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
        WorkspaceService restarted = newService();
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
    void closeAllForgetsTheWorkspacesAndReleasesTheirFiles() throws IOException, GitAPIException
    {
        String prefix = WorkspaceTest.prefixOf(openWithAPackOfItsOwn(8).directory());
        assertTrue(WorkspaceTest.openFilesUnder(prefix) > 0, "precondition: a pack is open");
        service.closeAll();
        assertEquals(null, service.peek(8), "forgotten");
        assertEquals(0, WorkspaceTest.openFilesUnder(prefix), "closed");
        assertTrue(Files.exists(service.directoryFor(8)), "the directory stays on disk");
    }


    @Test
    void aDeletedWorkspaceReleasesItsFiles() throws IOException, GitAPIException
    {
        String prefix = WorkspaceTest.prefixOf(openWithAPackOfItsOwn(8).directory());
        assertTrue(WorkspaceTest.openFilesUnder(prefix) > 0, "precondition: a pack is open");
        service.delete(8);
        assertEquals(0, WorkspaceTest.openFilesUnder(prefix),
                "nothing of the deleted tree stays open");
    }


    /**
     * A workspace that holds a pack of its own and has it open: one from before the shared store (a
     * workspace on the store borrows its history and holds no pack to keep open).
     */
    private Workspace openWithAPackOfItsOwn(long aUser) throws IOException, GitAPIException
    {
        WorkspaceTest.legacyClone(remote, service.directoryFor(aUser));
        Workspace ws = service.openQuietly(aUser);
        assertTrue(ws.headSnapshot().read(RemoteRepo.CHECK_A).isPresent());
        return ws;
    }
}
