package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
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
 * A commit's tree as the anonymous clone serves it (§5.8.4): regular and executable files are read,
 * listed and exist; directories, symlinks and dot files are neither served nor listed.
 */
class SnapshotSourceTest
{

    @TempDir
    Path tmp;

    private Git git;

    private SnapshotSource source;

    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        // the tree is written object by object, so its modes do not depend on the file system
        git = Git.init().setBare(true).setDirectory(tmp.resolve("repo.git").toFile()).call();
        Repository repo = git.getRepository();
        try (ObjectInserter ins = repo.newObjectInserter())
        {
            DirCache index = DirCache.newInCore();
            DirCacheBuilder b = index.builder();
            add(b, ins, "d/a.yaml", FileMode.REGULAR_FILE, "a\n");
            add(b, ins, "d/.hidden", FileMode.REGULAR_FILE, "h\n");
            add(b, ins, "d/link", FileMode.SYMLINK, "a.yaml");
            add(b, ins, "d/run.sh", FileMode.EXECUTABLE_FILE, "#!/bin/sh\n");
            add(b, ins, "d/sub/x.yaml", FileMode.REGULAR_FILE, "x\n");
            b.finish();
            CommitBuilder commit = new CommitBuilder();
            commit.setTreeId(index.writeTree(ins));
            PersonIdent who = new PersonIdent("T", "t@x.test");
            commit.setAuthor(who);
            commit.setCommitter(who);
            commit.setMessage("tree");
            ObjectId id = ins.insert(commit);
            ins.flush();
            source = new SnapshotSource(repo, id);
        }
    }


    private static void add(DirCacheBuilder aBuilder, ObjectInserter aInserter, String aPath,
            FileMode aMode, String aContent)
        throws IOException
    {
        DirCacheEntry e = new DirCacheEntry(aPath);
        e.setFileMode(aMode);
        e.setObjectId(
                aInserter.insert(Constants.OBJ_BLOB, aContent.getBytes(StandardCharsets.UTF_8)));
        aBuilder.add(e);
    }


    @AfterEach
    void tearDown()
    {
        git.close();
    }


    @Test
    void onlyRegularAndExecutableFilesAreRead() throws IOException
    {
        assertArrayEquals("a\n".getBytes(StandardCharsets.UTF_8),
                source.read("d/a.yaml").orElseThrow());
        assertArrayEquals("#!/bin/sh\n".getBytes(StandardCharsets.UTF_8),
                source.read("d/run.sh").orElseThrow());
        assertTrue(source.read("d/link").isEmpty(), "a symlink is never served");
        assertTrue(source.read("d/sub").isEmpty(), "a directory is no file");
        assertTrue(source.read("d/nope").isEmpty());
    }


    @Test
    void onlyRegularAndExecutableFilesExist() throws IOException
    {
        assertTrue(source.exists("d/a.yaml"));
        assertTrue(source.exists("d/run.sh"));
        assertFalse(source.exists("d/link"));
        assertFalse(source.exists("d/sub"));
        assertFalse(source.exists("d/nope"));
    }


    @Test
    void aListingShowsFilesAndDirectoriesButNoDotFilesOrSymlinks() throws IOException
    {
        assertEquals(List.of(new CorpusSource.TreeEntry("a.yaml", false, 2),
                new CorpusSource.TreeEntry("run.sh", false, 10),
                new CorpusSource.TreeEntry("sub", true, 0)), source.list("d"));
        assertTrue(source.list("d/a.yaml").isEmpty(), "a file has no listing");
        assertTrue(source.list("nope").isEmpty());
    }
}
