package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestClock;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PLAN-bugfix-rule-editor-no-storage-for-readonly 3.2: one source per commit, however many readers
 * and however they arrive (test 4), kept while it is read and dropped when idle.
 */
class RefTreesTest
{

    private static final int READERS = 8;

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private Repository repository;

    private ObjectId c1;

    private final TestClock clock = new TestClock();

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        repository = remote.seed().getRepository();
        c1 = remote.tip("main");
    }


    @AfterEach
    void tearDown()
    {
        remote.close();
    }


    @Test
    @SuppressWarnings("PMD.CloseResource") // the pool is shut down in the finally block
    void concurrentFirstReadsOfOneCommitGetOneSource() throws Exception
    {
        // test 4. The factory parks until every other reader has arrived: with a memo that makes
        // a source per caller (get-then-put) all eight would be inside the factory by then.
        AtomicInteger made = new AtomicInteger();
        CountDownLatch inFactory = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RefTrees trees = new RefTrees(commit ->
        {
            made.incrementAndGet();
            inFactory.countDown();
            await(release);
            return new SnapshotSource(repository, commit);
        }, Duration.ofHours(2), clock);

        ExecutorService pool = Executors.newFixedThreadPool(READERS);
        try
        {
            List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
            List<Future<SnapshotSource>> results = new ArrayList<>();
            results.add(pool.submit(() -> read(trees, threads)));
            assertTrue(inFactory.await(10, TimeUnit.SECONDS), "the first reader makes the source");
            for (int i = 1; i < READERS; i++)
            {
                results.add(pool.submit(() -> read(trees, threads)));
            }
            awaitAllParked(threads);
            release.countDown();

            Set<SnapshotSource> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Future<SnapshotSource> r : results)
            {
                distinct.add(r.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, distinct.size(), "one source instance for all " + READERS);
            assertEquals(1, made.get(), "made once");
            assertEquals(Set.of(c1), trees.commits());
        }
        finally
        {
            release.countDown();
            pool.shutdownNow();
        }
    }


    private SnapshotSource read(RefTrees aTrees, List<Thread> aThreads)
    {
        aThreads.add(Thread.currentThread());
        return aTrees.source(c1);
    }


    /**
     * Waits until every reader has arrived and is held: inside the memo (blocked on the entry the
     * first reader is computing) or inside the parked factory. A bounded wait for a STATE, not a
     * timing window: it ends as soon as the state holds and fails the test when it never does.
     */
    private static void awaitAllParked(List<Thread> aThreads) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline)
        {
            List<Thread> seen = List.copyOf(aThreads);
            if (seen.size() == READERS && seen.stream().allMatch(RefTreesTest::held))
            {
                return;
            }
            Thread.sleep(2);
        }
        throw new AssertionError("the readers never all arrived: "
                + aThreads.stream().map(t -> t.getName() + "=" + t.getState()).toList());
    }


    private static boolean held(Thread aThread)
    {
        Thread.State s = aThread.getState();
        return s == Thread.State.BLOCKED || s == Thread.State.WAITING
                || s == Thread.State.TIMED_WAITING;
    }


    private static void await(CountDownLatch aLatch)
    {
        try
        {
            if (!aLatch.await(10, TimeUnit.SECONDS))
            {
                throw new IllegalStateException("the test never released the factory");
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }


    @Test
    void aSourceIsSharedPerCommitAndDistinctAcrossCommits() throws IOException, GitAPIException
    {
        RefTrees trees = new RefTrees(commit -> new SnapshotSource(repository, commit),
                Duration.ofHours(2), clock);
        SnapshotSource first = trees.source(c1);
        ObjectId c2 = remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: 2\n"),
                "second");
        assertSame(first, trees.source(c1), "the same commit, the same source");
        assertSame(first, trees.source(ObjectId.fromString(c1.name())), "whatever id object asks");
        SnapshotSource second = trees.source(c2);
        assertNotSame(first, second);
        assertEquals(Set.of(c1, c2.toObjectId()), trees.commits());
        assertEquals("Core: 2\n",
                new String(second.read(RemoteRepo.CHECK_F).orElseThrow(), StandardCharsets.UTF_8));
        assertTrue(first.read(RemoteRepo.CHECK_F).orElseThrow().length > 9,
                "each source reads its own commit");
    }


    @Test
    void anIdleSourceIsDroppedAndMadeAgainWhileAReadOneStays() throws IOException, GitAPIException
    {
        AtomicInteger made = new AtomicInteger();
        RefTrees trees = new RefTrees(commit ->
        {
            made.incrementAndGet();
            return new SnapshotSource(repository, commit);
        }, Duration.ofHours(2), clock);
        ObjectId c2 = remote
                .commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: 2\n"), "second")
                .toObjectId();
        SnapshotSource idle = trees.source(c1);
        trees.source(c2);
        clock.advance(Duration.ofMinutes(119));
        trees.source(c2); // read again: stays
        assertEquals(0, trees.evictIdle(), "nothing is idle for two hours yet");
        clock.advance(Duration.ofMinutes(2));
        assertEquals(1, trees.evictIdle(), "c1 was last read two hours and a minute ago");
        assertEquals(Set.of(c2), trees.commits());
        assertTrue(idle.exists(RemoteRepo.CHECK_A), "a request still holding it keeps reading");
        assertNotSame(idle, trees.source(c1), "the next read makes it again");
        assertEquals(3, made.get());
    }
}
