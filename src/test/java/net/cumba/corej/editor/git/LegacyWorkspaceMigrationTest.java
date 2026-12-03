package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.ActiveSessions;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.eclipse.jgit.api.CreateBranchCommand.SetupUpstreamMode;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpSession;

/**
 * PLAN-bugfix-rule-editor-no-storage-for-readonly 3.5, test 13: the workspaces from before the
 * shared store — full clones, one per login — are reclaimed once, right after the store's first
 * fetch, unless they hold work or their user is logged in.
 */
@SuppressWarnings("PMD.CloseResource") // every Workspace is owned by the WorkspaceService
class LegacyWorkspaceMigrationTest
{

    /** (i) a read-only user's: on a reviewed branch the forge deleted since, nothing made here. */
    private static final long REVIEWER = 1;

    /** (ii) holding a local commit that was never on the forge. */
    private static final long AUTHOR = 2;

    /** (iii) clean, but its user is logged in. */
    private static final long LOGGED_IN = 3;

    /** (iv) clean, on the default branch, its user away. */
    private static final long IDLE = 4;

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private EditorProperties props;

    private SharedStore store;

    private final ActiveSessions sessions = new ActiveSessions();

    private EvictionTombstones tombstones;

    private WorkspaceService service;

    private final MockHttpSession live = new MockHttpSession();

    /** What the migration was asked to run, in order: run by the test, as the executor would. */
    private final List<Runnable> scheduled = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        remote.commitAndPush("feat", Map.of(RemoteRepo.CHECK_F, "Core: under review\n"),
                "a colleague's work");
        props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        Path root = props.workspaceRootPath();

        // (i): reviewed feat; the forge then deleted it (squash-merged elsewhere, or dropped) and
        // the workspace's own fetch pruned the tracking ref — all before there was a store
        try (Git g = Git.open(legacy(root, REVIEWER).toFile()))
        {
            g.checkout().setCreateBranch(true).setName("feat").setStartPoint("origin/feat")
                    .setUpstreamMode(SetupUpstreamMode.TRACK).call();
            g.checkout().setName("main").call();
            remote.deleteRemoteBranch("feat");
            g.fetch().setRemote("origin").setRemoveDeletedRefs(true).call();
            assertEquals(null, g.getRepository().exactRef(Constants.R_REMOTES + "origin/feat"),
                    "precondition: the tracking ref is pruned");
        }
        // (ii): a commit made here, never pushed
        try (Git g = Git.open(legacy(root, AUTHOR).toFile()))
        {
            g.checkout().setCreateBranch(true).setName("mine").call();
            Files.writeString(root.resolve(Long.toString(AUTHOR)).resolve(RemoteRepo.CHECK_A),
                    "Core: mine\n");
            g.add().addFilepattern(RemoteRepo.CHECK_A).call();
            g.commit().setMessage("never pushed").setAuthor("A", "a@x.test")
                    .setCommitter("A", "a@x.test").call();
        }
        legacy(root, LOGGED_IN);
        legacy(root, IDLE);
        sessions.opened(live, LOGGED_IN, AccessMode.EDIT);

