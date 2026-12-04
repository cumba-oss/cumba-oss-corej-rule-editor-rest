package net.cumba.corej.editor.git;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import org.eclipse.jgit.api.CreateBranchCommand.SetupUpstreamMode;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.EmptyCommitException;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.lib.BranchTrackingStatus;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.ReflogEntry;
import org.eclipse.jgit.lib.ReflogReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.jspecify.annotations.Nullable;

/**
 * One editor's working copy of the bound repository (§5.1.5) and every git operation the editor
 * performs on it (§5.2). It is built ON THE SHARED STORE
 * (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4): {@code objects/info/alternates} names the
 * store's object directory by a RELATIVE path, so the workspace holds its files and its own commits
 * and borrows the whole fetched history. It never fetches from the forge itself: a "fetch"
 * refreshes the store and copies the store's branch heads into {@code refs/remotes/origin/*} (no
 * object travels); {@code origin} stays the forge for pushes. ⛔ The store must therefore never lose
 * an object ({@link SharedStore}), and the workspace must never collect either — its own garbage
 * collection, the automatic one included, would COPY the borrowed history into the workspace — so
 * {@code gc.auto} and {@code gc.autopacklimit} are 0 here too. The §5.8 rules:
 * <ul>
 * <li>created with {@code core.symlinks=false} and {@code core.hooksPath} pointing at an empty,
 * server-owned directory (§5.8.3). JGit runs repository hooks otherwise, so a planted
 * {@code .git/hooks/pre-commit} would run as the server. ⚠ {@code core.hooksPath} is the control
 * that holds: commits also pass {@code --no-verify}, but that skips only {@code pre-commit} and
 * {@code commit-msg} — JGit still runs {@code post-commit} (and {@code pre-push} on a push) from
 * the hooks directory (security review INFO; WorkspaceTest plants all four);</li>
 * <li>the default branch is read-only: file writes, commits and pushes on it are refused (§5.2,
 * review M2), compared case-insensitively (a case-insensitive file system aliases {@code MAIN} to
 * {@code main}). ⚠ This is a convenience of the editor, not the barrier: the name is frozen at
 * clone, so the FORGE's branch protection on the default branch is what keeps it safe (security
 * review L7);</li>
 * <li>every branch name a request carries is a valid ref name not starting with {@code -} (security
 * review L6), before JGit sees it;</li>
 * <li>branch switch and update-from-* need a clean tree (§5.2, review H4); a conflicting merge is
 * aborted by resetting to the pre-merge HEAD;</li>
 * <li>a push is never forced; non-fast-forward is reported (§5.2);</li>
 * <li>the last pushed SHA per branch is recorded in {@code .git/config} (§5.2, review M5), so
 * nothing the editor keeps ever shows up in {@code git status};</li>
 * <li>every operation, reads included, runs under the workspace {@link #lock() lock} (§5.8.4);</li>
 * <li>every transport (the store's fetch, a push) has a timeout (security review L11).</li>
 * </ul>
 */
public final class Workspace implements AutoCloseable
{

    static final String ORIGIN = "origin";

    /** {@code [cumba-editor] default-branch = <name>} in the clone's config. */
    static final String EDITOR_SECTION = "cumba-editor";

    static final String DEFAULT_BRANCH_KEY = "default-branch";

    /** {@code [cumba-editor-pushed "<branch>"] sha = <id>}: the push ledger. */
    static final String PUSHED_SECTION = "cumba-editor-pushed";

    static final String PUSHED_SHA_KEY = "sha";

    /** A marker under {@code .git/} whose mtime is the workspace's last use (retention). */
    static final String LAST_USED_MARKER = "cumba-editor-last-used";

    /** How a reflog entry of a local branch starts when history was made on the branch HERE. */
    private static final List<String> LOCAL_HISTORY = List.of("commit", "merge", "rebase",
            "cherry-pick", "reset");

    /** The transport timeout when none is configured (seconds, JGit's unit). */
    public static final int DEFAULT_GIT_TIMEOUT_SECONDS = 60;

    /** {@link GitHook} operation: the clone-time creation of the default branch. */
    static final String OP_BRANCH_CREATE = "branchCreate";

    /** {@link GitHook} operation: the merge of {@link #updateFrom}. */
    static final String OP_MERGE = "merge";

    /**
     * Called before a JGit operation that a fixture cannot make fail (visible for tests,
     * PLAN-test-seams-flb TS-12d): a test throws from it to stand in for a failing
     * {@link Workspace#OP_BRANCH_CREATE} or {@link Workspace#OP_MERGE}; production uses
     * {@link Workspace#NO_HOOK}.
     */
    @FunctionalInterface
    interface GitHook
    {

        void before(String aOperation) throws GitAPIException;
    }

    /** The production {@link GitHook}: does nothing. */
    static final GitHook NO_HOOK = aOperation ->
    {
    };

    private final Path dir;

    private final Git git;

    private final Repository repo;

    private final String defaultBranch;

    private final ReentrantLock lock = new ReentrantLock(true);

    private final WorkingTreeSource source;

    private final int gitTimeoutSeconds;

    private final GitHook gitHook;

    private final SharedStore store;

    private volatile boolean retired;

    private Workspace(Path aDir, Git aGit, String aDefaultBranch, SharedStore aStore,
            int aGitTimeoutSeconds, GitHook aGitHook)
    {
        gitHook = aGitHook;
        dir = aDir;
        git = aGit;
        repo = aGit.getRepository();
        defaultBranch = aDefaultBranch;
        store = aStore;
        source = new WorkingTreeSource(aDir);
        gitTimeoutSeconds = aGitTimeoutSeconds;
    }


    /** Whether a workspace clone exists at the directory. */
    public static boolean exists(Path aDir)
    {
        return Files.isDirectory(aDir.resolve(Constants.DOT_GIT));
    }


    /**
     * Builds a new workspace on the shared store, on the default branch at {@code aState}'s commit
     * of it.
     *
     * @see #create(Path, String, String, String, SharedStore, StoreState, Path, int)
     */
    static Workspace create(Path aDir, String aUrl, String aDefaultBranch, SharedStore aStore,
            StoreState aState, Path aHooksDir)
        throws IOException
    {
        return create(aDir, aUrl, aDefaultBranch, aDefaultBranch, aStore, aState, aHooksDir,
                DEFAULT_GIT_TIMEOUT_SECONDS);
    }


