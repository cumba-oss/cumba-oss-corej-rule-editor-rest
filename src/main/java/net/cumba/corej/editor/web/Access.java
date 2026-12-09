package net.cumba.corej.editor.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.config.RepositoryCoordinates;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.git.ChangedFile;
import net.cumba.corej.editor.git.CorpusSource;
import net.cumba.corej.editor.git.EvictionTombstones;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.RefTrees;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.git.SnapshotSource;
import net.cumba.corej.editor.git.StoreState;
import net.cumba.corej.editor.git.Workspace;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.session.LoginService;
import net.cumba.corej.editor.session.SessionCredentials;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.session.SessionView;
import org.eclipse.jgit.lib.ObjectId;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * How a request reaches a corpus (§5.8.1; PLAN-bugfix-rule-editor-no-storage-for-readonly 3.3,
 * 3.4). An <b>editor who has a workspace and looks at a branch</b> works on that workspace: it
 * comes ONLY from the principal — no user or path parameter selects it — and every access runs
 * under its lock (§5.8.4). <b>Everybody else with a session</b> — every read-only user, an editor
 * looking at a tag, and an editor who has not written yet — reads the tree of a branch or tag out
 * of the one shared store, resolved per request and costing no disk; ⛔ a read-only principal never
 * reaches a workspace, on any path. An editor's workspace is made by their FIRST WRITE, after every
 * refusal that needs none (the mode, a tag in view, a removed workspace's tombstone, a stale stamp,
 * the default branch), so nothing is built just to refuse. A request without a session reads the
 * anonymous snapshot when the instance serves one (§5.1.6), else it is 401. Every session request
 * is first authorised at git level with the session's own token: a probe whenever the store holds
 * content newer than the session's last successful probe covers, and again after
 * {@code editor.shared-store.reprobe-interval}.
 *
 * <p>
 * The lock is waited for at most {@code editor.limits.workspace-lock-wait}, then the request is
 * refused with {@code 503 WORKSPACE_BUSY} (security review M1): no request parks a server thread
 * for ever behind another request of the same user. Whatever may run long — a run's worker, the
 * corpus index build — happens OUTSIDE the lock, on what the locked part exported or snapshotted.
 * </p>
 */
@Component
public class Access
{

    private static final System.Logger LOG = System.getLogger(Access.class.getName());

    /** The 503 code of a workspace whose lock did not come free in time. */
    public static final String WORKSPACE_BUSY = "WORKSPACE_BUSY";

    /**
     * What a read sees: a source, where it is, and the uncommitted changes (empty for a snapshot).
     * The changes are computed on first use only (REST review #4: a full {@code git status} walks
     * every tracked file, and most reads never look at it); a view is used inside the {@link Read}
     * that received it, under the lock — except {@link #headSnapshot()}, which stays valid after
     * it.
     */
    public static final class View
    {

        private final CorpusSource source;

        private final CorpusSource headSnapshot;

        private final String branch;

        private final String head;

        private final boolean anonymous;

        private final Supplier<Map<String, ChangedFile.Kind>> changeSupplier;

        private @Nullable Map<String, ChangedFile.Kind> changes;

        /**
         * A view of a corpus.
         *
         * @param aSource
         *            what reads read: the working tree, or the anonymous snapshot
         * @param aHeadSnapshot
         *            the HEAD commit's tree, valid after the lock is released
         * @param aBranch
         *            the branch the view serves
         * @param aHead
         *            the HEAD commit id
         * @param aAnonymous
         *            whether the view is the anonymous snapshot
         * @param aChanges
         *            computes the uncommitted changes; called at most once, on first use
         */
        public View(CorpusSource aSource, CorpusSource aHeadSnapshot, String aBranch, String aHead,
                boolean aAnonymous, Supplier<Map<String, ChangedFile.Kind>> aChanges)
        {
            source = aSource;
            headSnapshot = aHeadSnapshot;
            branch = aBranch;
            head = aHead;
            anonymous = aAnonymous;
            changeSupplier = aChanges;
        }


        /** The source a read reads: the working tree, or the anonymous snapshot. */
        public CorpusSource source()
        {
            return source;
        }


        /** The HEAD commit, immutable: readable after the lock is released. */
        public CorpusSource headSnapshot()
        {
            return headSnapshot;
        }


        public String branch()
        {
            return branch;
        }


        public String head()
        {
            return head;
        }


        public boolean anonymous()
        {
            return anonymous;
        }