        store = new SharedStore(props);
        tombstones = new EvictionTombstones(props);
        service = new WorkspaceService(props, store, sessions, tombstones, InstantSource.system());
    }


    @AfterEach
    void tearDown()
    {
        service.closeAll();
        store.close();
        remote.close();
    }


    private Path legacy(Path aRoot, long aUser) throws IOException, GitAPIException
    {
        return WorkspaceTest.legacyClone(remote, aRoot.resolve(Long.toString(aUser)));
    }


    private LegacyWorkspaceMigration migration()
    {
        return new LegacyWorkspaceMigration(service, store, sessions, scheduled::add);
    }


    private Path marker()
    {
        return props.workspaceRootPath().resolve(LegacyWorkspaceMigration.MARKER);
    }


    private List<Long> onDisk() throws IOException
    {
        return service.userIdsOnDisk().stream().sorted().toList();
    }


    @Test
    void afterTheFirstFetchOnlyWorkspacesWithoutWorkAndWithoutALiveUserAreDeleted()
        throws IOException
    {
        java.time.Instant started = java.time.Instant.now().minusSeconds(2);
        for (long id : List.of(REVIEWER, AUTHOR, LOGGED_IN, IDLE))
        {
            // last used long before the upgrade (a legacy clone has no marker: the directory's)
            Files.setLastModifiedTime(service.directoryFor(id), java.nio.file.attribute.FileTime
                    .from(java.time.Instant.now().minus(java.time.Duration.ofDays(30))));
        }
        migration();
        assertEquals(List.of(), scheduled, "nothing runs before the store's first fetch");
        assertEquals(List.of(REVIEWER, AUTHOR, LOGGED_IN, IDLE), onDisk());
        assertFalse(Files.exists(marker()));
        // precondition of (i): by the ordinary rule its reviewed branch counts as unpushed — the
        // forge deleted it before the store ever fetched it — so only the legacy arm reclaims it
        assertTrue(service.openQuietly(REVIEWER).unpushed("feat").unpushed());

        store.refreshNow(null);
        assertEquals(1, scheduled.size(), "the first fetch hands the migration to its executor");
        assertEquals(List.of(REVIEWER, AUTHOR, LOGGED_IN, IDLE), onDisk(),
                "and deletes nothing on the fetching thread");
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                LegacyWorkspaceMigration.class))
        {
            scheduled.get(0).run();
            assertTrue(log.records.stream()
                    .anyMatch(r -> r.getLevel() == Level.INFO && r.getMessage().contains("kept")
                            && List.of(r.getParameters()).contains(AUTHOR)
                            && List.of(r.getParameters()).contains(List.of("mine"))),
                    "a kept workspace is logged with its user and its branch: " + log.records);
        }

        assertEquals(List.of(AUTHOR, LOGGED_IN), onDisk(),
                "the read-only debris and the clean idle workspace are gone");
        // RV-P30 M2: what is kept was TOUCHED - its retention starts at the upgrade, not at a
        // last use from before it (here: 30 days ago, far past the seven days for work)
        for (long kept : List.of(AUTHOR, LOGGED_IN))
        {
            assertFalse(Workspace.lastUsed(service.directoryFor(kept)).isBefore(started),
                    "the kept workspace of user " + kept + " was touched by the migration");
        }
        live.invalidate();
        WorkspaceRetention retention = new WorkspaceRetention(service, java.time.Duration.ofDays(1),
                java.time.Duration.ofDays(7), sessions, tombstones);
        assertEquals(List.of(), retention.sweep(java.time.Instant.now()).deleted(),
                "so the first sweep after the upgrade deletes no old work");
        assertTrue(Files.exists(marker()));
        assertTrue(Files.readString(marker()).contains("2 deleted, 2 kept"),
                Files.readString(marker()));
        assertTrue(tombstones.read(REVIEWER).isEmpty() && tombstones.read(IDLE).isEmpty(),
                "a workspace that held no work leaves no tombstone");

        // once: later fetches, a logout, a restart change nothing
        store.refreshNow(null);
        assertEquals(1, scheduled.size(), "a later fetch does not trigger it again");
        scheduled.get(0).run();
        migration();
        store.refreshNow(null);
        assertEquals(1, scheduled.size(), "with the marker a restarted service registers nothing");
        assertEquals(List.of(AUTHOR, LOGGED_IN), onDisk());
    }


    @Test
    void aWorkspaceInUseOrWithUncommittedFilesIsKept() throws Exception
    {
        LegacyWorkspaceMigration migration = migration();
        Files.writeString(service.directoryFor(IDLE).resolve(RemoteRepo.CHECK_A), "Core: dirty\n");
        Workspace reviewer = service.openQuietly(REVIEWER);
        store.refreshNow(null);
        Thread request = new Thread(() -> reviewer.lock().lock());
        request.start();
        request.join(10_000);
        LegacyWorkspaceMigration.Report r = migration.migrate();
        assertEquals(List.of(), r.deleted(), "held by a request, or dirty: kept");
        assertEquals(List.of(REVIEWER, AUTHOR, LOGGED_IN, IDLE), onDisk());
        assertFalse(Files.exists(marker()), "a direct pass writes no marker");
    }


    @Test
    void aWorkspaceThatCannotBeOpenedIsKeptAndTheOthersAreStillMigrated() throws IOException
    {
        // RV-P30 M3: one broken repository aborted the pass - and with no marker written, every
        // later start aborted on it again
        LegacyWorkspaceMigration migration = migration();
        Files.createDirectories(props.workspaceRootPath().resolve("0").resolve(".git"));
        store.refreshNow(null);
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                LegacyWorkspaceMigration.class))
        {
            scheduled.get(0).run();
            assertTrue(
                    log.records.stream()
                            .anyMatch(r -> r.getLevel() == Level.WARNING
                                    && r.getMessage().startsWith("workspace of user 0 kept")),
                    "logged");
        }
        assertEquals(List.of(0L, AUTHOR, LOGGED_IN), onDisk(),
                "the workspaces after the broken one were judged");
        assertTrue(migration.ran(), "and the pass is recorded as done");
    }


    @Test
    void aWorkspaceInUseIsSkippedAndALoggedInUsersIsKeptAndTouched() throws Exception
    {
        // RV-P30 L4: the live-session check is asked under the workspace's lock (a login between
        // an earlier look and the delete would otherwise lose); here its two outcomes
        LegacyWorkspaceMigration migration = migration();
        Workspace idle = service.openQuietly(IDLE);
        store.refreshNow(null);
        idle.lock().lock();
        try
        {
            Thread pass = new Thread(() ->
            {
                try
                {
                    migration.migrate();
                }
                catch (IOException e)
                {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            pass.start();
            pass.join(20_000);
            assertFalse(pass.isAlive(), "a workspace in use is skipped, not waited for");
        }
        finally
        {
            idle.lock().unlock();
        }
        assertTrue(Files.exists(service.directoryFor(IDLE)), "in use: kept");
        // its user logs in before the next pass: asked again under the lock, it stays
        sessions.opened(new MockHttpSession(), IDLE, AccessMode.EDIT);
        java.time.Instant before = java.time.Instant.now().minusSeconds(2);
        migration.migrate();
        assertTrue(Files.exists(service.directoryFor(IDLE)));
        assertFalse(Workspace.lastUsed(service.directoryFor(IDLE)).isBefore(before),
                "kept, so its retention starts now");
    }
}