    /**
     * Builds a new workspace on the shared store: {@code init}, the hardening and no-collection
     * config, the alternates file, the store's branch heads copied into
     * {@code refs/remotes/origin/*}, {@code aStartBranch} created tracking its remote, then a hard
     * reset onto it. Nothing is fetched and no object is copied: the commit is read through the
     * alternates.
     *
     * <p>
     * ⚠ Not {@code checkout -b}: with HEAD already pointing at the (unborn) branch of that name,
     * JGit's two-tree checkout sees head == merge for every path and KEEPS the empty index, leaving
     * the working tree empty. The one-tree checkout of a hard reset populates it unconditionally.
     * </p>
     *
     * @param aStartBranch
     *            the branch the workspace starts on: what its session looks at
     * @param aState
     *            the store's state the session may read; the workspace's HEAD is this state's
     *            commit of {@code aStartBranch}
     * @param aGitTimeoutSeconds
     *            the timeout of every push of this workspace (security review L11)
     * @throws IOException
     *             when {@code aState} lacks the start branch, or the workspace cannot be built
     */
    public static Workspace create(Path aDir, String aUrl, String aDefaultBranch,
            String aStartBranch, SharedStore aStore, StoreState aState, Path aHooksDir,
            int aGitTimeoutSeconds)
        throws IOException
    {
        return create(aDir, aUrl, aDefaultBranch, aStartBranch, aStore, aState, aHooksDir,
                aGitTimeoutSeconds, NO_HOOK);
    }


    /**
     * {@link #create(Path, String, String, String, SharedStore, StoreState, Path, int)} with a
     * {@link GitHook} (visible for tests, TS-12d), kept by the workspace for {@link #updateFrom}.
     */
    @SuppressWarnings("PMD.CloseResource") // owned by the returned Workspace, closed on failure
    static Workspace create(Path aDir, String aUrl, String aDefaultBranch, String aStartBranch,
            SharedStore aStore, StoreState aState, Path aHooksDir, int aGitTimeoutSeconds,
            GitHook aGitHook)
        throws IOException
    {
        if (aState.ref(RefKey.branch(aStartBranch)).isEmpty())
        {
            throw new IOException("the remote has no branch '" + aStartBranch + "'");
        }
        Files.createDirectories(aDir);
        Git g = null;
        try
        {
            // the alternates file must be there BEFORE the object database is first used: JGit
            // reads it once per handle. So: init, close, write it, open again.
            Git.init().setDirectory(aDir.toFile()).setInitialBranch(aStartBranch).call().close();
            borrowFrom(aDir, aStore);
            g = Git.open(aDir.toFile());
            StoredConfig c = g.getRepository().getConfig();
            configure(c, aHooksDir);
            c.setString("remote", ORIGIN, "url", aUrl);
            c.setString("remote", ORIGIN, "fetch", "+refs/heads/*:refs/remotes/" + ORIGIN + "/*");
            c.setString(EDITOR_SECTION, null, DEFAULT_BRANCH_KEY, aDefaultBranch);
            c.save();
            Workspace ws = new Workspace(aDir, g, aDefaultBranch, aStore, aGitTimeoutSeconds,
                    aGitHook);
            ws.syncFrom(aState);
            aGitHook.before(OP_BRANCH_CREATE);
            g.branchCreate().setName(aStartBranch).setStartPoint(ORIGIN + "/" + aStartBranch)
                    .setUpstreamMode(SetupUpstreamMode.TRACK).call();
            g.reset().setMode(ResetType.HARD).setRef(Constants.R_HEADS + aStartBranch).call();
            ws.touch();
            return ws;
        }
        catch (IOException e)
        {
            closeQuietly(g);
            throw e;
        }
        catch (GitAPIException | RuntimeException e)
        {
            closeQuietly(g);
            throw new IOException("building the workspace failed: " + e.getMessage(), e);
        }
    }


    /**
     * Writes {@code objects/info/alternates} of the repository in {@code aDir}, naming the shared
     * store's object directory RELATIVE to the workspace's own (git resolves it from there), so the
     * workspace root can be moved or mounted elsewhere as a whole:
     * {@code ../../../.store.git/objects} for {@code <root>/<user id>/.git/objects}.
     *
     * @return whether the file was written (false: it was there already)
     */
    private static boolean borrowFrom(Path aDir, SharedStore aStore) throws IOException
    {
        Path objects = aDir.toAbsolutePath().normalize().resolve(Constants.DOT_GIT)
                .resolve("objects");
        Path alternates = objects.resolve("info").resolve("alternates");
        if (Files.exists(alternates))
        {
            return false;
        }
        Path storeObjects = aStore.directory().toAbsolutePath().normalize().resolve("objects");
        String relative = objects.relativize(storeObjects).toString().replace('\\', '/');
        Files.createDirectories(alternates.getParent());
        Files.writeString(alternates, relative + "\n", StandardCharsets.UTF_8);
        return true;
    }


    private static void closeQuietly(@Nullable Git aGit)
    {
        if (aGit != null)
        {
            aGit.close();
        }
    }


    /** Opens an existing workspace, re-asserting its config. */
    static Workspace open(Path aDir, SharedStore aStore, Path aHooksDir) throws IOException
    {
        return open(aDir, aStore, aHooksDir, DEFAULT_GIT_TIMEOUT_SECONDS);
    }