        /** The uncommitted changes under the allow-list, computed once on first use. */
        public Map<String, ChangedFile.Kind> changes()
        {
            Map<String, ChangedFile.Kind> c = changes;
            if (c == null)
            {
                c = Map.copyOf(changeSupplier.get());
                changes = c;
            }
            return c;
        }
    }


    /** A read against a view. */
    @FunctionalInterface
    public interface Read<T>
    {

        /**
         * Reads from the view; for a session the caller holds the workspace lock meanwhile.
         *
         * @param aView
         *            what the request reads
         * @return what the endpoint answers
         * @throws IOException
         *             when the source cannot be read
         */
        T apply(View aView) throws IOException;
    }


    /** An operation on a session's workspace. */
    @FunctionalInterface
    public interface Operation<T>
    {

        /**
         * Runs the operation on the session's workspace while the caller holds its lock.
         *
         * @param aWorkspace
         *            the session's workspace, locked
         * @param aCredentials
         *            the session's forge credentials, for a fetch or push
         * @return what the endpoint answers
         * @throws IOException
         *             when the workspace cannot be read or written
         */
        T apply(Workspace aWorkspace, SessionCredentials aCredentials) throws IOException;
    }


    /** Where a request's workspace comes from; null when the session has none. */
    @FunctionalInterface
    private interface Source
    {

        @Nullable
        Workspace get();
    }


    /** What a request answers when its session has no workspace. */
    @FunctionalInterface
    private interface Without<T>
    {

        T answer() throws IOException;
    }


    /**
     * Where a session's request is (status, the branch picker): its view and the state of the
     * shared store it may read.
     */
    public static final class Here
    {

        private final SessionView view;

        private final @Nullable StoreState state;

        Here(SessionView aView, @Nullable StoreState aState)
        {
            view = aView;
            state = aState;
        }


        /** The branch or tag the session looks at. */
        public RefKey ref()
        {
            return view.ref();
        }


        /**
         * The state of the shared store this session may read.
         *
         * @throws EditorException
         *             502 {@code FORGE_UNAVAILABLE} when the store holds nothing yet
         */
        public StoreState state()
        {
            return requireState(state);
        }


        /** The state this session may read, when the store holds one. */
        public Optional<StoreState> knownState()
        {
            return Optional.ofNullable(state);
        }


        /**
         * The commit the session's view resolves to in {@link #state()}.
         *
         * @throws EditorException
         *             404 {@code NOT_FOUND} when the branch or tag is gone from the forge
         */
        public ObjectId commit()
        {
            return state().ref(view.ref()).orElseThrow(() -> gone(view.ref()));
        }
    }


    /** What an endpoint answers for an editor looking at a branch: from the workspace. */
    @FunctionalInterface
    public interface OnWorkspace<T>
    {

        /**
         * Answers from the session's workspace while the caller holds its lock.
         *
         * @param aWorkspace
         *            the session's workspace, locked
         * @param aHere
         *            the session's view and the store's state it may read (the tags)
         * @return what the endpoint answers
         * @throws IOException
         *             when the workspace cannot be read
         */
        T apply(Workspace aWorkspace, Here aHere) throws IOException;
    }


    /** What an endpoint answers for a session that looks at the shared store. */
    @FunctionalInterface
    public interface OnView<T>
    {

        /**
         * Answers from the session's view of the shared store.
         *
         * @param aHere
         *            the session's view and the store's state it may read
         * @return what the endpoint answers
         * @throws IOException
         *             when the store cannot be read
         */
        T apply(Here aHere) throws IOException;
    }

    private final WorkspaceService workspaces;

    private final AnonymousClone anonymous;

    private final SharedStore store;

    private final RefTrees trees;

    private final ForgeClient forge;

    private final EvictionTombstones tombstones;

    private final RepositoryCoordinates repository;

    private final Duration lockWait;

    private final Duration reprobeInterval;

    private final Duration probeGrace;

    private final Duration minFetchInterval;

    private final InstantSource clock;

