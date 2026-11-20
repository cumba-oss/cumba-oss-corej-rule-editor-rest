package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.LogRecord;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * §5.1.6: snapshot reads out of the shared store, re-probe on every refresh, self-disabling — and
 * the snapshot moves only in the mode's own refresh, after its own probe.
 */
class AnonymousCloneTest
{

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private FakeForge forge;

    private EditorProperties props;

    private final List<SharedStore> stores = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        forge = new FakeForge();
        forge.setAnonymouslyReadable(true);
        props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        props.getAnonymous().setEnabled(true);
        // every refresh fetches (the default bound would answer a refresh from the store as it is)
        props.getSharedStore().setMinFetchInterval(Duration.ZERO);
    }


    /** The mode over a store of its own, as the application wires them. */
    private AnonymousClone newClone()
    {
        SharedStore store = new SharedStore(props);
        stores.add(store);
        return new AnonymousClone(props, forge, store, new RefTrees(store, props));
    }


    private Path storeDir()
    {
        return tmp.resolve("workspaces").resolve(SharedStore.DIR);
    }


    @AfterEach
    void tearDown()
    {
        stores.forEach(SharedStore::close);
        remote.close();
    }


    @Test
    void servesASnapshotOfTheRemoteHeadBranchAndFollowsIt() throws IOException, GitAPIException
    {
        AnonymousClone clone = newClone();
        clone.start();
        assertTrue(clone.available());
        AnonymousClone.Snapshot s = clone.snapshot().orElseThrow();
        assertEquals("main", s.branch(), "the remote's HEAD symref");
        assertEquals(remote.tip("main"), s.commit());
        CorpusSource src = s.source();
        assertTrue(src.exists(RemoteRepo.CHECK_A));
        assertFalse(src.exists("README.md.nope"));
        assertTrue(new String(src.read(RemoteRepo.CHECK_A).orElseThrow(), StandardCharsets.UTF_8)
                .contains("CDISC-AD0001"));
        assertEquals(List.of("CDISC", "FDA"),
                src.list(CorpusLayout.CHECKS).stream().map(CorpusSource.TreeEntry::name).toList());
        assertTrue(src.list("rules-src/nope").isEmpty());
        assertTrue(Files.isDirectory(storeDir().resolve("objects")),
                "the shared bare store, no working tree");
        assertFalse(Files.exists(tmp.resolve("workspaces").resolve(AnonymousClone.LEGACY_DIR)),
                "no clone of the mode's own any more");

        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: newer\n"), "newer");
        assertEquals(s.commit(), clone.snapshot().orElseThrow().commit(), "until a refresh");
        clone.scheduledRefresh();
        AnonymousClone.Snapshot s2 = clone.snapshot().orElseThrow();
        assertEquals(remote.tip("main"), s2.commit());
        assertEquals("Core: newer\n", new String(s2.source().read(RemoteRepo.CHECK_F).orElseThrow(),
                StandardCharsets.UTF_8));
        assertTrue(src.read(RemoteRepo.CHECK_F).orElseThrow().length > 13,
                "the old snapshot still reads the old commit");
    }


    @Test
    void switchesItselfOffWhenTheRepositoryStopsBeingPublic()
    {
        AnonymousClone clone = newClone();
        clone.start();
        assertTrue(clone.available());
        forge.setAnonymouslyReadable(false);
        clone.scheduledRefresh();
        assertFalse(clone.available());
        assertTrue(clone.snapshot().isEmpty());
        forge.setAnonymouslyReadable(true);
        clone.scheduledRefresh();
        assertFalse(clone.available(), "once off, the scheduled refresh does not re-enable");
        clone.refresh();
        assertTrue(clone.available(), "an explicit refresh does");
    }


    @Test
    void disabledByConfigurationNeverProbesOrClones()
    {
        props.getAnonymous().setEnabled(false);
        AnonymousClone clone = newClone();
        clone.start();
        clone.scheduledRefresh();
        assertFalse(clone.available());
        assertFalse(Files.exists(storeDir()));
    }


    @Test
    void anExplicitRefreshNeverEnablesAModeTheConfigurationDisabled()
    {
        // RS24: refresh() is public; a successful one set enabled = true even with
        // editor.anonymous.enabled=false (unreachable in production, start() and the schedule
        // guard it — but the public method must not switch the mode on)
        props.getAnonymous().setEnabled(false);
        AnonymousClone clone = newClone();
        clone.start();
        clone.refresh();
        assertFalse(clone.available(), "the configuration decides, not the caller");
        assertTrue(clone.snapshot().isEmpty());
        assertFalse(Files.exists(storeDir()), "nothing probed or fetched");
        clone.scheduledRefresh();
        assertFalse(clone.available());
    }


    @Test
    void aConfiguredDefaultBranchOverridesTheRemoteHead() throws IOException, GitAPIException
    {
        remote.commitAndPush("release", Map.of("README.md", "# release\n"), "release branch");
        props.getRepository().setDefaultBranch("release");
        AnonymousClone clone = newClone();
        clone.start();
        assertEquals("release", clone.snapshot().orElseThrow().branch());
        assertEquals(remote.tip("release"), clone.snapshot().orElseThrow().commit());

        props.getRepository().setDefaultBranch("nope");
        AnonymousClone broken = newClone();
        broken.start();
        assertFalse(broken.available(), "a missing branch logs and serves nothing");
    }


    @Test
    void goingPrivateIsLoggedOnceAsTheModeSwitchesOff()
    {
        AnonymousClone clone = newClone();
        clone.start();
        assertTrue(clone.available());
        forge.setAnonymouslyReadable(false);
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.refresh();
            clone.refresh();
            assertEquals(1, log.records.size(), "the switch is logged, the state is not repeated");
            assertEquals(java.util.logging.Level.WARNING, log.records.get(0).getLevel());
            assertTrue(log.records.get(0).getMessage().startsWith("anonymous read disabled"),
                    log.records.get(0).getMessage());
            assertEquals(remote.url(), log.records.get(0).getParameters()[0]);
        }
    }


    @Test
    void anotherTriggersFetchNeverMovesWhatAnonymousReadersSee() throws IOException, GitAPIException
    {
        // The exposure the facade must not open: the store is shared, and a signed-in user's fetch
        // moves it at any time. The anonymous snapshot moves only in the mode's OWN refresh, after
        // its own visibility probe - so a commit that reached the store after the repository
        // turned private is never served anonymously.
        AnonymousClone clone = newClone();
        clone.start();
        AnonymousClone.Snapshot before = clone.snapshot().orElseThrow();
        forge.setAnonymouslyReadable(false); // the repository turns private ...
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: private now\n"), "private");
        StoreState moved = stores.get(0).refreshNow(null); // ... and a signed-in user fetches
        assertEquals(remote.tip("main"), moved.heads().get("main"), "the store has the commit");

        assertEquals(before.commit(), clone.snapshot().orElseThrow().commit(),
                "anonymous readers still see the commit the last probed refresh served");
        clone.scheduledRefresh();
        assertTrue(clone.snapshot().isEmpty(), "and nothing once the probe failed");
    }


    @Test
    void theFormerCloneOfItsOwnIsRemovedAtStartUpWhateverTheMode() throws IOException
    {
        Path legacy = tmp.resolve("workspaces").resolve(AnonymousClone.LEGACY_DIR);
        Files.createDirectories(legacy.resolve("objects").resolve("pack"));
        Files.writeString(legacy.resolve("objects").resolve("pack").resolve("pack-1.pack"), "x");
        props.getAnonymous().setEnabled(false);
        AnonymousClone clone = newClone();
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.start();
            assertFalse(Files.exists(legacy), "131 MB of an upgraded instance, reclaimed");
            assertEquals(1, log.records.size());
            assertEquals(java.util.logging.Level.INFO, log.records.get(0).getLevel());
        }
    }


    @Test
    void theDeprecatedIntervalKeyIsNamedInTheStartUpLog()
    {
        props.getAnonymous().setEnabled(false);
        props.getAnonymous().setRefreshInterval(Duration.ofMinutes(3));
        AnonymousClone clone = newClone();
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.start();
            assertEquals(1, log.records.size());
            assertEquals(java.util.logging.Level.WARNING, log.records.get(0).getLevel());
            assertTrue(
                    log.records.get(0).getMessage()
                            .contains("editor.shared-store.refresh-interval"),
                    log.records.get(0).getMessage());
        }
    }


    @Test
    void aFailedRefreshIsLoggedWithItsCause()
    {
        props.getRepository().setDefaultBranch("nope");
        AnonymousClone clone = newClone();
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.start();
            assertFalse(clone.available());
            assertEquals(1, log.records.size());
            LogRecord r = log.records.get(0);
            assertEquals(java.util.logging.Level.WARNING, r.getLevel());
            assertTrue(r.getMessage().startsWith("anonymous clone refresh failed: "),
                    r.getMessage());
            assertTrue(r.getMessage().contains("the remote has no branch 'nope'"), r.getMessage());
            assertInstanceOf(IOException.class, r.getThrown());
        }
    }
}