    /**
     * Opens an existing workspace, re-asserting the hardening and no-collection config. A workspace
     * from before the shared store (a full clone of its own, no alternates file) gets the
     * alternates now: what later reaches the store is then visible to its merges, and nothing of
     * its own is touched.
     *
     * @param aGitTimeoutSeconds
     *            the timeout of every push of this workspace (security review L11)
     */
    public static Workspace open(Path aDir, SharedStore aStore, Path aHooksDir,
            int aGitTimeoutSeconds)
        throws IOException
    {
        Git g = Git.open(aDir.toFile());
        try
        {
            StoredConfig c = g.getRepository().getConfig();
            String def = c.getString(EDITOR_SECTION, null, DEFAULT_BRANCH_KEY);
            if (def == null || def.isBlank())
            {
                throw new IOException(aDir.getFileName() + " is not an editor workspace (no "
                        + EDITOR_SECTION + "." + DEFAULT_BRANCH_KEY + ")");
            }
            if (borrowFrom(aDir, aStore))
            {
                // JGit reads the alternates once per handle: open a new one
                g.close();
                g = Git.open(aDir.toFile());
                c = g.getRepository().getConfig();
            }
            configure(c, aHooksDir);
            c.save();
            return new Workspace(aDir, g, def, aStore, aGitTimeoutSeconds, NO_HOOK);
        }
        catch (IOException | RuntimeException e)
        {
            g.close();
            throw e;
        }
    }


    /**
     * A workspace's own configuration, written at creation and re-asserted at every open: the
     * hardening, and no garbage collection — a collection of a repository that borrows its history
     * copies that history into it (measured: a 3 kB workspace grew past its 28 kB store), and JGit
     * collects on its own after a merge.
     */
    private static void configure(StoredConfig aConfig, Path aHooksDir)
    {
        harden(aConfig, aHooksDir);
        aConfig.setInt(SharedStore.GC_SECTION, null, SharedStore.AUTO_KEY, 0);
        aConfig.setInt(SharedStore.GC_SECTION, null, SharedStore.AUTOPACKLIMIT_KEY, 0);
    }


    /**
     * The hardening every repository this server owns carries (§5.8.3): no symlinks, and hooks read
     * from the empty, server-owned directory.
     */
    static void harden(StoredConfig aConfig, Path aHooksDir)
    {
        aConfig.setBoolean("core", null, "symlinks", false);
        aConfig.setString("core", null, "hooksPath",
                aHooksDir.toAbsolutePath().normalize().toString());
    }


    static String remoteRef(String aBranch)
    {
        return Constants.R_REMOTES + ORIGIN + "/" + aBranch;
    }


    /**
     * The workspace's directory: the clone's working tree root.
     */
    public Path directory()
    {
        return dir;
    }


    public String defaultBranch()
    {
        return defaultBranch;
    }


    /** The lock every request holds while it touches this workspace (§5.8.4). */
    public ReentrantLock lock()
    {
        return lock;
    }


    /** The working tree as a {@link CorpusSource}. */
    public CorpusSource source()
    {
        return source;
    }


    /**
     * The HEAD commit as an immutable {@link CorpusSource}: unlike the working tree it may be read
     * after the lock is released — a later commit or checkout moves HEAD, never this snapshot (REST
     * review #5: the corpus index is built from it outside the lock).
     */
    public SnapshotSource headSnapshot() throws IOException
    {
        return new SnapshotSource(repo, head());
    }


    /**
     * Marks the workspace as removed (retention, security review L10): a request that obtained it
     * before the deletion and was waiting for its lock must not use it.
     */
    void retire()
    {
        retired = true;
    }


    /** Whether the workspace was removed since it was handed out. */
    public boolean isRetired()
    {
        return retired;
    }


    /** Records a use for the retention sweep. */
    public void touch() throws IOException
    {
        Path marker = repo.getDirectory().toPath().resolve(LAST_USED_MARKER);
        Files.writeString(marker, Instant.now().toString());
    }


    /** When the workspace was last used, by the marker's mtime (the directory's when absent). */
    public Instant lastUsed() throws IOException
    {
        return lastUsed(dir);
    }


    /** {@link #lastUsed()} of the workspace in {@code aDir}, without opening it. */
    static Instant lastUsed(Path aDir) throws IOException
    {
        Path marker = aDir.resolve(Constants.DOT_GIT).resolve(LAST_USED_MARKER);
        Path probe = Files.exists(marker) ? marker : aDir;
        return Files.getLastModifiedTime(probe).toInstant();
    }

    /**
     * What the workspace holds that the forge never had.
     *
     * @param unpushedBranches
     *            the local branches with commits that were never on the forge
     * @param uncommitted
     *            how many files are changed and not committed
     */
    public record Work(List<String> unpushedBranches, int uncommitted)
    {

        public Work
        {
            unpushedBranches = List.copyOf(unpushedBranches);
        }


        /** Whether there is nothing: a workspace without work is a copy of the forge's content. */
        public boolean none()
        {
            return unpushedBranches.isEmpty() && uncommitted == 0;
        }
    }

    /**
     * The work only this workspace holds: uncommitted changes (inside and outside the editable
     * trees) and the branches {@link #unpushed} reports. Retention and eviction decide by it.
     */
    public Work work() throws IOException
    {
        return work(false);
    }


    /**
     * {@link #work()}, for a workspace from before the shared store when {@code aLegacy} is set: a
     * branch that {@link #unpushed} reports, but whose reflog shows that nothing was ever made on
     * it here ({@link #onlyEverHeldFetchedCommits}), then counts as having been on the forge.
     */
    Work work(boolean aLegacy) throws IOException
    {
        List<String> unpushedBranches = new ArrayList<>();
        for (Ref r : repo.getRefDatabase().getRefsByPrefix(Constants.R_HEADS))
        {
            String name = r.getName().substring(Constants.R_HEADS.length());
            if (unpushed(name).unpushed() && !(aLegacy && onlyEverHeldFetchedCommits(r)))
            {
                unpushedBranches.add(name);
            }
        }
        return new Work(unpushedBranches, status().paths().size());
    }


    /**
     * Whether a local branch only ever held commits that were fetched: its reflog exists and holds
     * no {@code commit}, {@code merge}, {@code rebase}, {@code cherry-pick} or {@code reset} entry
     * — it was created from a remote branch and at most followed it. Such a branch was on the forge
     * even when the forge squash- or rebase-merged it and deleted it since. A branch without a
     * reflog proves nothing and answers false.
     */
    private boolean onlyEverHeldFetchedCommits(Ref aBranch) throws IOException
    {
        ReflogReader reader = repo.getRefDatabase().getReflogReader(aBranch);
        List<ReflogEntry> entries = reader == null ? List.of() : reader.getReverseEntries();
        if (entries.isEmpty())
        {
            return false;
        }
        for (ReflogEntry e : entries)
        {
            String comment = e.getComment();
            if (comment == null || LOCAL_HISTORY.stream().anyMatch(comment::startsWith))
            {
                return false;
            }
        }
        return true;
    }


