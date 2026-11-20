package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestClock;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryCache;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.ObjectWalk;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PLAN-bugfix-rule-editor-no-storage-for-readonly 3.1: the shared store — what it publishes, the
 * single-flight refresh with its joiners (test 5), and the append-only invariant that editor
 * workspaces depend on through alternates, proven layer by layer against a control in which JGit's
 * own defaults destroy a borrowing workspace (test 6).
 */
class SharedStoreTest
{

    private static final Duration WAIT = Duration.ofSeconds(30);

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private final TestClock clock = new TestClock();

    /** The credentials every fetch carried, in order. */
    private final List<CredentialsProvider> fetches = Collections
            .synchronizedList(new ArrayList<>());

    /** What the transport hook does after recording the fetch. */
    private volatile SharedStore.FetchHook behaviour = SharedStore.NO_HOOK;

    private final List<SharedStore> stores = new ArrayList<>();

    private final ExecutorService pool = Executors.newCachedThreadPool();

    private SharedStore store;

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        store = newStore(WAIT);
    }


    @AfterEach
    void tearDown()
    {
        pool.shutdownNow();
        stores.forEach(SharedStore::close);
        remote.close();
        RepositoryCache.clear(); // no cached alternate handle outlives its temp directory
    }


    private Path storeDir()
    {
        return tmp.resolve("workspaces").resolve(SharedStore.DIR);
    }


    private SharedStore newStore(Duration aLockWait)
    {
        SharedStore s = new SharedStore(storeDir(), remote.url(), tmp.resolve("hooks-disabled"),
                Workspace.DEFAULT_GIT_TIMEOUT_SECONDS, aLockWait, clock, credentials ->
                {
                    fetches.add(credentials);
                    behaviour.before(credentials);
                });
        stores.add(s);
        return s;
    }


    private static void await(CountDownLatch aLatch)
    {
        try
        {
            if (!aLatch.await(10, TimeUnit.SECONDS))
            {
                throw new IllegalStateException("the test never released the fetch");
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }


    /** Waits, bounded, until {@code aCount} triggers queue behind the running fetch. */
    private void awaitWaiting(SharedStore aStore, int aCount) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (aStore.waiting() < aCount)
        {
            if (System.nanoTime() > deadline)
            {
                throw new AssertionError("no trigger queued behind the running fetch");
            }
            Thread.sleep(2);
        }
    }


    private static String text(CorpusSource aSource, String aPath) throws IOException
    {
        return new String(aSource.read(aPath).orElseThrow(), StandardCharsets.UTF_8);
    }

    // ---- what a fetch publishes ---------------------------------------------------------


    @Test
    @SuppressWarnings("PMD.CloseResource") // the repository is the store's, closed with it
    void theFirstFetchCreatesTheBareStoreAndPublishesTheRemotesBranches()
        throws IOException, GitAPIException
    {
        assertTrue(store.state().isEmpty(), "nothing before the first fetch");
        assertFalse(Files.exists(storeDir()), "and nothing on disk: the constructor is inert");
        assertThrows(IllegalStateException.class, store::repository);
        assertEquals(new SharedStore.Report(0, 0), store.report());
        remote.commitAndPush("feat", Map.of(RemoteRepo.CHECK_F, "Core: feat\n"), "a branch");

        StoreState state = store.refresh(null, Duration.ZERO);

        assertEquals(Map.of("main", remote.tip("main"), "feat", remote.tip("feat")), state.heads());
        assertEquals(Map.of(), state.tags());
        assertEquals(1, state.seq());
        assertEquals(clock.instant(), state.fetchedAt());
        assertSame(state, store.state().orElseThrow());
        assertEquals(remote.tip("feat"), state.ref(RefKey.branch("feat")).orElseThrow());
        assertTrue(state.ref(RefKey.tag("feat")).isEmpty(), "a branch is not a tag");
        assertTrue(state.ref(RefKey.branch("nope")).isEmpty());

        Repository repo = store.repository();
        assertTrue(repo.isBare(), "no working tree: readers read trees, not files");
        assertEquals(storeDir().toRealPath(), repo.getDirectory().toPath().toRealPath());
        StoredConfig c = repo.getConfig();
        assertEquals(remote.url(), c.getString("remote", "origin", "url"));
        assertEquals(List.of("+refs/heads/*:refs/heads/*", "+refs/tags/*:refs/tags/*"),
                List.of(c.getStringList("remote", "origin", "fetch")));
        assertFalse(c.getBoolean("core", null, "symlinks", true));
        assertEquals(tmp.resolve("hooks-disabled").toAbsolutePath().normalize().toString(),
                c.getString("core", null, "hooksPath"));
        SharedStore.Report report = store.report();
        assertEquals(1, report.packs(), "one pack per non-empty fetch");
        assertTrue(report.bytes() > 0);
    }


    @Test
    void tagsArePublishedPeeledToTheirCommit() throws IOException, GitAPIException
    {
        // test 8, the store's arm: an annotated tag is an object of its own; what readers get is
        // the COMMIT it names (a status head, a source) - never the tag object's id
        ObjectId tagged = remote.tagAndPush("v1", "main", true);
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: after the tag\n"), "later");
        remote.tagAndPush("light", "main", false);

        StoreState state = store.refresh(null, Duration.ZERO);

        ObjectId tagObject = store.repository().exactRef(Constants.R_TAGS + "v1").getObjectId();
        assertNotEquals(tagged, tagObject, "precondition: v1 is an annotated tag object");
        assertEquals(tagged, state.tags().get("v1"), "peeled");
        assertEquals(tagged, state.ref(RefKey.tag("v1")).orElseThrow());
        assertEquals(remote.tip("main"), state.tags().get("light"),
                "a lightweight tag is its commit");
        assertNull(state.heads().get("v1"), "a tag is not a branch");
        assertTrue(text(new SnapshotSource(store.repository(), state.tags().get("v1")),
                RemoteRepo.CHECK_F).contains("FDA-SD1142"), "the tag's tree reads");
    }


    @Test
    void theSequenceCountsNewContentNeverFetchChurn() throws IOException, GitAPIException
    {
        StoreState first = store.refreshNow(null);
        clock.advance(Duration.ofSeconds(10));
        StoreState same = store.refreshNow(null);
        assertEquals(first.seq(), same.seq(), "a fetch that changed no ref");
        assertEquals(first.fetchedAt().plusSeconds(10), same.fetchedAt(), "only freshness moved");
        assertEquals(first.heads(), same.heads());
        assertEquals(1, store.report().packs(), "and wrote no pack");

        ObjectId old = remote
                .commitAndPush("gone", Map.of(RemoteRepo.CHECK_F, "Core: gone\n"), "to be deleted")
                .toObjectId();
        StoreState withBranch = store.refreshNow(null);
        assertEquals(first.seq() + 1, withBranch.seq());
        remote.tagAndPush("v1", "main", true);
        assertEquals(first.seq() + 2, store.refreshNow(null).seq(), "a new tag is new content");

        remote.deleteRemoteBranch("gone");
        StoreState pruned = store.refreshNow(null);
        assertEquals(first.seq() + 3, pruned.seq());
        assertNull(pruned.heads().get("gone"), "the NAME is pruned");
        assertTrue(store.repository().getObjectDatabase().has(old), "the objects stay");
        assertEquals(old, withBranch.heads().get("gone"), "a state already taken is immutable");
    }


    @Test
    void aTriggerInsideItsFreshnessBoundFetchesNothing() throws IOException, GitAPIException
    {
        Duration bound = Duration.ofSeconds(30);
        StoreState first = store.refresh(null, bound);
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: newer\n"), "newer");
        clock.advance(Duration.ofSeconds(29));
        assertSame(first, store.refresh(null, bound), "29 s old: answered from the store as it is");
        assertEquals(1, fetches.size());
        clock.advance(Duration.ofSeconds(1));
        StoreState second = store.refresh(null, bound);
        assertEquals(2, fetches.size(), "30 s old: fetched");
        assertEquals(remote.tip("main"), second.heads().get("main"));
        assertSame(second, store.refresh(null, bound));
        assertNotSame(second, store.refresh(null, Duration.ZERO), "a zero bound always fetches");
        assertEquals(3, fetches.size());
    }

    // ---- single-flight, joined (test 5) ----------------------------------------------------


    @Test
    void aTriggerArrivingDuringAFetchJoinsItInsteadOfFetchingAgain() throws Exception
    {
        // test 5 (b): no freshness bound could explain one fetch here - both triggers ask for a
        // fetch (zero bound); the second arrives while the first is inside the transport
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        behaviour = credentials ->
        {
            if (first.getAndSet(false))
            {
                entered.countDown();
                await(release);
            }
        };
        Future<StoreState> a = pool.submit(() -> store.refresh(null, Duration.ZERO));
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the first fetch is in the transport");
        Future<StoreState> b = pool.submit(() -> store.refresh(null, Duration.ZERO));
        awaitWaiting(store, 1);
        release.countDown();

        StoreState fromA = a.get(10, TimeUnit.SECONDS);
        assertSame(fromA, b.get(10, TimeUnit.SECONDS), "both answered from the one fetch");
        assertEquals(1, fetches.size(), "ONE fetch");
        assertEquals(remote.tip("main"), fromA.heads().get("main"));
    }


    @Test
    void aJoinerWhoseFetchFailedRetriesOnceWithItsOwnCredentials() throws Exception
    {
        // test 5 (c): the fetch B waited for ran on A's token and failed - A's token may be the
        // reason, so B fetches once itself rather than inherit A's failure
        CredentialsProvider tokenA = new UsernamePasswordCredentialsProvider("a", "token-a");
        CredentialsProvider tokenB = new UsernamePasswordCredentialsProvider("b", "token-b");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        behaviour = credentials ->
        {
            if (credentials == tokenA)
            {
                entered.countDown();
                await(release);
                throw new TransportException("the forge refuses token a");
            }
        };
        Future<StoreState> a = pool.submit(() -> store.refresh(tokenA, Duration.ZERO));
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        Future<StoreState> b = pool.submit(() -> store.refresh(tokenB, Duration.ZERO));
        awaitWaiting(store, 1);
        release.countDown();

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> a.get(10, TimeUnit.SECONDS));
        EditorException refused = assertInstanceOf(EditorException.class, failed.getCause());
        assertEquals("FORGE_UNAVAILABLE", refused.code());
        assertInstanceOf(TransportException.class, refused.getCause());
        StoreState fromB = b.get(10, TimeUnit.SECONDS);
        assertEquals(remote.tip("main"), fromB.heads().get("main"));
        assertEquals(List.of(tokenA, tokenB), fetches, "B's own fetch, with B's own token");
        assertSame(fromB, store.state().orElseThrow());
    }


    @Test
    void aFailedFetchKeepsThePreviousState() throws IOException, GitAPIException
    {
        StoreState before = store.refreshNow(null);
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: newer\n"), "newer");
        AtomicBoolean forgeDown = new AtomicBoolean(true);
        behaviour = credentials ->
        {
            if (forgeDown.get())
            {
                throw new TransportException("the forge is down");
            }
        };
        EditorException down = assertThrows(EditorException.class, () -> store.refreshNow(null));
        assertEquals("FORGE_UNAVAILABLE", down.code());
        assertEquals(502, down.status().value());
        assertSame(before, store.state().orElseThrow(), "readers keep what they had");
        forgeDown.set(false);
        assertEquals(remote.tip("main"), store.refreshNow(null).heads().get("main"));
    }


    @Test
    void aFetchAfterAPushNeverJoinsTheOneAlreadyRunning() throws Exception
    {
        // a push must be followed by a fetch that STARTED after it: the running one read the
        // remote's refs before the push landed
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        behaviour = credentials ->
        {
            if (first.getAndSet(false))
            {
                entered.countDown();
                await(release);
            }
        };
        Future<StoreState> running = pool.submit(() -> store.refresh(null, Duration.ZERO));
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        Future<StoreState> afterPush = pool.submit(() -> store.refreshNow(null));
        awaitWaiting(store, 1);
        release.countDown();
        running.get(10, TimeUnit.SECONDS);
        afterPush.get(10, TimeUnit.SECONDS);
        assertEquals(2, fetches.size(), "its own fetch, after the running one");
    }


    @Test
    void aTriggerDoesNotWaitForARunningFetchForEver() throws Exception
    {
        SharedStore impatient = newStore(Duration.ofMillis(50));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        behaviour = credentials ->
        {
            entered.countDown();
            await(release);
        };
        Future<StoreState> running = pool.submit(() -> impatient.refresh(null, Duration.ZERO));
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        EditorException busy = assertThrows(EditorException.class,
                () -> impatient.refresh(null, Duration.ZERO));
        assertEquals("WORKSPACE_BUSY", busy.code());
        assertEquals(503, busy.status().value());
        release.countDown();
        assertNotNull(running.get(10, TimeUnit.SECONDS));
    }

    // ---- readers --------------------------------------------------------------------------


    @Test
    void aSourceTakenBeforeAFetchKeepsReadingItsCommit() throws IOException, GitAPIException
    {
        // test 5 (a), the layer under Access.read: a request resolves its commit from ONE state
        // and reads through the source it took; a fetch meanwhile - even one that prunes the ref
        // - changes nothing for it
        remote.commitAndPush("review", Map.of(RemoteRepo.CHECK_F, "Core: one\n"), "one");
        RefTrees trees = new RefTrees(commit -> new SnapshotSource(store.repository(), commit),
                Duration.ofHours(2), clock);
        StoreState s1 = store.refreshNow(null);
        SnapshotSource taken = trees.source(s1.ref(RefKey.branch("review")).orElseThrow());
        assertEquals("Core: one\n", text(taken, RemoteRepo.CHECK_F));

        remote.commitAndPush("review", Map.of(RemoteRepo.CHECK_F, "Core: two\n"), "two");
        StoreState s2 = store.refreshNow(null);
        assertEquals("Core: one\n", text(taken, RemoteRepo.CHECK_F), "the request in flight");
        assertEquals("Core: two\n",
                text(trees.source(s2.ref(RefKey.branch("review")).orElseThrow()),
                        RemoteRepo.CHECK_F),
                "the next request");

        remote.deleteRemoteBranch("review");
        StoreState s3 = store.refreshNow(null);
        assertTrue(s3.ref(RefKey.branch("review")).isEmpty(), "the next request finds no ref");
        assertEquals("Core: one\n", text(taken, RemoteRepo.CHECK_F));
        assertEquals(2, trees.commits().size(), "one source per commit read");
    }

    // ---- credentials, re-open, shutdown ---------------------------------------------------


    @Test
    void noCredentialIsEverWrittenToTheStore() throws IOException
    {
        String token = "s3cr3t-token-value-never-on-disk";
        store.refresh(new UsernamePasswordCredentialsProvider("mw", token), Duration.ZERO);
        byte[] needle = token.getBytes(StandardCharsets.UTF_8);
        int files = 0;
        try (Stream<Path> walk = Files.walk(storeDir()))
        {
            for (Path p : walk.filter(Files::isRegularFile).toList())
            {
                files++;
                assertFalse(contains(Files.readAllBytes(p), needle), p + " holds the token");
            }
        }
        assertTrue(files > 3, "the scan read the store's files (" + files + ")");
        StoredConfig c = store.repository().getConfig();
        assertTrue(c.getSubsections("credential").isEmpty());
        assertTrue(c.getSubsections("http").isEmpty(), "no extraheader");
        assertFalse(c.getString("remote", "origin", "url").contains("@"));
    }


    private static boolean contains(byte[] aHaystack, byte[] aNeedle)
    {
        // ISO-8859-1 maps every byte to one char: a byte search without a loop of our own
        return new String(aHaystack, StandardCharsets.ISO_8859_1)
                .contains(new String(aNeedle, StandardCharsets.ISO_8859_1));
    }


    @Test
    void reopeningReassertsTheBeltAndFetchesIntoTheSameStore() throws IOException, GitAPIException
    {
        ObjectId tip = store.refreshNow(null).heads().get("main");
        // an operator "tidied" the configuration of a stopped instance
        StoredConfig c = store.repository().getConfig();
        c.unset(SharedStore.FETCH_SECTION, null, SharedStore.AUTOGC_KEY);
        c.unset(SharedStore.GC_SECTION, null, SharedStore.AUTOPACKLIMIT_KEY);
        c.unset(SharedStore.GC_SECTION, null, SharedStore.AUTO_KEY);
        c.unset("core", null, "hooksPath");
        c.save();
        store.close();
        assertTrue(store.state().isEmpty(), "a closed store serves nothing");

        SharedStore reopened = newStore(WAIT);
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: newer\n"), "newer");
        StoreState state = reopened.refreshNow(null);
        assertEquals(1, state.seq(), "the sequence is this process's");
        assertEquals(remote.tip("main"), state.heads().get("main"));
        assertTrue(reopened.repository().getObjectDatabase().has(tip), "the same store");
        assertEquals(2, reopened.report().packs(), "only the delta was fetched");
        assertBelt(reopened.repository().getConfig());
        assertNull(
                reopened.repository().getConfig().getString(SharedStore.GC_SECTION, null,
                        "prunePackExpire"),
                "never 'never': JGit overflows on it in an explicit collection");
        assertNull(reopened.repository().getConfig().getString(SharedStore.GC_SECTION, null,
                "pruneExpire"));
        assertNotNull(reopened.repository().getConfig().getString("core", null, "hooksPath"));
    }


    private static void assertBelt(StoredConfig aConfig)
    {
        assertFalse(
                aConfig.getBoolean(SharedStore.FETCH_SECTION, null, SharedStore.AUTOGC_KEY, true),
                "fetch.autogc");
        assertEquals(0,
                aConfig.getInt(SharedStore.GC_SECTION, null, SharedStore.AUTOPACKLIMIT_KEY, -1),
                "gc.autopacklimit");
        assertEquals(0, aConfig.getInt(SharedStore.GC_SECTION, null, SharedStore.AUTO_KEY, -1),
                "gc.auto");
    }


    @Test
    void closingReleasesTheStoresFiles() throws IOException
    {
        StoreState state = store.refreshNow(null);
        assertTrue(new SnapshotSource(store.repository(), state.heads().get("main"))
                .exists(RemoteRepo.CHECK_A));
        String prefix = WorkspaceTest.prefixOf(storeDir());
        assertTrue(WorkspaceTest.openFilesUnder(prefix) > 0, "precondition: a pack is open");
        store.close();
        assertEquals(0, WorkspaceTest.openFilesUnder(prefix));
    }

    // ---- append-only, layer by layer (test 6) ----------------------------------------------

    /** Which of the belt's keys an arm leaves in the store's configuration. */
    private enum Belt
    {
        /** All three, as {@link SharedStore} writes them. */
        PRODUCTION,
        /** {@code fetch.autogc = false} alone; the two limits at JGit's defaults. */
        FETCH_AUTOGC_ONLY,
        /** {@code gc.autopacklimit = 0} and {@code gc.auto = 0} alone; fetches auto-collect. */
        LIMITS_ONLY,
        /** None: JGit as it comes. The planted control. */
        JGIT_DEFAULTS
    }


    /**
     * What 52 fetches left.
     *
     * @param inStore
     *            commit X is still in the store's own object database
     * @param walk
     *            null when the borrowing workspace's history walks completely, else the failure
     * @param packsKept
     *            every pack that existed before the 52 fetches still exists
     * @param packs
     *            the store's pack files at the end
     */
    private record Outcome(boolean inStore, Exception walk, boolean packsKept, int packs)
    {
    }

    /**
     * The scenario of test 6. Commit X lives on branch {@code tmp} and is fetched into the store;
     * an editor workspace borrowing the store's objects (alternates) has a branch based on X; then
     * 52 non-empty fetches — more than JGit's default {@code gc.autopacklimit} of 50 — one of which
     * finds {@code tmp} deleted on the forge and prunes it, so nothing in the store reaches X any
     * more. Every arm runs with {@code gc.autoDetach = false} (a collection runs in the foreground,
     * inside the fetch) and {@code gc.prunePackExpire = gc.pruneExpire = now} (no grace period), so
     * a collection that runs DOES delete X.
     */
    private Outcome fiftyTwoFetches(Belt aBelt) throws IOException, GitAPIException
    {
        RevCommit x = remote.commitAndPush("tmp",
                Map.of(RemoteRepo.CHECK_F, "Core: X " + "x".repeat(2000) + "\n"), "X");
        store.refreshNow(null);
        StoredConfig c = store.repository().getConfig();
        c.setBoolean(SharedStore.GC_SECTION, null, "autoDetach", false);
        c.setString(SharedStore.GC_SECTION, null, "prunePackExpire", "now");
        c.setString(SharedStore.GC_SECTION, null, "pruneExpire", "now");
        if (aBelt == Belt.FETCH_AUTOGC_ONLY || aBelt == Belt.JGIT_DEFAULTS)
        {
            c.unset(SharedStore.GC_SECTION, null, SharedStore.AUTOPACKLIMIT_KEY);
            c.unset(SharedStore.GC_SECTION, null, SharedStore.AUTO_KEY);
        }
        if (aBelt == Belt.LIMITS_ONLY || aBelt == Belt.JGIT_DEFAULTS)
        {
            c.unset(SharedStore.FETCH_SECTION, null, SharedStore.AUTOGC_KEY);
        }
        c.save();

        Path workspace = tmp.resolve("workspaces").resolve("8");
        borrowingWorkspaceAt(workspace, x);
        assertNull(walk(workspace, x), "precondition: the workspace reads X through the store");
        Set<String> packsBefore = packs();

        for (int i = 1; i <= 52; i++)
        {
            remote.commitAndPush("main", Map.of("fetch-" + i + ".txt", "content " + i + "\n"),
                    "fetch " + i);
            if (i == 10)
            {
                remote.deleteRemoteBranch("tmp");
            }
            store.refreshNow(null);
        }
        assertNull(store.state().orElseThrow().heads().get("tmp"),
                "precondition: tmp was pruned, the store's refs no longer reach X");
        Set<String> packsAfter = packs();
        boolean inStore;
        // a repository opened afresh: what is on disk, not what an open handle still caches
        try (Repository fresh = Git.open(storeDir().toFile()).getRepository())
        {
            inStore = fresh.getObjectDatabase().has(x);
        }
        return new Outcome(inStore, walk(workspace, x), packsAfter.containsAll(packsBefore),
                packsAfter.size());
    }


    /** A repository whose objects directory borrows the store's, with a branch at {@code aTip}. */
    private static void borrowingWorkspaceAt(Path aDir, ObjectId aTip)
        throws IOException, GitAPIException
    {
        Files.createDirectories(aDir);
        Git.init().setInitialBranch("main").setDirectory(aDir.toFile()).call().close();
        Path alternates = aDir.resolve(".git").resolve("objects").resolve("info")
                .resolve("alternates");
        Files.createDirectories(alternates.getParent());
        Files.writeString(alternates, "../../../" + SharedStore.DIR + "/objects\n");
        try (Repository r = Git.open(aDir.toFile()).getRepository())
        {
            RefUpdate u = r.updateRef(Constants.R_HEADS + "review");
            u.setNewObjectId(aTip);
            assertEquals(RefUpdate.Result.NEW, u.update());
        }
    }


    /**
     * Walks every commit, tree and blob reachable from {@code aTip} in a freshly opened repository
     * and checks each object's bytes; answers null, or what made the walk fail.
     *
     * <p>
     * ⚠ JGit's JVM-wide {@link RepositoryCache} is emptied first. A repository reaches a BARE
     * alternate through that cache, and a cached handle keeps its pack files open — on Linux a pack
     * a collection deleted stays readable through the open descriptor. Without this the borrowing
     * workspace of the control arm kept walking a history that was already gone from the disk
     * (measured: the control then failed only in some runs). The damage is on disk whatever the
     * cache holds; it would surface when the cache lets go, or at the next start.
     * </p>
     */
    private static Exception walk(Path aDir, ObjectId aTip)
    {
        RepositoryCache.clear();
        ObjectChecker checker = new ObjectChecker();
        int objects = 0;
        try (Repository r = Git.open(aDir.toFile()).getRepository();
                ObjectWalk walk = new ObjectWalk(r))
        {
            walk.markStart(walk.parseCommit(aTip));
            for (RevCommit commit = walk.next(); commit != null; commit = walk.next())
            {
                check(r, checker, commit);
                objects++;
            }
            for (RevObject o = walk.nextObject(); o != null; o = walk.nextObject())
            {
                check(r, checker, o);
                objects++;
            }
            return objects > 3 ? null : new IllegalStateException("walked only " + objects);
        }
        catch (IOException | RuntimeException e)
        {
            return e;
        }
    }


    private static void check(Repository aRepository, ObjectChecker aChecker, RevObject aObject)
        throws IOException
    {
        ObjectLoader loader = aRepository.open(aObject);
        aChecker.check(aObject, loader.getType(), loader.getCachedBytes());
    }


    private Set<String> packs() throws IOException
    {
        Set<String> names = new TreeSet<>();
        try (Stream<Path> files = Files.list(storeDir().resolve("objects").resolve("pack")))
        {
            files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".pack"))
                    .forEach(names::add);
        }
        return names;
    }


    @Test
    void theStoreAsItIsConfiguredNeverLosesAnObject() throws IOException, GitAPIException
    {
        Outcome o = fiftyTwoFetches(Belt.PRODUCTION);
        assertTrue(o.inStore(), "X stays in the store though no ref reaches it");
        assertNull(o.walk(), "the borrowing workspace's history walks completely");
        assertTrue(o.packsKept(), "no pack was removed");
        assertEquals(53, o.packs(), "one pack per non-empty fetch: 1 before, 52 after");
        assertBelt(store.repository().getConfig());

        // and an explicit AUTOMATIC collection finds nothing to do on this configuration
        Set<String> before = packs();
        store.repository().autoGC(NullProgressMonitor.INSTANCE);
        assertEquals(before, packs(), "Repository.autoGC returns without touching a pack");
    }


    @Test
    void switchingOffTheFetchCollectionAloneKeepsEveryObject() throws IOException, GitAPIException
    {
        Outcome o = fiftyTwoFetches(Belt.FETCH_AUTOGC_ONLY);
        assertTrue(o.inStore());
        assertNull(o.walk());
        assertTrue(o.packsKept());
    }


    @Test
    void zeroLimitsAloneKeepEveryObjectThoughFetchesAutoCollect()
        throws IOException, GitAPIException
    {
        Outcome o = fiftyTwoFetches(Belt.LIMITS_ONLY);
        assertTrue(o.inStore());
        assertNull(o.walk());
        assertTrue(o.packsKept());
    }


    @Test
    void withJGitsDefaultsTheFiftyFirstFetchDestroysTheBorrowingWorkspace()
        throws IOException, GitAPIException
    {
        // the planted control, kept: it proves the three tests above could fail - that the
        // scenario does run a collection and that a collection does delete X. Without the belt the
        // fetch that makes the 51st pack repacks what the refs reach and drops the rest.
        Outcome o = fiftyTwoFetches(Belt.JGIT_DEFAULTS);
        assertFalse(o.inStore(), "the collection deleted X from the store");
        assertFalse(o.packsKept(), "by deleting the packs that held it");
        assertTrue(o.packs() < 10, "the store was repacked (" + o.packs() + " packs)");
        assertInstanceOf(org.eclipse.jgit.errors.MissingObjectException.class, o.walk(),
                "and the editor workspace that borrowed X is broken");
    }


    @Test
    void aFirstFetchListenerIsToldOnceWhetherItRegisteredBeforeOrAfterThatFetch() throws IOException
    {
        // RV-P30 M1: anonymous mode fetches at start-up, before the bean that wants to know is
        // built - a listener registered after the first fetch was never told
        SharedStore s = newStore(Duration.ofSeconds(20));
        List<String> told = new ArrayList<>();
        s.onFirstFetch(() -> told.add("early"));
        assertEquals(List.of(), told, "nothing was fetched yet");
        s.refreshNow(null);
        assertEquals(List.of("early"), told, "told by the first fetch");
        s.onFirstFetch(() -> told.add("late"));
        assertEquals(List.of("early", "late"), told, "a late listener is told at once");
        s.refreshNow(null);
        s.onFirstFetch(() ->
        {
            throw new IllegalStateException("planted: a listener that fails");
        });
        assertEquals(List.of("early", "late"), told, "each once, and a failing one fails nothing");
    }
}