    /**
     * Creates the gate over the injected workspaces, anonymous mode, shared store, commit trees,
     * forge client, workspace tombstones and clock. From the settings:
     * {@code editor.limits.workspace-lock-wait} (the longest wait for a workspace lock, a running
     * probe of the same session or a running fetch), and of {@code editor.shared-store} the
     * {@code reprobe-interval}, the {@code probe-grace} and the {@code min-fetch-interval}.
     *
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    @Autowired
    public Access(WorkspaceService aWorkspaces, AnonymousClone aAnonymous, SharedStore aStore,
            RefTrees aTrees, ForgeClient aForge, EvictionTombstones aTombstones,
            EditorProperties aProperties, InstantSource aClock)
    {
        tombstones = aTombstones;
        workspaces = aWorkspaces;
        anonymous = aAnonymous;
        store = aStore;
        trees = aTrees;
        forge = aForge;
        repository = aProperties.coordinates();
        lockWait = aProperties.getLimits().getWorkspaceLockWait();
        reprobeInterval = aProperties.getSharedStore().getReprobeInterval();
        probeGrace = aProperties.getSharedStore().getProbeGrace();
        minFetchInterval = aProperties.getSharedStore().getMinFetchInterval();
        clock = aClock;
    }

    // ---- authorisation -------------------------------------------------------------------


    /**
     * The read authorisation of a session's request (3.3, RV-RO H2): the state of the shared store
     * this session may read right now, after a git-level probe with the session's OWN token
     * whenever the store holds content newer than the session's last successful probe covers, or
     * {@code editor.shared-store.reprobe-interval} has passed since it. Readers share one object
     * store, so this is what keeps a user whose access was revoked from reading what others fetched
     * afterwards.
     *
     * <ul>
     * <li>One probe per session at a time: a concurrent request of the session waits for it, never
     * skips it.</li>
     * <li>The probe covers the state read BEFORE it was sent; a fetch that completes while the
     * forge answers is not credited to it.</li>
     * <li><b>Refused</b> — only a definitive 401 / 403 / 404 — ends the session: 401
     * {@code FORGE_REFUSED}.</li>
     * <li><b>Unavailable</b> (5xx, 429, a timeout, an I/O failure) keeps the session: the request
     * is served the state the last successful probe covered, never a newer one, for
     * {@code editor.shared-store.probe-grace}; after that 502 {@code FORGE_UNAVAILABLE} until a
     * probe succeeds. A forge outage logs nobody out. An unanswered probe is not repeated within
     * {@code editor.shared-store.min-fetch-interval}.</li>
     * </ul>
     *
     * @return the state the session may read; null when the store holds nothing yet
     */
    private @Nullable StoreState authorise(HttpServletRequest aRequest, SessionView aView)
    {
        StoreState current = store.state().orElse(null);
        if (!probeNeeded(aView, current))
        {
            return current;
        }
        lock(aView.probeLock());
        try
        {
            // a request of this session may just have probed while this one waited
            StoreState covered = store.state().orElse(null);
            if (!probeNeeded(aView, covered))
            {
                return covered;
            }
            SessionView.Probed last = aView.probed();
            Instant now = clock.instant();
            Instant unanswered = aView.unanswered();
            if (unanswered != null && now.isBefore(unanswered.plus(minFetchInterval)))
            {
                return bridged(last, now);
            }
            ForgeClient.Probe outcome = forge
                    .canUploadPack(LoginService.credentials(aRequest).forge(), repository);
            if (outcome == ForgeClient.Probe.ALLOWED)
            {
                aView.probed(new SessionView.Probed(covered, clock.instant()));
                return covered;
            }
            if (outcome == ForgeClient.Probe.REFUSED)
            {
                HttpSession session = aRequest.getSession(false);
                if (session != null)
                {
                    session.invalidate();
                }
                throw Errors.forgeRefused("the forge no longer lets this session's token read "
                        + repository.owner() + "/" + repository.name() + ": log in again");
            }
            // no answer either way: the session stays, on what its last probe covered
            aView.unanswered(now);
            return bridged(last, now);
        }
        finally
        {
            aView.probeLock().unlock();
        }
    }


    private boolean probeNeeded(SessionView aView, @Nullable StoreState aCurrent)
    {
        SessionView.Probed last = aView.probed();
        StoreState covered = last.state();
        boolean newer = aCurrent != null && (covered == null || aCurrent.seq() != covered.seq());
        return newer || !clock.instant().isBefore(last.at().plus(reprobeInterval));
    }


    /** What a session reads while the forge cannot answer its probe: what the last one covered. */
    private @Nullable StoreState bridged(SessionView.Probed aLast, Instant aNow)
    {
        if (!aNow.isBefore(aLast.at().plus(probeGrace)))
        {
            throw Errors.forgeUnavailable("the forge has not confirmed this session's read "
                    + "access for " + probeGrace.toMinutes() + " minutes: reading resumes when "
                    + "it answers again");
        }
        return aLast.state();
    }