    /** Whether the workspace holds {@link #work() work} the forge never had. */
    boolean holdsWork() throws IOException
    {
        return !work().none();
    }


    /**
     * Marks the workspace used by a session: the commit identity (§5.1.7) and the last-use marker
     * (retention). Both write files — {@code .git/config} and the marker — so only the holder of
     * the {@link #lock() lock} may do it; a push saving the config at the same time would otherwise
     * race it.
     *
     * @throws IllegalStateException
     *             when the calling thread does not hold the lock
     */
    public void markUsedBy(String aName, String aEmail) throws IOException
    {
        if (!lock.isHeldByCurrentThread())
        {
            throw new IllegalStateException("markUsedBy needs the workspace lock");
        }
        setIdentity(aName, aEmail);
        touch();
    }


    /** Sets the commit identity (§5.1.7) merges and commits use. */
    public void setIdentity(String aName, String aEmail) throws IOException
    {
        StoredConfig c = repo.getConfig();
        if (!aName.equals(c.getString("user", null, "name"))
                || !aEmail.equals(c.getString("user", null, "email")))
        {
            c.setString("user", null, "name", aName);
            c.setString("user", null, "email", aEmail);
            c.save();
        }
    }

    // ---- state ---------------------------------------------------------------------------


    /**
     * The short name of the branch HEAD points to, as JGit reads it (a detached HEAD reads as its
     * commit id).
     *
     * @throws IOException
     *             when the repository cannot be read or has no HEAD
     */
    public String currentBranch() throws IOException
    {
        String b = repo.getBranch();
        if (b == null)
        {
            throw new IOException("the workspace has no current branch");
        }
        return b;
    }


    /**
     * The commit HEAD resolves to.
     *
     * @throws IOException
     *             when the repository cannot be read or has no HEAD commit
     */
    public ObjectId head() throws IOException
    {
        ObjectId id = repo.resolve(Constants.HEAD);
        if (id == null)
        {
            throw new IOException("the workspace has no HEAD commit");
        }
        return id;
    }


    /**
     * Whether a branch is the default branch — case-insensitively, since a case-insensitive file
     * system resolves {@code refs/heads/MAIN} to the same ref file as {@code main} (security review
     * L7).
     */
    public boolean isDefaultBranch(String aBranch)
    {
        return defaultBranch.equalsIgnoreCase(aBranch);
    }


    /**
     * The check every branch name from a request passes before JGit sees it (security review L6): a
     * valid ref name under {@code refs/heads/} that does not start with {@code -}. JGit's own
     * lookups would mostly refuse the rest by accident; this refuses it on purpose.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST}
     */
    public static String requireBranchName(String aName)
    {
        if (aName.isEmpty() || aName.startsWith("-")
                || !Repository.isValidRefName(Constants.R_HEADS + aName))
        {
            throw Errors.badRequest("'" + aName + "' is not a valid branch name");
        }
        return aName;
    }


    /** The uncommitted state, split by the allow-list. */
    public WorkTreeStatus status()
    {
        Status s;
        try
        {
            s = git.status().call();
        }
        catch (GitAPIException e)
        {
            throw Errors.git("git status failed", e);
        }
        Map<String, ChangedFile.Kind> kinds = new TreeMap<>();
        s.getUntracked().forEach(p -> kinds.put(p, ChangedFile.Kind.UNTRACKED));
        s.getAdded().forEach(p -> kinds.put(p, ChangedFile.Kind.ADDED));
        s.getModified().forEach(p -> kinds.put(p, ChangedFile.Kind.MODIFIED));
        s.getChanged().forEach(p -> kinds.put(p, ChangedFile.Kind.MODIFIED));
        s.getMissing().forEach(p -> kinds.put(p, ChangedFile.Kind.DELETED));
        s.getRemoved().forEach(p -> kinds.put(p, ChangedFile.Kind.DELETED));
        s.getConflicting().forEach(p -> kinds.put(p, ChangedFile.Kind.CONFLICTING));
        List<ChangedFile> allowed = new ArrayList<>();
        List<ChangedFile> ignored = new ArrayList<>();
        for (Map.Entry<String, ChangedFile.Kind> e : kinds.entrySet())
        {
            ChangedFile f = new ChangedFile(e.getKey(), e.getValue());
            (PathPolicy.isTracked(e.getKey()) ? allowed : ignored).add(f);
        }
        return new WorkTreeStatus(allowed, ignored);
    }


    private void requireClean()
    {
        WorkTreeStatus st = status();
        if (!st.isClean())
        {
            throw Errors.dirtyTree(st.paths());
        }
    }


    private void requireNotDefault(String aBranch)
    {
        if (isDefaultBranch(aBranch))
        {
            throw Errors.defaultBranch(aBranch);
        }
    }


    /**
     * The §5.8.4 check: the client's {@code {branch, head}} must still be the workspace's.
     *
     * @throws EditorException
     *             409 {@code STALE}
     */
    public void requireExpected(String aBranch, String aHead) throws IOException
    {
        String branch = currentBranch();
        String head = head().name();
        if (!branch.equals(aBranch))
        {
            throw Errors.stale("the current branch", branch, head);
        }
        if (!head.equals(aHead))
        {
            throw Errors.stale("HEAD", branch, head);
        }
    }


