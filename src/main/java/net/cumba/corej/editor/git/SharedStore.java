package net.cumba.corej.editor.git;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The one object store of this instance (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.1): a
 * BARE repository {@code <workspace-root>/.store.git} holding every branch and tag of the bound
 * repository, fetched once for everybody. Readers read commit trees out of it ({@link RefTrees});
 * nobody gets a clone of their own for reading.
 *
 * <h2>Append-only — the invariant other repositories depend on</h2>
 *
 * <p>
 * Nothing is ever removed from the store's object database. A fetch that prunes a deleted or
 * force-pushed branch drops the NAME; the objects stay. Two things rely on that: a reader that
 * resolved a commit keeps reading it whatever happens to its ref, and an editor's workspace that
 * borrows the store's objects (alternates) never loses one. ⛔ So the store must never be garbage
 * collected or repacked — and JGit collects on its own: every fetch ends in
 * {@code Repository.autoGC} while {@code fetch.autogc} is true (its default), which repacks what
 * the refs still reach and deletes the old packs once there are more than {@code gc.autopacklimit}
 * of them (default 50) or more than {@code gc.auto} loose objects. The store's configuration
 * therefore sets {@code fetch.autogc = false}, {@code gc.autopacklimit = 0} and
 * {@code gc.auto = 0}, re-asserted at every open; each alone stops every automatic collection
 * ({@code SharedStoreTest} proves each layer, and that JGit's defaults do destroy a borrowing
 * workspace). The prune-expiry keys are deliberately NOT set to {@code never}: JGit overflows on
 * that value in an explicit collection, and with no collection running they protect nothing. ⛔
 * {@code .store.git} is not a cache: deleting it corrupts every workspace that exists.
 * </p>
 *
 * <p>
 * The store's own object database holds only what its own fetch wrote, that is, only objects that
 * were on the forge. Nothing else writes to it.
 * </p>
 *
 * <h2>Refresh: one fetch at a time, joined</h2>
 *
 * <p>
 * {@link #refresh} is single-flight. One fetch runs at a time; a trigger that arrives while one
 * runs waits for it — at most {@code editor.limits.workspace-lock-wait}, then
 * {@code 503 WORKSPACE_BUSY} — and is answered from its result instead of fetching again. When the
 * fetch it waited for failed, the waiter fetches once itself, with its own credentials (the other
 * user's token may be the reason). A trigger whose freshness bound the current state already meets
 * fetches nothing. {@link #refreshNow} is the one caller that may not join: a push must be followed
 * by a fetch that STARTED after it.
 * </p>
 *
 * <p>
 * A fetch uses the credentials of the session that triggered it, for that one fetch: no token is
 * written to the store's configuration, a URL or any file. After a fetch the refs are published as
 * an immutable {@link StoreState} through a {@code volatile} field; a failed fetch keeps the
 * previous state.
 * </p>
 */
@Component
public final class SharedStore
{

    /** The store's directory under the workspace root. */
    public static final String DIR = ".store.git";

    static final String FETCH_SECTION = "fetch";

    static final String GC_SECTION = "gc";

    static final String AUTOGC_KEY = "autogc";

    static final String AUTOPACKLIMIT_KEY = "autopacklimit";

    static final String AUTO_KEY = "auto";

    private static final System.Logger LOG = System.getLogger(SharedStore.class.getName());

    private static final List<String> REFSPECS = List.of(
            "+" + Constants.R_HEADS + "*:" + Constants.R_HEADS + "*",
            "+" + Constants.R_TAGS + "*:" + Constants.R_TAGS + "*");

    /**
     * Called under the fetch lock, right before the transport (visible for tests): a test parks a
     * fetch on a latch, counts the fetches, records whose credentials each one carried, or throws
     * to stand in for a forge that refuses them. Production uses {@link SharedStore#NO_HOOK}.
     */
    @FunctionalInterface
    interface FetchHook
    {

        void before(@Nullable CredentialsProvider aCredentials) throws GitAPIException;
    }

    /** The production {@link FetchHook}: does nothing. */
    static final FetchHook NO_HOOK = aCredentials ->
    {
    };

    /**
     * What the store costs on disk.
     *
     * @param bytes
     *            the size of everything under {@code .store.git}
     * @param packs
     *            its pack files: one per non-empty fetch, none ever removed
     */
    public record Report(long bytes, int packs)
    {
    }

    private final Path dir;

    private final String repositoryUrl;

    private final Path hooksDir;

    private final int gitTimeoutSeconds;

    private final Duration lockWait;

    private final InstantSource clock;

    private final FetchHook hook;

    /** Held by the one running fetch; fair, so the longest waiter is the one that retries. */
    private final ReentrantLock fetchLock = new ReentrantLock(true);

    /** Counts the successful fetches: how a waiter learns that the fetch it waited for worked. */
    private final AtomicLong successes = new AtomicLong();

    /** Told once, after the first successful fetch of this process; guarded by itself. */
    private final List<Runnable> firstFetchListeners = new ArrayList<>();

    /** Whether the first successful fetch happened; guarded by {@link #firstFetchListeners}. */
    private boolean firstFetchDone;

    /** Guards the one opening of the repository. */
    private final Object openMonitor = new Object();

    /** Opened once, under the open monitor; closed only at shutdown, never replaced. */
    private volatile @Nullable Git git;

    private volatile @Nullable StoreState state;

    /**
     * The store of the configured repository under {@code editor.workspace-root}. Touches neither
     * the disk nor the network: the directory is created by the first fetch.
     *
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    @Autowired
    public SharedStore(EditorProperties aProperties)
    {
        this(aProperties.workspaceRootPath().resolve(DIR), aProperties.coordinates().url(),
                WorkspaceService.hooksDirOf(aProperties),
                WorkspaceService.timeoutSeconds(aProperties),
                aProperties.getLimits().getWorkspaceLockWait(), InstantSource.system(), NO_HOOK);
    }


    SharedStore(Path aDir, String aRepositoryUrl, Path aHooksDir, int aGitTimeoutSeconds,
            Duration aLockWait, InstantSource aClock, FetchHook aHook)
    {
        dir = aDir;
        repositoryUrl = aRepositoryUrl;
        hooksDir = aHooksDir;
        gitTimeoutSeconds = aGitTimeoutSeconds;
        lockWait = aLockWait;
        clock = aClock;
        hook = aHook;
    }


    /** The store's directory, {@code <workspace-root>/.store.git}. */
    public Path directory()
    {
        return dir;
    }


    /**
     * What the last successful fetch of this process published; empty before the first one. A
     * request reads this ONCE and resolves everything it needs from the object it got.
     */
    public Optional<StoreState> state()
    {
        return Optional.ofNullable(state);
    }


    /**
     * The store's repository, for reading commit trees and for asking whether an object was on the
     * forge. It is the caller's to read, never to close, and never to write.
     *
     * @throws IllegalStateException
     *             before the first fetch opened the store
     */
    @SuppressWarnings("PMD.CloseResource") // the Git handle is owned by this bean, closed in
                                           // close()
    public Repository repository()
    {
        Git g = git;
        if (g == null)
        {
            throw new IllegalStateException("the shared store was not fetched yet");
        }
        return g.getRepository();
    }


    /**
     * The store's state, at most {@code aMaxAge} old: answered from the current state when the last
     * successful fetch completed within that time, else from a fetch — this trigger's own, or the
     * one it found running and waited for.
     *
     * @param aCredentials
     *            the triggering session's token, used for this fetch only; null for a repository
     *            that is fetched without credentials
     * @param aMaxAge
     *            how old the last successful fetch may be; zero always asks the forge
     * @return the state after the fetch, or the current one when it is fresh enough
     * @throws EditorException
     *             502 {@code FORGE_UNAVAILABLE} when the fetch fails (the previous state stays);
     *             503 {@code WORKSPACE_BUSY} when a running fetch did not end within
     *             {@code editor.limits.workspace-lock-wait}
     */
    public StoreState refresh(@Nullable CredentialsProvider aCredentials, Duration aMaxAge)
    {
        StoreState current = state;
        if (current != null && clock.instant().isBefore(current.fetchedAt().plus(aMaxAge)))
        {
            return current;
        }
        // read BEFORE queueing: a success counted after this point belongs to a fetch that was
        // running, or started, while this trigger waited — the one it joins
        long seen = successes.get();
        lockFetch();
        try
        {
            StoreState joined = state;
            if (joined != null && successes.get() != seen)
            {
                return joined;
            }
            // nothing succeeded meanwhile: no fetch was running, or the one that was failed —
            // either way this trigger fetches, with its own credentials
            return fetchLocked(aCredentials);
        }
        finally
        {
            fetchLock.unlock();
        }
    }


    /**
     * Fetches now, never joining: the fetch STARTS after this call, so it sees whatever the caller
     * just did to the forge (a push). It still waits its turn behind a running fetch.
     *
     * @param aCredentials
     *            the triggering session's token, used for this fetch only
     * @return the state after the fetch
     * @throws EditorException
     *             502 {@code FORGE_UNAVAILABLE}, 503 {@code WORKSPACE_BUSY}, as {@link #refresh}
     */
    public StoreState refreshNow(@Nullable CredentialsProvider aCredentials)
    {
        lockFetch();
        try
        {
            return fetchLocked(aCredentials);
        }
        finally
        {
            fetchLock.unlock();
        }
    }


    private void lockFetch()
    {
        boolean locked;
        try
        {
            locked = fetchLock.tryLock(lockWait.toMillis(), TimeUnit.MILLISECONDS);
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            locked = false;
        }
        if (!locked)
        {
            throw Errors.storeBusy();
        }
    }


    /**
     * The store's repository when the store exists on disk, opened WITHOUT a fetch when this
     * process has not fetched yet (after a restart the retention sweep judges workspaces before
     * anybody logged in); empty while no fetch ever created the store. For asking whether an object
     * was on the forge: the store's own object database holds nothing else. The caller's to read,
     * never to close, never to write.
     *
     * @throws IOException
     *             when the store on disk cannot be opened
     */
    @SuppressWarnings("PMD.CloseResource") // the Git handle is owned by this bean, closed in
                                           // close()
    public Optional<Repository> existing() throws IOException
    {
        Git g = git;
        if (g == null)
        {
            if (!Files.isDirectory(dir.resolve("objects")))
            {
                return Optional.empty();
            }
            try
            {
                g = openOrInit();
            }
            catch (GitAPIException e)
            {
                throw new IOException("opening the shared store failed: " + e.getMessage(), e);
            }
        }
        return Optional.of(g.getRepository());
    }


    /** How many triggers wait for the running fetch (visible for tests). */
    int waiting()
    {
        return fetchLock.getQueueLength();
    }


    @SuppressWarnings("PMD.CloseResource") // the Git handle is owned by this bean, closed in
                                           // close()
    private StoreState fetchLocked(@Nullable CredentialsProvider aCredentials)
    {
        try
        {
            Git g = openOrInit();
            hook.before(aCredentials);
            g.fetch().setRemote(Workspace.ORIGIN).setCredentialsProvider(aCredentials)
                    .setRemoveDeletedRefs(true).setTimeout(gitTimeoutSeconds).call();
            StoreState next = read(g.getRepository());
            state = next;
            successes.incrementAndGet();
            firstFetched();
            return next;
        }
        catch (GitAPIException | JGitInternalException e)
        {
            EditorException ex = Errors.forgeUnavailable("git fetch failed: " + e.getMessage());
            ex.initCause(e);
            throw ex;
        }
        catch (IOException e)
        {
            throw Errors.git("the shared store could not be read or written", e);
        }
    }


    /**
     * Registers {@code aListener} to be told ONCE that this process fetched successfully — from
     * then on the store holds what the forge has. When that fetch already happened (anonymous mode
     * fetches at start-up, before the other beans are built) the listener is told AT ONCE, on the
     * registering thread; else on the fetching thread, under the fetch lock. Either way it must
     * return at once (hand the work to another thread) and must not fetch. A failure of it is
     * logged and never fails the fetch.
     */
    public void onFirstFetch(Runnable aListener)
    {
        synchronized (firstFetchListeners)
        {
            if (!firstFetchDone)
            {
                firstFetchListeners.add(aListener);
                return;
            }
        }
        tell(aListener);
    }


    /** After every successful fetch: the first one tells the listeners, the later ones nobody. */
    private void firstFetched()
    {
        List<Runnable> listeners;
        synchronized (firstFetchListeners)
        {
            if (firstFetchDone)
            {
                return;
            }
            firstFetchDone = true;
            listeners = List.copyOf(firstFetchListeners);
            firstFetchListeners.clear();
        }
        listeners.forEach(SharedStore::tell);
    }


    private static void tell(Runnable aListener)
    {
        try
        {
            aListener.run();
        }
        catch (RuntimeException e)
        {
            LOG.log(System.Logger.Level.WARNING,
                    "a listener of the shared store's first fetch failed", e);
        }
    }


    /** The refs as they are now, as the next state: a new {@code seq} only when a ref changed. */
    private StoreState read(Repository aRepository) throws IOException
    {
        Map<String, ObjectId> heads = new HashMap<>();
        for (Ref r : aRepository.getRefDatabase().getRefsByPrefix(Constants.R_HEADS))
        {
            ObjectId id = r.getObjectId();
            if (id != null)
            {
                heads.put(r.getName().substring(Constants.R_HEADS.length()), id.copy());
            }
        }
        Map<String, ObjectId> tags = new HashMap<>();
        try (RevWalk walk = new RevWalk(aRepository))
        {
            for (Ref r : aRepository.getRefDatabase().getRefsByPrefix(Constants.R_TAGS))
            {
                ObjectId commit = peeledCommit(walk, r.getObjectId());
                if (commit != null)
                {
                    tags.put(r.getName().substring(Constants.R_TAGS.length()), commit);
                }
            }
        }
        StoreState previous = state;
        Instant now = clock.instant();
        if (previous != null && previous.sameRefs(heads, tags))
        {
            return previous.refreshedAt(now);
        }
        return new StoreState(heads, tags, previous == null ? 1 : previous.seq() + 1, now);
    }


    /** The commit a tag's object peels to; null for a tag of a tree or a blob. */
    private static @Nullable ObjectId peeledCommit(RevWalk aWalk, @Nullable ObjectId aTagTarget)
        throws IOException
    {
        if (aTagTarget == null)
        {
            return null;
        }
        try
        {
            RevObject peeled = aWalk.peel(aWalk.parseAny(aTagTarget));
            return peeled instanceof RevCommit ? peeled.copy() : null;
        }
        catch (MissingObjectException | IncorrectObjectTypeException e)
        {
            return null;
        }
    }


    @SuppressWarnings("PMD.CloseResource") // stored in the field, closed in close()
    private Git openOrInit() throws IOException, GitAPIException
    {
        // a fetch (under the fetch lock) and existing() (under none) may both open it: once
        synchronized (openMonitor)
        {
            Git g = git;
            if (g != null)
            {
                return g;
            }
            if (Files.isDirectory(dir.resolve("objects")))
            {
                g = Git.open(dir.toFile());
            }
            else
            {
                Files.createDirectories(dir);
                g = Git.init().setBare(true).setDirectory(dir.toFile()).call();
            }
            try
            {
                configure(g.getRepository().getConfig());
            }
            catch (IOException | RuntimeException e)
            {
                g.close();
                throw e;
            }
            git = g;
            return g;
        }
    }


    /**
     * The store's configuration, written at creation and re-asserted at every open: where it
     * fetches from, hooks off, and the belt that keeps it append-only (class comment).
     */
    private void configure(StoredConfig aConfig) throws IOException
    {
        Workspace.harden(aConfig, hooksDir);
        aConfig.setString("remote", Workspace.ORIGIN, "url", repositoryUrl);
        aConfig.setStringList("remote", Workspace.ORIGIN, "fetch", REFSPECS);
        aConfig.setBoolean(FETCH_SECTION, null, AUTOGC_KEY, false);
        aConfig.setInt(GC_SECTION, null, AUTOPACKLIMIT_KEY, 0);
        aConfig.setInt(GC_SECTION, null, AUTO_KEY, 0);
        aConfig.save();
    }


    /** The store's size and its pack count; zeros before the first fetch created it. */
    public Report report() throws IOException
    {
        int packs = 0;
        Path packDir = dir.resolve("objects").resolve("pack");
        if (Files.isDirectory(packDir))
        {
            try (Stream<Path> files = Files.list(packDir))
            {
                packs = (int) files.filter(p -> p.getFileName().toString().endsWith(".pack"))
                        .count();
            }
        }
        return new Report(WorkspaceRetention.size(dir), packs);
    }


    /** Closes the store's repository, at shutdown; the directory stays. */
    @PreDestroy
    @SuppressWarnings("PMD.CloseResource") // this IS the close
    public void close()
    {
        fetchLock.lock();
        try
        {
            Git g = git;
            if (g != null)
            {
                g.close();
                git = null;
            }
            state = null;
        }
        finally
        {
            fetchLock.unlock();
        }
    }
}
