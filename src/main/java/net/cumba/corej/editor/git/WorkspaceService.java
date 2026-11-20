package net.cumba.corej.editor.git;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.session.ActiveSessions;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * The editors' workspaces under {@code editor.workspace-root}: one directory per forge user id
 * (§5.1.5, review M1 — never the login), built on the {@link SharedStore} and opened on first use.
 * A workspace exists only for a user who WRITES (PLAN-bugfix-rule-editor-no-storage-for-readonly
 * 3.4): it is made by the first write of an edit session, never by a login and never by a read. The
 * empty, server-owned directory every workspace's {@code core.hooksPath} points at is
 * {@code editor.workspace.hooks-dir}, by default {@code .hooks-disabled/} under the root (§5.8.3);
 * a container image points it at a root-owned, read-only directory (security review L4).
 *
 * <h2>Published, or not there</h2>
 *
 * <p>
 * A workspace is built in a staging directory beside its final one
 * ({@code <root>/.creating-<id>-<uuid>}) and RENAMED into {@code <root>/<id>} only when it is
 * complete: "the workspace exists" means the rename happened. A request never sees half of one, and
 * a crash leaves only staging debris, removed at the next start.
 * </p>
 *
 * <h2>The cap</h2>
 *
 * <p>
 * {@code editor.workspace.max-count} (default 50) and {@code editor.workspace.max-bytes} (0: off)
 * bound what the authors cost; both are read ONCE, when the service starts. One creation runs at a
 * time: the cap check, an eviction and the creation happen under one permit, so two creations
 * cannot both take the last slot. At the cap the least recently used workspace that is
 * <b>evictable</b> goes first — clean, every branch was on the forge ({@link Workspace#unpushed}),
 * not in use right now, idle for {@code editor.workspace.evict-idle}, and its user away (no live
 * session) — leaving a {@link EvictionTombstones tombstone}; with none evictable the creation is
 * refused before anything is written ({@code 503 WORKSPACE_CAPACITY}). The byte budget counts the
 * workspaces only: the shared store and the run scratch trees are outside it. A workspace that
 * cannot be opened or read is never evicted and never stops an eviction (it is logged).
 * </p>
 */
@Service
public final class WorkspaceService
{

    static final String HOOKS_DIR = ".hooks-disabled";

    /** The name prefix of a workspace under construction, beside the final directories. */
    static final String STAGING_PREFIX = ".creating-";

    /** Why an evicted workspace went, in words for its user. */
    static final String EVICTED_REASON = "removed to make room for another author's workspace";

    private static final System.Logger LOG = System.getLogger(WorkspaceService.class.getName());

    /**
     * Called with the staging directory when a workspace is complete, right before it is renamed
     * into place (visible for tests): a test parks a creation there. Production does nothing.
     */
    @FunctionalInterface
    interface CreationHook
    {

        void built(Path aStaging) throws IOException;
    }

    private final Path root;

    private final Path hooksDir;

    private final String repositoryUrl;

    private final int gitTimeoutSeconds;

    private final SharedStore store;

    private final ActiveSessions sessions;

    private final EvictionTombstones tombstones;

    private final InstantSource clock;

    private final int maxCount;

    private final long maxBytes;

    private final Duration evictIdle;

    private final Duration lockWait;

    private final CreationHook creationHook;

    private final Map<Long, Workspace> open = new ConcurrentHashMap<>();

    /** Per user: held while that user's workspace is opened from disk, renamed in, or deleted. */
    private final Map<Long, ReentrantLock> userLocks = new ConcurrentHashMap<>();

    /** The one permit of cap check + eviction + creation. */
    private final Semaphore creation = new Semaphore(1, true);

    /**
     * Workspaces found holding work, by the last-use time they had then: one is not looked at again
     * for eviction (a full status of the tree) until it was used again.
     */
    private final Map<Long, Instant> heldWork = new ConcurrentHashMap<>();

    /** The byte budget's figures: each workspace's size as last measured. */
    private final Map<Long, Long> sizes = new ConcurrentHashMap<>();

    /**
     * Serves workspaces under {@code editor.workspace-root}, built on the shared store, with the
     * configured hooks directory, git timeout and cap. The hooks directory is created when missing;
     * staging debris of a crashed creation is removed.
     *
     * @throws IOException
     *             when the hooks directory cannot be created or listed, or is not empty
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    @Autowired
    public WorkspaceService(EditorProperties aProperties, SharedStore aStore,
            ActiveSessions aSessions, EvictionTombstones aTombstones, InstantSource aClock)
        throws IOException
    {
        this(aProperties, aStore, aSessions, aTombstones, aClock, aStaging ->
        {
        });
    }


    /**
     * The service with a shared store, session count and tombstones of its own, for a caller that
     * wires nothing else (a run needs only the {@link #root() root}).
     *
     * @throws IOException
     *             when the hooks directory cannot be created or listed, or is not empty
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    public WorkspaceService(EditorProperties aProperties) throws IOException
    {
        this(aProperties, new SharedStore(aProperties), new ActiveSessions(),
                new EvictionTombstones(aProperties), InstantSource.system());
    }


    WorkspaceService(EditorProperties aProperties, SharedStore aStore, ActiveSessions aSessions,
            EvictionTombstones aTombstones, InstantSource aClock, CreationHook aCreationHook)
        throws IOException
    {
        root = aProperties.workspaceRootPath();
        repositoryUrl = aProperties.coordinates().url();
        hooksDir = hooksDirOf(aProperties);
        gitTimeoutSeconds = timeoutSeconds(aProperties);
        store = aStore;
        sessions = aSessions;
        tombstones = aTombstones;
        clock = aClock;
        // read once: a later change of the properties object changes nothing (RO-Q3)
        maxCount = aProperties.getWorkspace().getMaxCount();
        maxBytes = aProperties.getWorkspace().getMaxBytes();
        evictIdle = aProperties.getWorkspace().getEvictIdle();
        lockWait = aProperties.getLimits().getWorkspaceLockWait();
        creationHook = aCreationHook;
        if (!Files.isDirectory(hooksDir))
        {
            Files.createDirectories(hooksDir);
        }
        try (Stream<Path> stale = Files.list(hooksDir))
        {
            if (stale.findAny().isPresent())
            {
                throw new IOException(hooksDir + " must stay EMPTY: it is every workspace's "
                        + "core.hooksPath, so anything in it would run as the server");
            }
        }
        removeStagingDebris();
    }


    static Path hooksDirOf(EditorProperties aProperties)
    {
        String configured = aProperties.getWorkspace().getHooksDir();
        return configured == null || configured.isBlank()
                ? aProperties.workspaceRootPath().resolve(HOOKS_DIR)
                : Path.of(configured.strip()).toAbsolutePath().normalize();
    }


    /** The configured git timeout in JGit's unit (whole seconds, at least one). */
    static int timeoutSeconds(EditorProperties aProperties)
    {
        long seconds = aProperties.getWorkspace().getGitTimeout().toSeconds();
        return (int) Math.clamp(seconds, 1L, Integer.MAX_VALUE);
    }


    /** What a creation that died half-way left behind: never a workspace, so it goes. */
    private void removeStagingDebris() throws IOException
    {
        if (!Files.isDirectory(root))
        {
            return;
        }
        List<Path> debris;
        try (Stream<Path> dirs = Files.list(root))
        {
            debris = dirs.filter(d -> d.getFileName().toString().startsWith(STAGING_PREFIX))
                    .toList();
        }
        for (Path d : debris)
        {
            LOG.log(System.Logger.Level.INFO, "removing the unfinished workspace {0}", d);
            deleteTree(d);
        }
    }


    public Path root()
    {
        return root;
    }


    Path hooksDir()
    {
        return hooksDir;
    }


    /** The workspace directory for a forge user id. */
    public Path directoryFor(long aUserId)
    {
        return root.resolve(Long.toString(aUserId));
    }


    /**
     * Whether the user has a workspace: one is open, or its directory is on disk — complete, since
     * a workspace under construction is not there yet. Takes no lock.
     */
    public boolean published(long aUserId)
    {
        return open.containsKey(aUserId) || Workspace.exists(directoryFor(aUserId));
    }


    /**
     * The user's workspace when it is published, opened from disk when this process has not yet;
     * null when the user has none. Never creates one. Nothing is written to the workspace here —
     * the commit identity and the last-use marker are {@link Workspace#markUsedBy written under its
     * lock} by the caller.
     *
     * @throws EditorException
     *             503 {@code WORKSPACE_BUSY} when the workspace is being opened, published or
     *             deleted for longer than {@code editor.limits.workspace-lock-wait}; 500 when it
     *             cannot be opened
     */
    @SuppressWarnings("PMD.CloseResource") // kept open in the map, closed by closeAll / delete
    public @Nullable Workspace find(long aUserId)
    {
        Workspace ws = open.get(aUserId);
        if (ws != null || !Workspace.exists(directoryFor(aUserId)))
        {
            return ws;
        }
        ReentrantLock userLock = userLock(aUserId);
        lock(userLock);
        try
        {
            ws = open.get(aUserId);
            if (ws == null && Workspace.exists(directoryFor(aUserId)))
            {
                ws = Workspace.open(directoryFor(aUserId), store, hooksDir, gitTimeoutSeconds);
                open.put(aUserId, ws);
            }
            return ws;
        }
        catch (IOException e)
        {
            throw Errors.git("opening the workspace failed", e);
        }
        finally
        {
            userLock.unlock();
        }
    }


    /**
     * The user's workspace: the published one, else a NEW one on {@code aStartBranch} at the commit
     * {@code aState} holds for it — under the cap (class comment). The caller has passed every
     * refusal that needs no workspace before it asks for one.
     *
     * @param aDefaultBranch
     *            the repository's default branch, which the workspace keeps read-only
     * @param aStartBranch
     *            the branch the session looks at
     * @param aState
     *            the store's state the session may read
     * @throws EditorException
     *             503 {@code WORKSPACE_CAPACITY} when the cap is reached and no workspace can be
     *             evicted (nothing was written); 503 {@code WORKSPACE_BUSY} when another creation
     *             holds the permit longer than {@code editor.limits.workspace-lock-wait}; 502 when
     *             the workspace cannot be built
     */
    public Workspace obtain(long aUserId, String aDefaultBranch, String aStartBranch,
            StoreState aState)
    {
        Workspace published = find(aUserId);
        if (published != null)
        {
            return published;
        }
        acquireCreation();
        try
        {
            // another request of this user may have created it while this one waited
            Workspace meanwhile = find(aUserId);
            if (meanwhile != null)
            {
                return meanwhile;
            }
            makeRoom();
            return create(aUserId, aDefaultBranch, aStartBranch, aState);
        }
        catch (IOException e)
        {
            EditorException ex = Errors
                    .forgeUnavailable("preparing the workspace failed: " + e.getMessage());
            ex.initCause(e);
            throw ex;
        }
        finally
        {
            creation.release();
        }
    }


    /**
     * {@link #obtain} on a state fetched now with {@code aCredentials}: the published workspace,
     * else a new one on {@code aBranch}, taken as the default branch too. For callers outside a
     * session (tests, tools); a session's request goes through the gate, which passes the state the
     * session may read.
     *
     * @throws EditorException
     *             as {@link #obtain}; 502 when the fetch fails
     */
    public Workspace workspace(long aUserId, String aBranch,
            @Nullable CredentialsProvider aCredentials)
    {
        Workspace ws = find(aUserId);
        return ws != null ? ws
                : obtain(aUserId, aBranch, aBranch, store.refresh(aCredentials, Duration.ZERO));
    }


    private void acquireCreation()
    {
        boolean acquired;
        try
        {
            acquired = creation.tryAcquire(lockWait.toMillis(), TimeUnit.MILLISECONDS);
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired)
        {
            throw Errors.workspaceBusy("a workspace is being prepared — yours for another request, "
                    + "or another author's — try again shortly");
        }
    }


    private void lock(ReentrantLock aLock)
    {
        boolean locked;
        try
        {
            locked = aLock.tryLock(lockWait.toMillis(), TimeUnit.MILLISECONDS);
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            locked = false;
        }
        if (!locked)
        {
            throw Errors
                    .workspaceBusy("the workspace is being opened or removed — try again shortly");
        }
    }


    /** How many creations wait for the permit (visible for tests). */
    int waitingCreations()
    {
        return creation.getQueueLength();
    }


    private ReentrantLock userLock(long aUserId)
    {
        return userLocks.computeIfAbsent(aUserId, id -> new ReentrantLock());
    }


    /**
     * Under the creation permit: evicts until one more workspace fits the cap, or refuses.
     *
     * @throws EditorException
     *             503 {@code WORKSPACE_CAPACITY}
     */
    private void makeRoom() throws IOException
    {
        while (atCap())
        {
            if (!evictOne())
            {
                throw Errors.workspaceCapacity(maxCount, maxBytes);
            }
        }
    }


    private boolean atCap() throws IOException
    {
        return (maxCount > 0 && userIdsOnDisk().size() >= maxCount)
                || (maxBytes > 0 && bytesInUse() >= maxBytes);
    }


    /**
     * The workspaces' bytes: each workspace's last measured size — at its creation, or by the
     * retention sweep since — and a measurement now for one that has none yet.
     */
    private long bytesInUse() throws IOException
    {
        long total = 0;
        for (long id : userIdsOnDisk())
        {
            Long known = sizes.get(id);
            if (known == null)
            {
                known = WorkspaceRetention.size(directoryFor(id));
                sizes.put(id, known);
            }
            total += known;
        }
        return total;
    }


    /**
     * The retention sweep's measurement of ONE workspace it kept: the byte budget follows it. Per
     * workspace, so a sweep's figures never overwrite a workspace created while it ran.
     */
    void measured(long aUserId, long aBytes)
    {
        if (maxBytes > 0 && published(aUserId))
        {
            sizes.put(aUserId, aBytes);
        }
    }


    /** Evicts the least recently used evictable workspace; false when there is none. */
    private boolean evictOne() throws IOException
    {
        record Candidate(long id, Instant lastUsed)
        {
        }
        List<Candidate> candidates = new ArrayList<>();
        for (long id : userIdsOnDisk())
        {
            candidates.add(new Candidate(id, Workspace.lastUsed(directoryFor(id))));
        }
        candidates.sort(Comparator.comparing(Candidate::lastUsed));
        Instant now = clock.instant();
        for (Candidate c : candidates)
        {
            boolean idle = !c.lastUsed().plus(evictIdle).isAfter(now);
            if (idle && sessions.away(c.id()) && !c.lastUsed().equals(heldWork.get(c.id()))
                    && evictedQuietly(c.id(), c.lastUsed(), now))
            {
                return true;
            }
        }
        return false;
    }


    /**
     * {@link #evict}, for one candidate among several: a workspace that cannot be opened or read
     * stays (logged) and the next candidate is tried — it must not stop every author's first save.
     */
    private boolean evictedQuietly(long aUserId, Instant aLastUsed, Instant aNow)
    {
        try
        {
            return evict(aUserId, aLastUsed, aNow);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.log(System.Logger.Level.WARNING, "workspace of user " + aUserId
                    + " cannot be evicted: it could not be opened or read", e);
            return false;
        }
    }


    /** Checks and deletes under one hold of the workspace's lock; false when it must stay. */
    @SuppressWarnings("PMD.CloseResource") // owned by this service
    private boolean evict(long aUserId, Instant aLastUsed, Instant aNow) throws IOException
    {
        Workspace ws = openQuietly(aUserId);
        if (!ws.lock().tryLock())
        {
            return false; // a request holds it: in use
        }
        try
        {
            if (ws.isRetired() || !sessions.away(aUserId))
            {
                return false;
            }
            if (ws.holdsWork())
            {
                heldWork.put(aUserId, aLastUsed);
                return false;
            }
            // the marker first: sessions are not persisted, this is what tells the user
            tombstones.record(aUserId, new EvictionTombstones.Tombstone(ws.currentBranch(),
                    ws.head().name(), aNow, EVICTED_REASON, List.of(), 0));
            LOG.log(System.Logger.Level.INFO,
                    "workspace of user {0} (clean, everything in it was on the forge, idle, its "
                            + "user away) {1}",
                    aUserId, EVICTED_REASON);
            delete(aUserId);
            return true;
        }
        finally
        {
            ws.lock().unlock();
        }
    }


    /** Under the creation permit: builds in staging, renames into place, opens and publishes. */
    private Workspace create(long aUserId, String aDefaultBranch, String aStartBranch,
            StoreState aState)
        throws IOException
    {
        Path dir = directoryFor(aUserId);
        // a SIBLING of the final directory: the relative alternates path is the same in both
        Path staging = root.resolve(STAGING_PREFIX + aUserId + "-" + UUID.randomUUID());
        Files.createDirectories(root);
        try
        {
            Workspace.create(staging, repositoryUrl, aDefaultBranch, aStartBranch, store, aState,
                    hooksDir, gitTimeoutSeconds).close();
            creationHook.built(staging);
        }
        catch (IOException | RuntimeException e)
        {
            deleteTree(staging);
            throw e;
        }
        ReentrantLock userLock = userLock(aUserId);
        lock(userLock);
        try
        {
            if (Files.exists(dir) && !Workspace.exists(dir))
            {
                // a directory of that name that is no workspace (a failed delete's remains, an
                // operator's mkdir): it holds nothing of the user's, and the rename needs its place
                LOG.log(System.Logger.Level.WARNING,
                        "{0} exists but is not a workspace: removed to publish the new one", dir);
                deleteTree(dir);
            }
            Files.move(staging, dir, StandardCopyOption.ATOMIC_MOVE);
            Workspace ws = Workspace.open(dir, store, hooksDir, gitTimeoutSeconds);
            open.put(aUserId, ws);
            heldWork.remove(aUserId);
            tombstones.dismiss(aUserId);
            if (maxBytes > 0)
            {
                sizes.put(aUserId, WorkspaceRetention.size(dir));
            }
            return ws;
        }
        catch (IOException | RuntimeException e)
        {
            deleteTree(staging);
            throw e;
        }
        finally
        {
            userLock.unlock();
        }
    }


    /** The open workspace of a user, if any (no opening from disk, no touch). */
    public @Nullable Workspace peek(long aUserId)
    {
        return open.get(aUserId);
    }


    /**
     * Every workspace on disk, by user id: a directory named by a number that holds a repository. A
     * numbered directory WITHOUT one is no workspace — it counts for no cap, and no sweep, eviction
     * or migration looks at it.
     */
    public List<Long> userIdsOnDisk() throws IOException
    {
        List<Long> ids = new ArrayList<>();
        if (!Files.isDirectory(root))
        {
            return ids;
        }
        try (Stream<Path> dirs = Files.list(root))
        {
            for (Path d : dirs.toList())
            {
                String name = d.getFileName().toString();
                if (name.chars().allMatch(Character::isDigit) && Workspace.exists(d))
                {
                    ids.add(Long.parseLong(name));
                }
            }
        }
        return ids;
    }


    /**
     * Opens a workspace from disk without marking it used (the retention sweep's and the eviction's
     * read).
     */
    @SuppressWarnings("PMD.CloseResource") // kept open in the map, closed by closeAll / delete
    public Workspace openQuietly(long aUserId) throws IOException
    {
        Workspace ws = open.get(aUserId);
        if (ws != null)
        {
            return ws;
        }
        ReentrantLock userLock = userLock(aUserId);
        userLock.lock();
        try
        {
            ws = open.get(aUserId);
            if (ws == null)
            {
                try
                {
                    ws = Workspace.open(directoryFor(aUserId), store, hooksDir, gitTimeoutSeconds);
                }
                catch (IOException e)
                {
                    throw new IOException("opening the workspace of user " + aUserId + " failed: "
                            + e.getMessage(), e);
                }
                open.put(aUserId, ws);
            }
            return ws;
        }
        finally
        {
            userLock.unlock();
        }
    }


    /**
     * Closes and deletes a workspace (retention, eviction). The caller holds the workspace's lock
     * (security review L10: checked and deleted in one lock hold); a request that obtained the
     * workspace before and waits for the lock finds it {@link Workspace#isRetired() retired}.
     */
    @SuppressWarnings("PMD.CloseResource") // this IS the close
    public void delete(long aUserId) throws IOException
    {
        ReentrantLock userLock = userLock(aUserId);
        userLock.lock();
        try
        {
            Workspace ws = open.remove(aUserId);
            if (ws != null)
            {
                ws.retire();
                ws.close();
            }
            deleteTree(directoryFor(aUserId));
            heldWork.remove(aUserId);
            sizes.remove(aUserId);
        }
        finally
        {
            userLock.unlock();
        }
    }


    static void deleteTree(Path aDir) throws IOException
    {
        if (!Files.exists(aDir))
        {
            return;
        }
        try (Stream<Path> walk = Files.walk(aDir))
        {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList())
            {
                Files.delete(p);
            }
        }
    }


    /**
     * Closes every open workspace and forgets them, at shutdown; the directories stay on disk.
     */
    @PreDestroy
    public void closeAll()
    {
        open.values().forEach(Workspace::close);
        open.clear();
    }
}