    private static StoreState requireState(@Nullable StoreState aState)
    {
        if (aState == null)
        {
            throw Errors.forgeUnavailable("the repository was not fetched from the forge yet");
        }
        return aState;
    }


    private static EditorException gone(RefKey aRef)
    {
        return Errors.notFound(
                (aRef.kind() == RefKey.Kind.TAG ? "tag '" : "branch '") + aRef.name() + "'");
    }

    // ---- the session's workspace -----------------------------------------------------------


    /**
     * The workspace a request of this session runs on: the PUBLISHED one of an editor who looks at
     * a branch; null for everybody else — every read-only session, an editor looking at a tag, and
     * an editor who has not written yet all read the shared store. Never creates one.
     */
    private @Nullable Workspace published(SessionUser aUser, SessionView aView)
    {
        return aUser.canWrite() && aView.ref().kind() == RefKey.Kind.BRANCH
                ? workspaces.find(aUser.id())
                : null;
    }


    /**
     * The workspace a WRITE of this session runs on: the published one, else a new one on the
     * branch in view at the commit the session may read — after every refusal that needs no
     * workspace, in this order: the tombstone of a removed workspace (a write stamped for another
     * branch than the one it was on), the client's {@code {branch, head}} against the view, the
     * default branch.
     *
     * @param aRefuseDefault
     *            whether a view of the default branch is refused (every write but create-branch)
     * @throws EditorException
     *             {@code 409 WORKSPACE_EVICTED}; {@code 409 STALE}; {@code 409 DEFAULT_BRANCH};
     *             {@code 404 NOT_FOUND} when the branch in view is gone from the forge;
     *             {@code 503 WORKSPACE_CAPACITY}; {@code 503 WORKSPACE_BUSY}
     */
    private Workspace forWrite(SessionUser aUser, SessionView aView, @Nullable StoreState aAllowed,
            String aBranch, String aHead, boolean aRefuseDefault)
    {
        Workspace ws = workspaces.find(aUser.id());
        if (ws != null)
        {
            return ws;
        }
        StoreState state = requireState(aAllowed);
        refuseEvicted(aUser, aBranch, state);
        requireExpected(aView, state, aBranch, aHead);
        RefKey ref = aView.ref();
        if (aRefuseDefault && aUser.defaultBranch().equalsIgnoreCase(ref.name()))
        {
            throw Errors.defaultBranch(ref.name());
        }
        if (state.ref(ref).isEmpty())
        {
            throw gone(ref);
        }
        return workspaces.obtain(aUser.id(), aUser.defaultBranch(), ref.name(), state);
    }


    /**
     * While the tombstone of this user's removed workspace exists — and the forge still has the
     * branch that workspace was on — a save, commit, discard, push or update stamped for another
     * branch is refused: the client still shows what it had open there, and the write must not
     * silently land elsewhere.
     */
    private void refuseEvicted(SessionUser aUser, String aBranch, StoreState aState)
    {
        tombstones.read(aUser.id()).ifPresent(t ->
        {
            // only while there is a branch to continue on: one the forge deleted since is no
            // place to send the user back to, and the notice alone tells what happened
            if (!t.branch().equals(aBranch) && aState.heads().containsKey(t.branch()))
            {
                throw Errors.workspaceEvicted(t.branch());
            }
        });
    }


    /**
     * (Visible for tests: no endpoint goes through it, and it passes none of a write's refusals —
     * no stamp, no tombstone.) An operation on the editor's workspace, under its lock — waited for
     * at most the configured time; the workspace is made when the editor has none yet (on the
     * branch in view; on the default branch while a tag is in view). Only an editor has one: a
     * read-only principal is refused before the workspaces are touched, so no request path can make
     * a workspace for a user without write access (⚑ RO-C3).
     *
     * @throws EditorException
     *             {@code 403 READ_ONLY} for a read-only session; {@code 401 FORGE_REFUSED} when the
     *             forge refused the session's re-probe; {@code 503 WORKSPACE_BUSY} when another
     *             request of the user holds the lock longer; {@code 503 WORKSPACE_CAPACITY};
     *             {@code 500 WORKSPACE_RETIRED} when the workspace was retired again after the one
     *             retry
     */
    <T> T workspace(SessionUser aUser, HttpServletRequest aRequest, Operation<T> aOp)
        throws IOException
    {
        aUser.requireEditMode();
        SessionView view = SessionView.of(aRequest);
        StoreState allowed = authorise(aRequest, view);
        return locked(aUser, aRequest, () ->
        {
            Workspace ws = workspaces.find(aUser.id());
            if (ws != null)
            {
                return ws;
            }
            String start = view.ref().kind() == RefKey.Kind.BRANCH ? view.ref().name()
                    : aUser.defaultBranch();
            return workspaces.obtain(aUser.id(), aUser.defaultBranch(), start,
                    requireState(allowed));
        }, aOp, never());
    }