    /**
     * Push status of a local branch (review M5; PLAN-bugfix-rule-editor-no-storage-for-readonly
     * 3.4, RV-RO H3): "pushed" means <b>was on the forge</b>, decided in this order —
     * <ol>
     * <li>while the branch's tracking ref exists, the tracking status decides: ahead of it is
     * unpushed (a colleague's force-push over the user's commit leaves that commit unpushed,
     * whatever else knows it);</li>
     * <li>without a tracking ref (never pushed, or the forge deleted the branch and a fetch pruned
     * it) the branch is pushed when its head is recorded in the push ledger, or every commit it has
     * beyond the remote-tracking refs is in the SHARED STORE's own object database — which holds
     * only what was fetched from the forge. ⛔ Never asked of this workspace's object database: it
     * sees the store through its alternates and would count every local commit;</li>
     * <li>or when it was squash-merged: every path the branch changed since its merge base with the
     * remote default branch holds the branch's content there;</li>
     * <li>otherwise it is unpushed.</li>
     * </ol>
     * So a branch that was only switched to for a review and then deleted on the forge does not pin
     * its workspace, and a user's own commit is never mistaken for one that was on the forge.
     */
    public UnpushedInfo unpushed(String aBranch) throws IOException
    {
        ObjectId head = repo.resolve(Constants.R_HEADS + aBranch);
        if (head == null)
        {
            throw Errors.notFound("branch '" + aBranch + "'");
        }
        BranchTrackingStatus tracking = BranchTrackingStatus.of(repo, aBranch);
        if (tracking != null)
        {
            ObjectId remote = repo.resolve(tracking.getRemoteTrackingBranch());
            List<CommitInfo> commits = remote == null ? List.of() : commitsBetween(remote, head);
            return new UnpushedInfo(tracking.getAheadCount() > 0, true, tracking.getAheadCount(),
                    tracking.getBehindCount(), commits);
        }
        String pushed = lastPushed(aBranch);
        List<CommitInfo> own = head.name().equals(pushed) ? List.of()
                : neverOnTheForge(head, pushed);
        if (own.isEmpty() || squashMerged(head))
        {
            return new UnpushedInfo(false, false, 0, 0, List.of());
        }
        return new UnpushedInfo(true, false, own.size(), 0, own);
    }


