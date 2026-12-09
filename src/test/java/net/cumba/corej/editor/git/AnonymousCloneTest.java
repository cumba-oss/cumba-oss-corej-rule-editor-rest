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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogRecord;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * §5.1.6: snapshot reads out of the shared store, re-probe on every refresh, the probe's three
 * answers (PLAN-feature-rule-editor-anonymous-read-ui.md ANR-C9: off on {@code NOT_PUBLIC}, on
 * again on {@code PUBLIC}, unchanged on {@code UNKNOWN}) — and the snapshot moves only in the
 * mode's own refresh, after its own probe.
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
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        props = new EditorProperties();
        props.getRepository().setUrl(remote.url());
        props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3: tests only)
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        props.getAnonymous().setEnabled(true);
        // every refresh fetches (the default bound would answer a refresh from the store as it is)
        props.getSharedStore().setMinFetchInterval(Duration.ZERO);
    }

    /** The clock of {@link #newClone()}'s mode; a test moves it. */
    private final AtomicReference<Instant> now = new AtomicReference<>(
            Instant.parse("2026-12-09T10:00:00Z"));

    /** The mode over a store of its own, as the application wires them. */
    private AnonymousClone newClone()
    {
        SharedStore store = new SharedStore(props);
        stores.add(store);
        return new AnonymousClone(props, forge, store, new RefTrees(store, props), now::get);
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
    void switchesOffWhenTheRepositoryStopsBeingPublicAndOnAgainWhenItIsPublicAgain()
        throws IOException, GitAPIException
    {
        // ANR-Q4 (a): the scheduled refresh keeps probing while the configuration says on
        AnonymousClone clone = newClone();
        clone.start();
        assertTrue(clone.available());
        assertTrue(clone.configured());
        forge.setAnonymousVisibility(ForgeClient.Visibility.NOT_PUBLIC);
        clone.scheduledRefresh();
        assertFalse(clone.available());
        assertTrue(clone.snapshot().isEmpty());
        assertTrue(clone.configured(), "configured, but off for now");
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: public again\n"), "again");
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.scheduledRefresh();
            assertTrue(clone.available(), "public again: served again, by the schedule itself");
            assertEquals(1, log.records.size());
            assertEquals(java.util.logging.Level.INFO, log.records.get(0).getLevel());
            assertTrue(log.records.get(0).getMessage().startsWith("anonymous read enabled again"),
                    log.records.get(0).getMessage());
        }
        assertEquals(remote.tip("main"), clone.snapshot().orElseThrow().commit(),
                "the refresh that switched it on fetched the current head");
    }


    @Test
    void anUnansweredProbeKeepsTheModeAndItsSnapshotAndFetchesNothing()
        throws IOException, GitAPIException
    {
        AnonymousClone clone = newClone();
        clone.start();
        AnonymousClone.Snapshot before = clone.snapshot().orElseThrow();
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: newer\n"), "newer");
        forge.setAnonymousVisibility(ForgeClient.Visibility.UNKNOWN); // a 429, a 5xx, a timeout
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.scheduledRefresh();
            now.set(now.get().plus(Duration.ofMinutes(10)));
            clone.scheduledRefresh();
            now.set(now.get().plus(Duration.ofMinutes(10)).plusMillis(400));
            clone.scheduledRefresh();
            assertTrue(clone.available(), "a forge hiccup never ends the mode (ANR-F5)");
            assertEquals(before, clone.snapshot().orElseThrow(), "the same snapshot, unmoved");
            assertEquals(3, log.records.size(), "every unanswered refresh warns");
            List<Object> unanswered = new ArrayList<>();
            for (LogRecord r : log.records)
            {
                assertEquals(java.util.logging.Level.WARNING, r.getLevel());
                assertTrue(r.getMessage().startsWith("anonymous read: the visibility probe of"),
                        r.getMessage());
                assertEquals(remote.url(), r.getParameters()[0]);
                assertTrue(
                        String.valueOf(r.getParameters()[2])
                                .startsWith("the mode stays on, serving main at "),
                        r.getParameters()[2].toString());
                unanswered.add(r.getParameters()[1]);
            }
            assertEquals(List.of(Duration.ZERO, Duration.ofMinutes(10), Duration.ofMinutes(20)),
                    unanswered, "how long the probe has gone unanswered, to the second");
        }
        StoreState store = stores.get(0).state().orElseThrow();
        assertEquals(before.commit(), store.heads().get("main"), "no fetch without an answer");

        // the probe answers again: the next refresh fetches, and a later silence counts afresh
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        clone.scheduledRefresh();
        assertEquals(remote.tip("main"), clone.snapshot().orElseThrow().commit());
        forge.setAnonymousVisibility(ForgeClient.Visibility.UNKNOWN);
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.scheduledRefresh();
            assertEquals(Duration.ZERO, log.records.get(0).getParameters()[1]);
        }
    }


    @Test
    void anUnansweredProbeNeitherSwitchesAnOffModeOnNorServesAnything()
    {
        AnonymousClone clone = newClone();
        clone.start();
        forge.setAnonymousVisibility(ForgeClient.Visibility.NOT_PUBLIC);
        clone.scheduledRefresh();
        assertFalse(clone.available());
        forge.setAnonymousVisibility(ForgeClient.Visibility.UNKNOWN);
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                AnonymousClone.class))
        {
            clone.scheduledRefresh();
            assertFalse(clone.available(), "no answer is no verdict: off stays off");
            assertEquals("nothing changes and nothing is fetched",
                    log.records.get(0).getParameters()[2]);
        }
        // and the first probe at start-up unanswered: on, but nothing to serve yet
        forge.setAnonymousVisibility(ForgeClient.Visibility.UNKNOWN);
        AnonymousClone fresh = newClone();
        fresh.start();
        assertFalse(fresh.available());
        assertTrue(fresh.configured());
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        fresh.scheduledRefresh();
        assertTrue(fresh.available(), "served once the probe answers");
    }


    @Test
    void aScheduledRefreshWhileOffProbesButNeverFetchesUntilPublic()
    {
        // a probe is not a fetch: a private repository is never fetched on a schedule
        forge.setAnonymousVisibility(ForgeClient.Visibility.NOT_PUBLIC);
        AnonymousClone clone = newClone();
        clone.start();
        int probes = forge.anonymousProbes();
        clone.scheduledRefresh();
        clone.scheduledRefresh();
        assertEquals(probes + 2, forge.anonymousProbes(), "the schedule keeps probing");
        assertFalse(clone.available());
        assertFalse(Files.exists(storeDir()), "nothing fetched while not public");
        forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
        clone.scheduledRefresh();
        assertTrue(clone.available());
        assertTrue(Files.isDirectory(storeDir().resolve("objects")), "fetched after PUBLIC");
    }


    @Test
    void disabledByConfigurationNeverProbesOrClones()
    {
        props.getAnonymous().setEnabled(false);
        AnonymousClone clone = newClone();
        clone.start();
        clone.scheduledRefresh();
        assertFalse(clone.available());
        assertFalse(clone.configured());
        assertFalse(Files.exists(storeDir()));
        assertEquals(0, forge.anonymousProbes(), "not even a probe");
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
        forge.setAnonymousVisibility(ForgeClient.Visibility.NOT_PUBLIC);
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
        forge.setAnonymousVisibility(ForgeClient.Visibility.NOT_PUBLIC); // the repository turns
                                                                         // private ...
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