    /** What a write "answers without a workspace": it never is without one. */
    private static <T> Without<T> never()
    {
        return () ->
        {
            throw new IllegalStateException("a write always has a workspace");
        };
    }


    /**
     * Runs {@code aOp} on the workspace {@code aSource} gives, under its lock; answers
     * {@code aWithout} when it gives none. A workspace that was removed while this request waited
     * for its lock is retired: the source is asked again (one retry; a second retirement in a row
     * is a real fault).
     */
    private <T> T locked(SessionUser aUser, HttpServletRequest aRequest, Source aSource,
            Operation<T> aOp, Without<T> aWithout)
        throws IOException
    {
        var credentials = LoginService.credentials(aRequest);
        for (int attempt = 0;; attempt++)
        {
            Workspace ws = aSource.get();
            if (ws == null)
            {
                return aWithout.answer();
            }
            lock(ws.lock());
            try
            {
                if (ws.isRetired())
                {
                    if (attempt == 0)
                    {
                        continue;
                    }
                    throw Errors.workspaceRetired();
                }
                // identity and last use are written under the lock, never before it
                ws.markUsedBy(aUser.name(), aUser.email());
                return aOp.apply(ws, credentials);
            }
            finally
            {
                ws.lock().unlock();
            }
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
            throw busy();
        }
    }