    /**
     * The commits of a branch head that were never on the forge, newest first: those beyond every
     * remote-tracking ref and beyond the last pushed commit that the shared store's own object
     * database lacks. Empty when everything the branch holds was fetched from the forge.
     */
    private List<CommitInfo> neverOnTheForge(ObjectId aHead, @Nullable String aPushed)
        throws IOException
    {
        Optional<Repository> fetched = store.existing();
        List<CommitInfo> own = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo))
        {
            walk.markStart(walk.parseCommit(aHead));
            for (Ref r : repo.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES + ORIGIN + "/"))
            {
                ObjectId tip = r.getObjectId();
                if (tip != null)
                {
                    walk.markUninteresting(walk.parseCommit(tip));
                }
            }
            if (aPushed != null && repo.getObjectDatabase().has(ObjectId.fromString(aPushed)))
            {
                walk.markUninteresting(walk.parseCommit(ObjectId.fromString(aPushed)));
            }
            for (RevCommit c : walk)
            {
                // the STORE's repository: it has no alternates, so this is "fetched from the forge"
                if (fetched.isEmpty() || !fetched.get().getObjectDatabase().has(c))
                {
                    own.add(new CommitInfo(c.getName(), c.getShortMessage(),
                            c.getAuthorIdent().getName()));
                }
            }
        }
        return own;
    }


    /**
     * Whether the remote default branch contains a branch's net change: every path that differs
     * between the branch head and its merge base with the remote default branch holds the head's
     * content (or is absent likewise) on the remote default branch.
     */
    private boolean squashMerged(ObjectId aHead) throws IOException
    {
        ObjectId tip = repo.resolve(remoteRef(defaultBranch));
        if (tip == null)
        {
            return false;
        }
        try (RevWalk walk = new RevWalk(repo); TreeWalk trees = new TreeWalk(repo))
        {
            RevCommit head = walk.parseCommit(aHead);
            RevCommit target = walk.parseCommit(tip);
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(head);
            walk.markStart(target);
            RevCommit base = walk.next();
            if (base == null)
            {
                return false;
            }
            trees.setRecursive(true);
            trees.addTree(base.getTree());
            trees.addTree(head.getTree());
            trees.addTree(target.getTree());
            trees.setFilter(TreeFilter.ANY_DIFF);
            while (trees.next())
            {
                boolean changed = !trees.idEqual(0, 1)
                        || trees.getRawMode(0) != trees.getRawMode(1);
                boolean contained = trees.idEqual(1, 2)
                        && trees.getRawMode(1) == trees.getRawMode(2);
                if (changed && !contained)
                {
                    return false;
                }
            }
            return true;
        }
    }


    private List<CommitInfo> commitsBetween(ObjectId aBase, ObjectId aHead) throws IOException
    {
        List<CommitInfo> commits = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo))
        {
            walk.markStart(walk.parseCommit(aHead));
            walk.markUninteresting(walk.parseCommit(aBase));
            for (RevCommit c : walk)
            {
                commits.add(new CommitInfo(c.getName(), c.getShortMessage(),
                        c.getAuthorIdent().getName()));
            }
        }
        return commits;
    }


    /** The last SHA this server pushed for the branch, from the ledger; null when never. */
    public @Nullable String lastPushed(String aBranch)
    {
        return repo.getConfig().getString(PUSHED_SECTION, aBranch, PUSHED_SHA_KEY);
    }


    private void recordPushed(String aBranch, ObjectId aHead) throws IOException
    {
        StoredConfig c = repo.getConfig();
        c.setString(PUSHED_SECTION, aBranch, PUSHED_SHA_KEY, aHead.name());
        c.save();
    }


    /** The picker's view: local branches with push status, then remote-only ones. */
    public List<BranchInfo> branches() throws IOException
    {
        String current = currentBranch();
        List<BranchInfo> out = new ArrayList<>();
        List<Ref> locals = repo.getRefDatabase().getRefsByPrefix(Constants.R_HEADS);
        for (Ref r : locals)
        {
            String name = r.getName().substring(Constants.R_HEADS.length());
            ObjectId id = r.getObjectId();
            out.add(new BranchInfo(name, BranchInfo.Kind.LOCAL, id == null ? "" : id.name(),
                    name.equals(current), isDefaultBranch(name), unpushed(name)));
        }
        String prefix = Constants.R_REMOTES + ORIGIN + "/";
        for (Ref r : repo.getRefDatabase().getRefsByPrefix(prefix))
        {
            String name = r.getName().substring(prefix.length());
            if (Constants.HEAD.equals(name) || repo.exactRef(Constants.R_HEADS + name) != null)
            {
                continue;
            }
            ObjectId id = r.getObjectId();
            out.add(new BranchInfo(name, BranchInfo.Kind.REMOTE, id == null ? "" : id.name(), false,
                    isDefaultBranch(name), null));
        }
        return out;
    }

    // ---- network -------------------------------------------------------------------------


    /**
     * The workspace's {@code git fetch --prune origin}, THROUGH THE SHARED STORE: {@code aFetch}
     * refreshes the store and answers the state this session may read, and the workspace's
     * remote-tracking refs are set to that state's branch heads. No object travels — the workspace
     * reads the store's through its alternates — and the workspace itself never talks to the forge
     * here.
     *
     * @param aFetch
     *            refreshes the store on the session's own token and answers the state the session
     *            is authorised to read
     */
    public void fetch(Supplier<StoreState> aFetch) throws IOException
    {
        syncFrom(aFetch.get());
    }


    /**
     * Sets {@code refs/remotes/origin/*} to the branch heads of {@code aState} and removes the
     * remote-tracking refs it lacks (the prune).
     */
    void syncFrom(StoreState aState) throws IOException
    {
        String prefix = Constants.R_REMOTES + ORIGIN + "/";
        for (Ref r : repo.getRefDatabase().getRefsByPrefix(prefix))
        {
            String name = r.getName().substring(prefix.length());
            if (!aState.heads().containsKey(name))
            {
                RefUpdate drop = repo.updateRef(r.getName());
                drop.setForceUpdate(true);
                requireUpdated(drop.delete(), r.getName());
            }
        }
        for (Map.Entry<String, ObjectId> h : aState.heads().entrySet())
        {
            RefUpdate set = repo.updateRef(prefix + h.getKey());
            set.setNewObjectId(h.getValue());
            set.setForceUpdate(true);
            set.setRefLogMessage("from the shared store", false);
            requireUpdated(set.update(), prefix + h.getKey());
        }
    }


    private static void requireUpdated(RefUpdate.Result aResult, String aRef) throws IOException
    {
        switch (aResult)
        {
        case NEW, FORCED, FAST_FORWARD, NO_CHANGE, RENAMED ->
        {
            // the ref is where it should be
        }
        default -> throw new IOException("updating " + aRef + " failed: " + aResult);
        }
    }


    private static EditorException transport(String aWhat, TransportException aCause)
    {
        EditorException e = Errors
                .forgeUnavailable("git " + aWhat + " failed: " + aCause.getMessage());
        e.initCause(aCause);
        return e;
    }


    /**
     * Pushes the current branch to {@code origin}, never forced. Afterwards the branch tracks its
     * remote counterpart and the ledger records the pushed SHA.
     *
     * @throws EditorException
     *             409 {@code DEFAULT_BRANCH}, 409 {@code NON_FAST_FORWARD}, 502 on transport
     *             failure
     */
    public PushOutcome push(@Nullable CredentialsProvider aCredentials) throws IOException
    {
        String branch = currentBranch();
        requireNotDefault(branch);
        ObjectId head = head();
        boolean created = repo.exactRef(remoteRef(branch)) == null;
        String refName = Constants.R_HEADS + branch;
        Iterable<PushResult> results;
        try
        {
            results = git.push().setRemote(ORIGIN).setRefSpecs(new RefSpec(refName + ":" + refName))
                    .setCredentialsProvider(aCredentials).setForce(false)
                    .setTimeout(gitTimeoutSeconds).call();
        }
        catch (TransportException e)
        {
            throw transport("push", e);
        }
        catch (GitAPIException e)
        {
            throw Errors.git("git push failed", e);
        }
        String status = "";
        for (PushResult r : results)
        {
            RemoteRefUpdate u = r.getRemoteUpdate(refName);
            if (u == null)
            {
                continue;
            }
            status = switch (u.getStatus())
            {
            case OK, UP_TO_DATE -> u.getStatus().name();
            case REJECTED_NONFASTFORWARD -> throw Errors.nonFastForward(branch);
            default -> throw Errors.git("push of " + branch + " rejected: " + u.getStatus(),
                    new IllegalStateException(String.valueOf(u.getMessage())));
            };
        }
        if (status.isEmpty())
        {
            throw Errors.git("push of " + branch + " reported no result",
                    new IllegalStateException("no RemoteRefUpdate for " + refName));
        }
        StoredConfig c = repo.getConfig();
        c.setString("branch", branch, "remote", ORIGIN);
        c.setString("branch", branch, "merge", refName);
        c.save();
        recordPushed(branch, head);
        return new PushOutcome(branch, head.name(), status, created);
    }

    // ---- branches ------------------------------------------------------------------------


    /**
     * Creates a branch from the (freshly fetched) remote default branch and checks it out.
     *
     * @param aFetch
     *            as {@link #fetch}
     */
    public void createBranch(String aName, Supplier<StoreState> aFetch) throws IOException
    {
        requireBranchName(aName);
        requireNotDefault(aName);
        requireClean();
        fetch(aFetch);
        if (repo.exactRef(Constants.R_HEADS + aName) != null
                || repo.exactRef(remoteRef(aName)) != null)
        {
            throw Errors.branchExists(aName);
        }
        try
        {
            git.checkout().setCreateBranch(true).setName(aName)
                    .setStartPoint(ORIGIN + "/" + defaultBranch)
                    .setUpstreamMode(SetupUpstreamMode.NOTRACK).call();
        }
        catch (GitAPIException e)
        {
            throw Errors.git("creating branch " + aName + " failed", e);
        }
    }


    /** Checks out a local branch, or a remote branch as a new tracking local one. */
    public void switchBranch(String aName) throws IOException
    {
        requireBranchName(aName);
        requireClean();
        try
        {
            if (repo.exactRef(Constants.R_HEADS + aName) != null)
            {
                git.checkout().setName(aName).call();
            }
            else if (repo.exactRef(remoteRef(aName)) != null)
            {
                git.checkout().setCreateBranch(true).setName(aName)
                        .setStartPoint(ORIGIN + "/" + aName)
                        .setUpstreamMode(SetupUpstreamMode.TRACK).call();
            }
            else
            {
                throw Errors.notFound("branch '" + aName + "'");
            }
        }
        catch (GitAPIException e)
        {
            throw Errors.git("switching to " + aName + " failed", e);
        }
    }


    /** Deletes a local branch that holds nothing unpushed ("delete merged branch", §5.2). */
    public void deleteBranch(String aName) throws IOException
    {
        requireBranchName(aName);
        if (aName.equals(currentBranch()))
        {
            throw Errors.currentBranch(aName);
        }
        if (repo.exactRef(Constants.R_HEADS + aName) == null)
        {
            throw Errors.notFound("branch '" + aName + "'");
        }
        if (unpushed(aName).unpushed())
        {
            throw Errors.unpushed(aName);
        }
        try
        {
            git.branchDelete().setBranchNames(aName).setForce(true).call();
        }
        catch (GitAPIException e)
        {
            throw Errors.git("deleting branch " + aName + " failed", e);
        }
        StoredConfig c = repo.getConfig();
        c.unsetSection(PUSHED_SECTION, aName);
        c.unsetSection("branch", aName);
        c.save();
    }


    /**
     * Fetches and merges {@code origin/<aRemoteBranch>} into the current branch (update from
     * default / from the remote branch). A conflict or failure resets to the pre-merge HEAD — safe
     * only because the tree was clean — and is reported with the paths.
     *
     * @param aFetch
     *            as {@link #fetch}
     */
    public MergeOutcome updateFrom(String aRemoteBranch, Supplier<StoreState> aFetch)
        throws IOException
    {
        requireBranchName(aRemoteBranch);
        String current = currentBranch();
        requireNotDefault(current);
        requireClean();
        fetch(aFetch);
        Ref ref = repo.exactRef(remoteRef(aRemoteBranch));
        if (ref == null)
        {
            throw Errors.notFound("remote branch '" + aRemoteBranch + "'");
        }
        String refLabel = ORIGIN + "/" + aRemoteBranch;
        ObjectId pre = head();
        MergeResult result;
        try
        {
            gitHook.before(OP_MERGE);
            result = git.merge().include(ref).setCommit(true)
                    .setMessage("Merge " + refLabel + " into " + current).call();
        }
        catch (GitAPIException e)
        {
            resetHard(pre);
            throw Errors.git("merging " + refLabel + " failed", e);
        }
        MergeResult.MergeStatus status = result.getMergeStatus();
        if (status.isSuccessful())
        {
            return new MergeOutcome(refLabel, status.name(), head().name());
        }
        List<String> paths = new ArrayList<>();
        if (result.getConflicts() != null)
        {
            paths.addAll(result.getConflicts().keySet());
        }
        if (result.getFailingPaths() != null)
        {
            paths.addAll(result.getFailingPaths().keySet());
        }
        resetHard(pre);
        throw Errors.mergeConflict(refLabel, paths, pre.name());
    }


    private void resetHard(ObjectId aCommit)
    {
        try
        {
            git.reset().setMode(ResetType.HARD).setRef(aCommit.name()).call();
        }
        catch (GitAPIException e)
        {
            throw Errors.git("resetting to " + aCommit.name() + " failed", e);
        }
    }

    // ---- files ---------------------------------------------------------------------------


    /** The git blob id of a content, the {@code blob} of the optimistic-concurrency triple. */
    public static String blobId(byte[] aContent)
    {
        try (ObjectInserter.Formatter f = new ObjectInserter.Formatter())
        {
            return f.idFor(Constants.OBJ_BLOB, aContent).name();
        }
    }


    /** Reads a file under the allow-list; empty when absent. */
    public Optional<byte[]> read(String aCheckedPath) throws IOException
    {
        return source.read(aCheckedPath);
    }


    /**
     * Writes a file under the allow-list (never on the default branch) if the client's {@code blob}
     * is still the file's: null means "I expect no file".
     *
     * @return the new blob id
     * @throws EditorException
     *             409 {@code STALE} on a blob mismatch, 409 {@code DEFAULT_BRANCH}
     */
    public String write(String aCheckedPath, byte[] aContent, @Nullable String aExpectedBlob)
        throws IOException
    {
        String branch = currentBranch();
        requireNotDefault(branch);
        Path target = PathPolicy.resolve(dir, aCheckedPath);
        Optional<byte[]> existing = source.read(aCheckedPath);
        String currentBlob = existing.map(Workspace::blobId).orElse(null);
        if (currentBlob == null ? aExpectedBlob != null : !currentBlob.equals(aExpectedBlob))
        {
            throw Errors.stale("the file '" + aCheckedPath + "'", branch, head().name());
        }
        if (existing.isEmpty() && Files.exists(target, LinkOption.NOFOLLOW_LINKS))
        {
            throw Errors.badPath(aCheckedPath, "exists but is not a regular file");
        }
        Files.createDirectories(target.getParent());
        replace(target, aContent);
        return blobId(aContent);
    }


    /** The temporary sibling {@link #replace} writes before it moves it over the target. */
    static Path tmpOf(Path aTarget)
    {
        return aTarget.resolveSibling(aTarget.getFileName() + ".cumba-editor-tmp");
    }


    /**
     * Writes {@code aContent} to a temporary sibling and moves it atomically over the target; on a
     * failure the temporary file is deleted (lane-2 review L1: beside
     * {@code package-standards.json} it would lie outside every tracked set — never discarded, the
     * tree never clean again).
     */
    static void replace(Path aTarget, byte[] aContent) throws IOException
    {
        Path tmp = tmpOf(aTarget);
        try
        {
            Files.write(tmp, aContent);
            Files.move(tmp, aTarget, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        }
        catch (IOException | RuntimeException e)
        {
            try
            {
                Files.deleteIfExists(tmp);
            }
            catch (IOException suppressed)
            {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    // ---- commits -------------------------------------------------------------------------


    /**
     * Stages every tracked uncommitted change (the allow-list and {@link PathPolicy#TRACKED_FILES})
     * and commits it, hooks off.
     *
     * @throws EditorException
     *             409 {@code DEFAULT_BRANCH}, 409 {@code NOTHING_TO_COMMIT}
     */
    public CommitInfo commit(String aMessage, String aName, String aEmail) throws IOException
    {
        String branch = currentBranch();
        requireNotDefault(branch);
        WorkTreeStatus st = status();
        if (st.allowed().isEmpty())
        {
            throw Errors.nothingToCommit();
        }
        try
        {
            List<String> toAdd = new ArrayList<>();
            List<String> toRemove = new ArrayList<>();
            for (ChangedFile f : st.allowed())
            {
                (f.kind() == ChangedFile.Kind.DELETED ? toRemove : toAdd).add(f.path());
            }
            if (!toAdd.isEmpty())
            {
                var add = git.add();
                toAdd.forEach(add::addFilepattern);
                add.call();
            }
            if (!toRemove.isEmpty())
            {
                var rm = git.rm().setCached(true);
                toRemove.forEach(rm::addFilepattern);
                rm.call();
            }
            RevCommit c = git.commit().setMessage(aMessage).setAuthor(aName, aEmail)
                    .setCommitter(aName, aEmail).setNoVerify(true).setAllowEmpty(false).call();
            return new CommitInfo(c.getName(), c.getShortMessage(), aName);
        }
        catch (EmptyCommitException e)
        {
            EditorException nothing = Errors.nothingToCommit();
            nothing.initCause(e);
            throw nothing;
        }
        catch (GitAPIException e)
        {
            throw Errors.git("git commit failed", e);
        }
    }

    // ---- discard -------------------------------------------------------------------------


    /**
     * Discards the saved, uncommitted tracked changes (the allow-list and
     * {@link PathPolicy#TRACKED_FILES}) — exactly the set {@link #commit} would stage, so discard
     * is commit's inverse (§5.2, the dirty-tree dialog's <i>Discard</i>). A path HEAD holds is
     * restored from HEAD (index and working tree); a path HEAD lacks (a new rule or scenario the
     * editor wrote, staged or not) is unstaged and deleted, and the directories that held only it
     * are removed up to, never including, the allow-list root.
     *
     * <p>
     * What is never touched: commits, refs and other branches (no reset of HEAD); the
     * {@link WorkTreeStatus#ignored() changes outside the allow-list} (never produced through the
     * API, so not the user's work — they keep the tree dirty, as they keep commit from cleaning
     * it); git-ignored files; anything outside the clone.
     * </p>
     *
     * <p>
     * ⚠ The file system is acted on ONLY for paths {@code git status} reported, never for a
     * client-supplied path: the client's list is compared as a set and nothing more. Every path is
     * resolved through {@link PathPolicy#resolve} (containment, no symlink element) BEFORE the
     * first change, so one refused path leaves the whole tree as it was.
     * </p>
     *
     * @param aConfirmedPaths
     *            the files the user confirmed losing; must equal the current set
     * @return the changes discarded (empty when there were none and none were confirmed)
     * @throws EditorException
     *             409 {@code STALE} with the current {@code paths} when the confirmed set is not
     *             the current one, 400 {@code BAD_PATH} on a symlink or an escape
     */
    public List<ChangedFile> discard(Collection<String> aConfirmedPaths) throws IOException
    {
        List<ChangedFile> changes = status().allowed();
        Set<String> current = new TreeSet<>();
        changes.forEach(f -> current.add(f.path()));
        if (!current.equals(new TreeSet<>(aConfirmedPaths)))
        {
            throw Errors.staleChanges(List.copyOf(current), currentBranch(), head().name());
        }
        if (changes.isEmpty())
        {
            return List.of();
        }
        List<String> restore = new ArrayList<>();
        Map<String, Path> delete = new LinkedHashMap<>();
        try (RevWalk walk = new RevWalk(repo))
        {
            RevTree tree = walk.parseCommit(head()).getTree();
            for (ChangedFile f : changes)
            {
                Path target = PathPolicy.resolve(dir, f.path());
                try (TreeWalk tw = TreeWalk.forPath(repo, f.path(), tree))
                {
                    if (tw == null)
                    {
                        delete.put(f.path(), target);
                    }
                    else
                    {
                        restore.add(f.path());
                    }
                }
            }
        }
        try
        {
            if (!restore.isEmpty())
            {
                var checkout = git.checkout().setStartPoint(Constants.HEAD);
                restore.forEach(checkout::addPath);
                checkout.call();
            }
            if (!delete.isEmpty())
            {
                var reset = git.reset().setRef(Constants.HEAD);
                delete.keySet().forEach(reset::addPath);
                reset.call();
            }
        }
        catch (GitAPIException e)
        {
            throw Errors.git("discarding the uncommitted changes failed", e);
        }
        Path root = dir.toRealPath();
        for (Map.Entry<String, Path> e : delete.entrySet())
        {
            Files.deleteIfExists(e.getValue());
            pruneEmptyParents(root, e.getKey());
        }
        return changes;
    }


    /**
     * Removes the directories a deleted file leaves empty, walking up while the directory lies
     * strictly inside an allow-list root (a root itself and everything above it stay).
     */
    private static void pruneEmptyParents(Path aRoot, String aPath) throws IOException
    {
        int slash = aPath.lastIndexOf('/');
        String rel = slash < 0 ? "" : aPath.substring(0, slash);
        while (!rel.isEmpty() && PathPolicy.isAllowed(rel) && !PathPolicy.ROOTS.contains(rel))
        {
            Path d = aRoot.resolve(rel);
            if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS) || !isEmptyDirectory(d))
            {
                return;
            }
            Files.delete(d);
            slash = rel.lastIndexOf('/');
            rel = slash < 0 ? "" : rel.substring(0, slash);
        }
    }


    private static boolean isEmptyDirectory(Path aDir) throws IOException
    {
        try (var entries = Files.list(aDir))
        {
            return entries.findAny().isEmpty();
        }
    }


    @Override
    public void close()
    {
        git.close();
    }
}
