package net.cumba.corej.editor.corpus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.editor.git.CorpusSource;
import net.cumba.corej.editor.git.SnapshotSource;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * RV-P31 L3: the named-id index is keyed by the content of the trees it reads, not by the commit,
 * so commits (and users' workspace heads) holding the same {@code registers/},
 * {@code documentation/} and {@code src/test/java/} share one index; concurrent first asks build it
 * once.
 */
class NamedIdIndexTest
{

    @TempDir
    Path tmp;

    private Git git;

    private Repository repo;

    @BeforeEach
    void setUp() throws GitAPIException
    {
        git = Git.init().setBare(true).setDirectory(tmp.resolve("repo.git").toFile()).call();
        repo = git.getRepository();
    }


    @AfterEach
    void tearDown()
    {
        git.close();
    }


    /** A commit of exactly {@code aFiles}. */
    private ObjectId commit(Map<String, String> aFiles) throws IOException
    {
        try (ObjectInserter ins = repo.newObjectInserter())
        {
            DirCache index = DirCache.newInCore();
            DirCacheBuilder b = index.builder();
            for (Map.Entry<String, String> f : new TreeMap<>(aFiles).entrySet())
            {
                DirCacheEntry e = new DirCacheEntry(f.getKey());
                e.setFileMode(FileMode.REGULAR_FILE);
                e.setObjectId(ins.insert(Constants.OBJ_BLOB,
                        f.getValue().getBytes(StandardCharsets.UTF_8)));
                b.add(e);
            }
            b.finish();
            CommitBuilder commit = new CommitBuilder();
            commit.setTreeId(index.writeTree(ins));
            PersonIdent who = new PersonIdent("T", "t@x.test");
            commit.setAuthor(who);
            commit.setCommitter(who);
            commit.setMessage("tree");
            ObjectId id = ins.insert(commit);
            ins.flush();
            return id;
        }
    }

    /** A source that counts the index builds: each walks {@code registers} once. */
    private static class Counting implements CorpusSource
    {

        private final CorpusSource inner;

        private final AtomicInteger builds;

        Counting(CorpusSource aInner, AtomicInteger aBuilds)
        {
            inner = aInner;
            builds = aBuilds;
        }


        @Override
        public Optional<byte[]> read(String aPath) throws IOException
        {
            return inner.read(aPath);
        }


        @Override
        public List<TreeEntry> list(String aDirectory) throws IOException
        {
            if ("registers".equals(aDirectory))
            {
                builds.incrementAndGet();
            }
            return inner.list(aDirectory);
        }


        @Override
        public boolean exists(String aPath) throws IOException
        {
            return inner.exists(aPath);
        }


        @Override
        public Optional<String> treeId(String aDirectory) throws IOException
        {
            return inner.treeId(aDirectory);
        }
    }

    @Test
    void commitsWithTheSameTreesShareOneIndex() throws IOException
    {
        Map<String, String> files = new TreeMap<>(Map.of("registers/retired.tsv",
                "COREJ-SDTM-0042\n", "rules-src/checks/COREJ/COREJ-SDTM-0001.yaml", "a\n"));
        ObjectId first = commit(files);
        // a rule edit: a new commit, the three trees unchanged (src/test/java is absent in both)
        files.put("rules-src/checks/COREJ/COREJ-SDTM-0001.yaml", "b\n");
        ObjectId second = commit(files);
        AtomicInteger builds = new AtomicInteger();
        NamedIdIndex index = new NamedIdIndex();
        CorpusSource a = new Counting(new SnapshotSource(repo, first), builds);
        CorpusSource b = new Counting(new SnapshotSource(repo, second), builds);
        assertNotEquals(first, second);
        assertEquals(NamedIdIndex.key(a, first.name()), NamedIdIndex.key(b, second.name()));

        assertTrue(index.lookup(a, first.name(), "COREJ-SDTM-0042").isPresent());
        assertTrue(index.lookup(b, second.name(), "COREJ-SDTM-0042").isPresent());
        assertEquals(1, builds.get(), "the second commit reuses the first one's index");

        // a register edit moves the key: the index is built again and sees the new name
        files.put("registers/retired.tsv", "COREJ-SDTM-0042\nCOREJ-SDTM-0043\n");
        ObjectId third = commit(files);
        CorpusSource c = new Counting(new SnapshotSource(repo, third), builds);
        assertTrue(index.lookup(c, third.name(), "COREJ-SDTM-0043").isPresent());
        assertEquals(2, builds.get());
        assertTrue(index.lookup(a, first.name(), "COREJ-SDTM-0043").isEmpty());
        assertEquals(2, builds.get());
    }


    @Test
    void aSourceWithoutTreeIdsIsIndexedPerCommit() throws IOException
    {
        CorpusSource plain = new CorpusSource()
        {

            @Override
            public Optional<byte[]> read(String aPath)
            {
                return Optional.empty();
            }


            @Override
            public List<TreeEntry> list(String aDirectory)
            {
                return List.of();
            }


            @Override
            public boolean exists(String aPath)
            {
                return false;
            }
        };
        assertEquals("commit:abc", NamedIdIndex.key(plain, "abc"));
    }


    @Test
    void concurrentFirstAsksBuildOnce() throws Exception
    {
        ObjectId head = commit(Map.of("registers/retired.tsv", "COREJ-SDTM-0042\n"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger builds = new AtomicInteger();
        CorpusSource blocking = new Counting(new SnapshotSource(repo, head), builds)
        {

            @Override
            public List<TreeEntry> list(String aDirectory) throws IOException
            {
                List<TreeEntry> entries = super.list(aDirectory);
                if ("registers".equals(aDirectory))
                {
                    entered.countDown();
                    try
                    {
                        assertTrue(release.await(30, TimeUnit.SECONDS));
                    }
                    catch (InterruptedException e)
                    {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
                return entries;
            }
        };
        NamedIdIndex index = new NamedIdIndex();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Runnable ask = () ->
        {
            try
            {
                assertTrue(index.lookup(blocking, head.name(), "COREJ-SDTM-0042").isPresent());
            }
            catch (Throwable t)
            {
                failed.compareAndSet(null, t);
            }
        };
        Thread first = new Thread(ask, "first-ask");
        first.start();
        assertTrue(entered.await(30, TimeUnit.SECONDS));
        Thread second = new Thread(ask, "second-ask");
        second.start();
        // the decisive state: the second ask waits — on the first one's build (single-flight), or,
        // without it, inside its own build at the release latch, which counted a second build
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (second.getState() != Thread.State.WAITING
                && second.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline)
        {
            Thread.onSpinWait();
        }
        release.countDown();
        first.join(30_000);
        second.join(30_000);
        assertNull(failed.get());
        assertEquals(1, builds.get(), "the second ask waited for the first one's build");
    }
}