    private EditorException busy()
    {
        return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, WORKSPACE_BUSY,
                "another request of this user holds the workspace (a push, a fetch, a branch "
                        + "switch …) — try again shortly");
    }


    /**
     * A change to the session's workspace (save, commit, discard, push, update): edit mode, a
     * branch — never a tag — in view, and the client's {@code {branch, head}} still the workspace's
     * (§5.8.4), all checked before the operation runs. The editor's FIRST change makes the
     * workspace, on the branch in view, after the refusals that need none ({@link #forWrite}).
     *
     * @throws EditorException
     *             {@code 403 READ_ONLY}; {@code 409 TAG_VIEW} while the session looks at a tag;
     *             {@code 409 WORKSPACE_EVICTED}; {@code 409 STALE}; {@code 409 DEFAULT_BRANCH};
     *             {@code 503 WORKSPACE_CAPACITY}; and as {@link #workspace}
     */
    public <T> T change(SessionUser aUser, HttpServletRequest aRequest, String aBranch,
            String aHead, Operation<T> aOp)
        throws IOException
    {
        aUser.requireEditMode();
        SessionView view = SessionView.of(aRequest);
        StoreState allowed = authorise(aRequest, view);
        if (view.ref().kind() == RefKey.Kind.TAG)
        {
            throw Errors.tagView(view.ref().name());
        }
        return locked(aUser, aRequest, () -> forWrite(aUser, view, allowed, aBranch, aHead, true),
                (ws, c) ->
                {
                    ws.requireExpected(aBranch, aHead);
                    T result = aOp.apply(ws, c);
                    view.moveTo(RefKey.branch(ws.currentBranch()));
                    return result;
                }, never());
    }


    /**
     * {@code POST /api/branches}: a new branch from the remote default branch, checked out in the
     * session's workspace; the view follows it. Open while the session looks at a tag — it is the
     * way from a tag to something writable — with the client's {@code {branch, head}} then checked
     * against the tag in view. An editor without a workspace gets one here (it is a write), after
     * the refusals that need none — the name's among them.
     *
     * @throws EditorException
     *             {@code 403 READ_ONLY}; {@code 409 STALE}; and what {@link Workspace#createBranch}
     *             refuses
     */
    public void createBranch(SessionUser aUser, HttpServletRequest aRequest, String aName,
            String aBranch, String aHead)
        throws IOException
    {
        aUser.requireEditMode();
        SessionView view = SessionView.of(aRequest);
        StoreState allowed = authorise(aRequest, view);
        boolean onTag = view.ref().kind() == RefKey.Kind.TAG;
        if (onTag)
        {
            requireExpected(view, requireState(allowed), aBranch, aHead);
        }
        locked(aUser, aRequest, () ->
        {
            Workspace ws = workspaces.find(aUser.id());
            if (ws != null)
            {
                return ws;
            }
            // no tombstone refusal here: a NEW branch is the user's explicit choice of where to
            // write, never a silent landing elsewhere (and it makes the workspace again, which
            // clears the tombstone)
            StoreState state = requireState(allowed);
            requireExpected(view, state, aBranch, aHead);
            Workspace.requireBranchName(aName);
            if (aUser.defaultBranch().equalsIgnoreCase(aName))
            {
                throw Errors.defaultBranch(aName);
            }
            if (state.heads().containsKey(aName))
            {
                throw Errors.branchExists(aName);
            }
            RefKey start = onTag ? RefKey.branch(aUser.defaultBranch()) : view.ref();
            if (state.ref(start).isEmpty())
            {
                throw gone(start);
            }
            return workspaces.obtain(aUser.id(), aUser.defaultBranch(), start.name(), state);
        }, (ws, c) ->
        {
            if (!onTag)
            {
                ws.requireExpected(aBranch, aHead);
            }
            ws.createBranch(aName, fetcher(aRequest));
            view.moveTo(RefKey.branch(ws.currentBranch()));
            return Boolean.TRUE;
        }, never());
    }


    /**
     * {@code POST /api/branches/delete}: deletes a local branch of the editor's workspace that
     * holds nothing unpushed. A read-only session owns no branch (⚑ RO-C4), and neither does an
     * editor without a workspace — none is made to find that out.
     *
     * @throws EditorException
     *             {@code 403 READ_ONLY}; {@code 404 NOT_FOUND} without a workspace; and what
     *             {@link Workspace#deleteBranch} refuses
     */
    public void dropBranch(SessionUser aUser, HttpServletRequest aRequest, String aName)
        throws IOException
    {
        aUser.requireEditMode();
        authorise(aRequest, SessionView.of(aRequest));
        locked(aUser, aRequest, () -> workspaces.find(aUser.id()), (ws, c) ->
        {
            ws.deleteBranch(aName);
            return Boolean.TRUE;
        }, () ->
        {
            Workspace.requireBranchName(aName);
            throw Errors.notFound("branch '" + aName + "'");
        });
    }


    /**
     * {@code POST /api/branches/switch}, for every kind of session (3.3, 3.4).
     * <ul>
     * <li>To a <b>tag</b>: the session's VIEW moves to the tag; nothing on disk changes, an
     * editor's workspace included. Reads then answer the tag's tree and every write is
     * {@code 409 TAG_VIEW}.</li>
     * <li>To a <b>branch</b>, a session without a workspace (every read-only one, and an editor who
     * has not written yet): the view moves — no local branch, no disk.</li>
     * <li>To a <b>branch</b>, an editor with a workspace: the workspace checks it out (a clean tree
     * needed, unless it is the branch the workspace is on already) and the view follows.</li>
     * </ul>
     * The client's {@code {branch, head}} must still be where the session is: the workspace for an
     * editor on a branch of it, else the view (a view whose ref is gone from the forge has no head
     * left to be stale against — its name alone is checked, so the session can leave it). A target
     * the store's state lacks is fetched for once, on the session's own token.
     *
     * @throws EditorException
     *             {@code 409 STALE}; {@code 404 NOT_FOUND} for a target that does not exist;
     *             {@code 409 DIRTY_TREE}; and as {@link #workspace}
     */
    public void switchTo(SessionUser aUser, HttpServletRequest aRequest, RefKey aTarget,
            String aBranch, String aHead)
        throws IOException
    {
        SessionView view = SessionView.of(aRequest);
        StoreState allowed = authorise(aRequest, view);
        boolean toTag = aTarget.kind() == RefKey.Kind.TAG;
        boolean onBranch = view.ref().kind() == RefKey.Kind.BRANCH;
        boolean onWorkspace = aUser.canWrite() && (onBranch || !toTag)
                && locked(aUser, aRequest, () -> workspaces.find(aUser.id()), (ws, c) ->
                {
                    if (onBranch)
                    {
                        ws.requireExpected(aBranch, aHead);
                    }
                    else
                    {
                        // an editor leaves a tag for a branch: the workspace takes over again,
                        // knowing the branches the session saw in the store
                        StoreState state = requireState(allowed);
                        requireExpected(view, state, aBranch, aHead);
                        ws.fetch(() -> state);
                    }
                    if (!toTag)
                    {
                        if (onBranch || !aTarget.name().equals(ws.currentBranch()))
                        {
                            ws.switchBranch(aTarget.name());
                        }
                        view.moveTo(RefKey.branch(ws.currentBranch()));
                    }
                    return Boolean.TRUE;
                }, () -> Boolean.FALSE);
        if (onWorkspace && !toTag)
        {
            return;
        }
        if (!onWorkspace)
        {
            requireExpected(view, requireState(allowed), aBranch, aHead);
        }
        stateWith(aRequest, view, allowed, aTarget);
        view.moveTo(aTarget);
    }


    /** The §5.8.4 check against a view: the client's {@code {branch, head}} must still be it. */
    private static void requireExpected(SessionView aView, StoreState aState, String aBranch,
            String aHead)
    {
        RefKey ref = aView.ref();
        ObjectId commit = aState.ref(ref).orElse(null);
        String head = commit == null ? "" : commit.name();
        if (!ref.name().equals(aBranch))
        {
            throw Errors.stale("the current branch", ref.name(), head);
        }
        if (commit != null && !head.equals(aHead))
        {
            throw Errors.stale("HEAD", ref.name(), head);
        }
    }


    /**
     * A state that holds {@code aTarget}: the one the session may read, else — once — a fetch on
     * the session's own token and whatever the session may read after it.
     */
    private StoreState stateWith(HttpServletRequest aRequest, SessionView aView,
            @Nullable StoreState aAllowed, RefKey aTarget)
    {
        StoreState state = requireState(aAllowed);
        if (state.ref(aTarget).isPresent())
        {
            return state;
        }
        store.refresh(aView.fetchCredentials(LoginService.credentials(aRequest)), minFetchInterval);
        state = requireState(authorise(aRequest, aView));
        if (state.ref(aTarget).isEmpty())
        {
            throw gone(aTarget);
        }
        return state;
    }


    /**
     * {@code GET /api/branches?fetch=true}: refreshes the shared store on the session's own token
     * (answered from the store as it is within {@code editor.shared-store.min-fetch-interval} of
     * the last fetch), and an editor's workspace with it. What the session then sees of newer
     * content is decided by its next authorisation, like every read.
     *
     * @throws EditorException
     *             502 {@code FORGE_UNAVAILABLE} when the fetch fails in transport; 503
     *             {@code WORKSPACE_BUSY}
     */
    public void fetch(SessionUser aUser, HttpServletRequest aRequest) throws IOException
    {
        SessionView view = SessionView.of(aRequest);
        authorise(aRequest, view);
        store.refresh(view.fetchCredentials(LoginService.credentials(aRequest)), minFetchInterval);
        if (aUser.canWrite())
        {
            // an editor's workspace follows: its remote-tracking refs become what the session may
            // read of the store now
            locked(aUser, aRequest, () -> workspaces.find(aUser.id()), (ws, c) ->
            {
                ws.fetch(() -> requireState(authorise(aRequest, view)));
                return Boolean.TRUE;
            }, () -> Boolean.FALSE);
        }
    }


    /**
     * After a successful push: the shared store fetches NOW, on the pusher's own token, so the
     * pushed commits are in the store at once — reviewers see the branch without waiting for
     * somebody's fetch, and the store knows the commits as having been on the forge
     * ({@link Workspace#unpushed}). The push happened; a fetch that fails here is logged and never
     * fails it.
     */
    public void afterPush(HttpServletRequest aRequest)
    {
        try
        {
            store.refreshNow(
                    SessionView.of(aRequest).fetchCredentials(LoginService.credentials(aRequest)));
        }
        catch (EditorException e)
        {
            LOG.log(System.Logger.Level.WARNING,
                    "the shared store could not be refreshed after a push (the push succeeded; "
                            + "the next fetch brings it): {0}",
                    e.getMessage());
        }
    }


    /**
     * A workspace's fetch (create-branch, update-from-*): asks the forge now, on the session's own
     * token, THROUGH the shared store, and answers the state this session may read afterwards — so
     * content reaches a workspace only after the session's own probe covered it. A fetch found
     * running is joined, never doubled.
     *
     * @throws EditorException
     *             when called: 502 {@code FORGE_UNAVAILABLE} when the fetch fails in transport; 503
     *             {@code WORKSPACE_BUSY}; 401 {@code FORGE_REFUSED}
     */
    public Supplier<StoreState> fetcher(HttpServletRequest aRequest)
    {
        return () ->
        {
            SessionView view = SessionView.of(aRequest);
            store.refresh(view.fetchCredentials(LoginService.credentials(aRequest)), Duration.ZERO);
            return requireState(authorise(aRequest, view));
        };
    }


    /**
     * Where the session is, for status and the branch picker: its workspace (locked) for an editor
     * who has one and looks at a branch, else its view of the shared store.
     *
     * @throws EditorException
     *             as {@link #workspace}, without the mode check
     */
    public <T> T session(SessionUser aUser, HttpServletRequest aRequest,
            OnWorkspace<T> aOnWorkspace, OnView<T> aOnView)
        throws IOException
    {
        SessionView view = SessionView.of(aRequest);
        StoreState allowed = authorise(aRequest, view);
        return locked(aUser, aRequest, () -> published(aUser, view), (ws, c) ->
        {
            view.moveTo(RefKey.branch(ws.currentBranch()));
            return aOnWorkspace.apply(ws, new Here(view, allowed));
        }, () -> aOnView.apply(new Here(view, allowed)));
    }

    // ---- reads -----------------------------------------------------------------------------


    /**
     * A read: the working tree of an editor who has a workspace, a session's view of the shared
     * store (a read-only user's branch or tag, an editor's tag, an editor's branch before their
     * first write), else the anonymous snapshot, else 401: {@code ANONYMOUS_READ_OFF} while the
     * anonymous mode is configured but serves nothing right now, else {@code UNAUTHENTICATED}.
     *
     * <p>
     * A view is resolved ONCE per request — the store's state, the ref's commit in it, the commit's
     * tree — so a fetch that completes meanwhile cannot tear the read; the next request resolves
     * the new commit.
     * </p>
     *
     * @throws EditorException
     *             404 {@code NOT_FOUND} when the branch or tag in view is gone from the forge; and
     *             as {@link #workspace}, without the mode check
     */
    public <T> T read(@Nullable SessionUser aUser, HttpServletRequest aRequest, Read<T> aRead)
        throws IOException
    {
        if (aUser == null)
        {
            AnonymousClone.Snapshot snapshot = anonymous.snapshot()
                    .orElseThrow(this::noAnonymousRead);
            return aRead.apply(new View(snapshot.source(), snapshot.source(), snapshot.branch(),
                    snapshot.commit().name(), true, Map::of));
        }
        SessionView view = SessionView.of(aRequest);
        StoreState allowed = authorise(aRequest, view);
        return locked(aUser, aRequest, () -> published(aUser, view),
                (ws, c) -> aRead.apply(new View(ws.source(), ws.headSnapshot(), ws.currentBranch(),
                        ws.head().name(), false, () ->
                        {
                            Map<String, ChangedFile.Kind> changes = new LinkedHashMap<>();
                            ws.status().allowed().forEach(f -> changes.put(f.path(), f.kind()));
                            return changes;
                        })),
                () ->
                {
                    RefKey ref = view.ref();
                    ObjectId commit = requireState(allowed).ref(ref).orElseThrow(() -> gone(ref));
                    SnapshotSource source = trees.source(commit);
                    return aRead.apply(
                            new View(source, source, ref.name(), commit.name(), false, Map::of));
                });
    }


    /**
     * The gate of an endpoint that needs no corpus (the scenario grid's text operations): a
     * session, or an instance that serves anonymous reads — else 401 ({@code ANONYMOUS_READ_OFF} or
     * {@code UNAUTHENTICATED}), as {@link #read} answers. The security chain applies the same rule
     * before the body is read (security review M2); this is the endpoint's own statement of it.
     */
    public void requireReader(@Nullable SessionUser aUser)
    {
        if (aUser == null && anonymous.snapshot().isEmpty())
        {
            throw noAnonymousRead();
        }
    }


    /**
     * The refusal of a read without a session and without a snapshot: {@code ANONYMOUS_READ_OFF}
     * while the mode is configured but serves nothing right now, {@code UNAUTHENTICATED} when it is
     * not configured — the codes the security chain answers for the same state (ANR-C8).
     */
    private EditorException noAnonymousRead()
    {
        return anonymous.configured() ? Errors.anonymousReadOff()
                : Errors.unauthenticated(
                        "log in first (this instance serves no anonymous read access)");
    }
}
