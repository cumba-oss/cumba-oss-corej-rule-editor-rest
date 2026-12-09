package net.cumba.corej.editor.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.config.RepositoryCoordinates;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.git.BranchInfo;
import net.cumba.corej.editor.git.ChangedFile;
import net.cumba.corej.editor.git.CommitInfo;
import net.cumba.corej.editor.git.MergeOutcome;
import net.cumba.corej.editor.git.PushOutcome;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.StoreState;
import net.cumba.corej.editor.git.TagInfo;
import net.cumba.corej.editor.git.UnpushedInfo;
import net.cumba.corej.editor.git.WorkTreeStatus;
import net.cumba.corej.editor.git.Workspace;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.web.dto.Dtos;
import org.eclipse.jgit.lib.ObjectId;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The session's git surface (§5.2): status, branches and tags, create / switch / delete, commit,
 * discard, push, update from default and from the remote branch. Every mutating endpoint checks the
 * mode (403 {@code READ_ONLY}) and the client's {@code {branch, head}} (409 {@code STALE}) before
 * acting, with one exception open to a read-only session (PLAN-rule-editor §5.1 item 6: a read-only
 * user may pick any branch — and any tag — to review it): {@code switch}, which for such a session
 * moves its VIEW and nothing on disk (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.3). A
 * read-only session owns no branch, so {@code delete} is refused for it like every other change.
 * Every branch and tag name is checked as a ref name before JGit sees it (400 {@code BAD_REQUEST},
 * security review L6).
 *
 * <p>
 * ⚠ {@code GET /api/branches?fetch=true} has a side effect, accepted on purpose (security review
 * INFO): it only refreshes the shared store (and an editor's remote-tracking refs) with the user's
 * own token — no write, no merge — so a cross-site top-level navigation that triggers it (a
 * {@code SameSite=Lax} cookie is sent on one) changes nothing the user owns.
 * </p>
 */
@RestController
@RequestMapping("/api")
@Tag(name = "repository", description = "Branches, status, commit, push, update")
public class RepositoryController
{

    private final Access access;

    private final ForgeClient forge;

    private final RepositoryCoordinates repository;

    /**
     * Creates the controller over the injected access gate and forge client and the configured
     * repository.
     *
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    public RepositoryController(Access aAccess, ForgeClient aForge, EditorProperties aProperties)
    {
        access = aAccess;
        forge = aForge;
        repository = aProperties.coordinates();
    }


    /**
     * {@code GET /api/status}: what the session looks at — a branch, or a tag ({@code refKind}) —
     * its head, the default branch and whether the session is read-only; for an editor who has a
     * workspace and looks at a branch ({@code workspace: true}) also the uncommitted changes inside
     * and outside the editable trees and the branch's unpushed state. A session that looks at the
     * shared store (every read-only one, an editor on a tag, an editor before their first write)
     * has nothing uncommitted and nothing unpushed. A request without a session reads the anonymous
     * snapshot's view while the instance serves one ({@code anonymous: true}, the default branch,
     * read-only; PLAN-feature-rule-editor-anonymous-read-ui.md ANR-C7) — also a request whose
     * session expired, so a client holding a session reads {@code anonymous: true} as the session
     * lost.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             401 {@code ANONYMOUS_READ_OFF} without a session while anonymous read is
     *             configured but serves nothing right now, 401 {@code UNAUTHENTICATED} without a
     *             session when it is not configured; 404 {@code NOT_FOUND} when the branch or tag
     *             in view is gone from the forge (a switch away from it is still accepted); 401
     *             {@code FORGE_REFUSED} when the forge refused the session's re-probe; 502
     *             {@code FORGE_UNAVAILABLE} when it has not confirmed the session's read access
     *             within the grace period; 503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @GetMapping("/status")
    @Operation(
            summary = "The dirty states the server tracks: uncommitted files and unpushed commits;"
                    + " without a session the anonymous read snapshot's view (anonymous: true),"
                    + " or 401 ANONYMOUS_READ_OFF while anonymous read is configured but serves"
                    + " nothing right now")
    public Dtos.Status status(@AuthenticationPrincipal SessionUser aUser,
            HttpServletRequest aRequest)
        throws IOException
    {
        if (aUser == null)
        {
            // no session: the anonymous snapshot's view, or 401 ANONYMOUS_READ_OFF /
            // UNAUTHENTICATED as every read answers (ANR-C7; Access.read decides)
            return access.read(null, aRequest, RepositoryController::anonymousStatus);
        }
        return access.session(aUser, aRequest, (ws, here) ->
        {
            WorkTreeStatus st = ws.status();
            String branch = ws.currentBranch();
            return new Dtos.Status(branch, ws.head().name(), ws.defaultBranch(), !aUser.canWrite(),
                    st.allowed(), st.ignored(), ws.unpushed(branch), RefKey.Kind.BRANCH, true,
                    false);
        }, here -> new Dtos.Status(here.ref().name(), here.commit().name(), aUser.defaultBranch(),
                !aUser.canWrite(), List.of(), List.of(), UnpushedInfo.NONE, here.ref().kind(),
                false, false));
    }


    /**
     * The anonymous snapshot as a status: its branch, which is the default branch, at its commit;
     * read-only, nothing uncommitted or unpushed, no workspace.
     */
    private static Dtos.Status anonymousStatus(Access.View aView)
    {
        return new Dtos.Status(aView.branch(), aView.head(), aView.branch(), true, List.of(),
                List.of(), UnpushedInfo.NONE, RefKey.Kind.BRANCH, false, true);
    }


    /** The branch picker's answer from where the session is. */
    private Dtos.Branches branches(SessionUser aUser, HttpServletRequest aRequest)
        throws IOException
    {
        return access.session(aUser, aRequest,
                (ws, here) -> new Dtos.Branches(ws.currentBranch(), ws.defaultBranch(),
                        ws.head().name(), ws.branches(),
                        here.knownState().map(s -> tags(s, here.ref())).orElse(List.of())),
                here ->
                {
                    RefKey ref = here.ref();
                    StoreState state = here.state();
                    String head = here.commit().name();
                    List<BranchInfo> heads = new ArrayList<>();
                    for (Map.Entry<String, ObjectId> h : new TreeMap<>(state.heads()).entrySet())
                    {
                        heads.add(new BranchInfo(h.getKey(), BranchInfo.Kind.REMOTE,
                                h.getValue().name(), ref.equals(RefKey.branch(h.getKey())),
                                aUser.defaultBranch().equalsIgnoreCase(h.getKey()), null));
                    }
                    return new Dtos.Branches(ref.name(), aUser.defaultBranch(), head, heads,
                            tags(state, ref));
                });
    }


    private static List<TagInfo> tags(StoreState aState, RefKey aView)
    {
        List<TagInfo> tags = new ArrayList<>();
        for (Map.Entry<String, ObjectId> t : new TreeMap<>(aState.tags()).entrySet())
        {
            tags.add(new TagInfo(t.getKey(), t.getValue().name(),
                    aView.equals(RefKey.tag(t.getKey()))));
        }
        return tags;
    }


    /**
     * {@code GET /api/branches?fetch=}: what the session looks at, the default branch, the head,
     * the branches — an editor's local ones with their push status, else the repository's, all
     * {@code REMOTE} — and the repository's tags, each at the commit it peels to. With
     * {@code fetch=true} the shared store (and an editor's remote-tracking refs) is fetched and
     * pruned first, on the session's own token.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             502 {@code FORGE_UNAVAILABLE} when the fetch fails in transport; 503
     *             {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @GetMapping("/branches")
    @Operation(
            summary = "Branches and tags; fetch=true refreshes (and prunes) from the remote first")
    public Dtos.Branches branches(@AuthenticationPrincipal SessionUser aUser,
            @RequestParam(name = "fetch", defaultValue = "false") boolean aFetch,
            HttpServletRequest aRequest)
        throws IOException
    {
        if (aFetch)
        {
            access.fetch(aUser, aRequest);
        }
        return branches(aUser, aRequest);
    }


    /**
     * {@code POST /api/branches}: fetches, then creates {@code name} from the remote default branch
     * and checks it out (untracked until the first push); answers the branches afterwards.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY}; 400 {@code BAD_REQUEST} for a missing or invalid name; 409
     *             {@code STALE}; 409 {@code DEFAULT_BRANCH} for the default branch's name; 409
     *             {@code DIRTY_TREE}; 409 {@code BRANCH_EXISTS} when a local or remote branch has
     *             the name; 502 {@code FORGE_UNAVAILABLE} when the fetch fails in transport; 503
     *             {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/branches")
    @Operation(
            summary = "Create a branch from the remote default branch and switch to it (clean tree required)")
    public Dtos.Branches create(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.CreateBranch aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        requireName(aBody.name());
        access.createBranch(aUser, aRequest, aBody.name(), aBody.branch(), aBody.head());
        return branches(aUser, aRequest);
    }


    /**
     * {@code POST /api/branches/switch}: to a branch, or — {@code kind: TAG} — to a tag for review,
     * when the client's {@code {branch, head}} is still where the session is; answers the branches
     * afterwards. Open to a read-only session, whose VIEW moves: no local branch is made and
     * nothing on disk changes. An editor's workspace checks a branch out (a remote one as a new
     * tracking local branch; a clean tree needed); a switch to a tag leaves the workspace as it is
     * and makes every write {@code 409 TAG_VIEW} until the session is back on a branch.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             400 {@code BAD_REQUEST} for a missing or invalid name; 409 {@code STALE}; 409
     *             {@code DIRTY_TREE}; 404 {@code NOT_FOUND} for an unknown branch or tag; 503
     *             {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/branches/switch")
    @Operation(
            summary = "Switch to a branch, or to a tag for review (kind: TAG); a read-only session's view moves, nothing on disk")
    public Dtos.Branches switchTo(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.SwitchBranch aBody, HttpServletRequest aRequest)
        throws IOException
    {
        requireName(aBody.name());
        Workspace.requireBranchName(aBody.name());
        access.switchTo(aUser, aRequest, aBody.target(), aBody.branch(), aBody.head());
        return branches(aUser, aRequest);
    }


    /**
     * {@code POST /api/branches/delete}: deletes a local branch of the editor's workspace that
     * holds nothing unpushed, with its tracking configuration; answers the branches afterwards. It
     * does not check the client's {@code {branch, head}}. A read-only session owns no branch — its
     * switches make none — and is refused.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY}; 400 {@code BAD_REQUEST} for a missing or invalid name; 409
     *             {@code CURRENT_BRANCH} for the checked-out branch; 404 {@code NOT_FOUND} without
     *             such a local branch; 409 {@code UNPUSHED}; 503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/branches/delete")
    @Operation(
            summary = "Delete a local branch that holds nothing unpushed (a merged, pruned branch)")
    public Dtos.Branches delete(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.DeleteBranch aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        requireName(aBody.name());
        access.dropBranch(aUser, aRequest, aBody.name());
        return branches(aUser, aRequest);
    }


    /**
     * {@code POST /api/commit}: stages every saved change under the editable trees and commits it
     * with the stripped {@code message} as the session user, hooks off; answers the commit, the
     * branch and HEAD.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY}; 400 {@code BAD_REQUEST} for a missing or blank message;
     *             409 {@code STALE}; 409 {@code DEFAULT_BRANCH}; 409 {@code NOTHING_TO_COMMIT}; 503
     *             {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/commit")
    @Operation(
            summary = "Stage every saved change under the editable trees and commit it (hooks off)")
    public Dtos.Committed commit(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.Commit aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        if (aBody.message() == null || aBody.message().isBlank())
        {
            throw Errors.badRequest("a commit message is required");
        }
        return access.change(aUser, aRequest, aBody.branch(), aBody.head(), (ws, c) ->
        {
            CommitInfo commit = ws.commit(aBody.message().strip(), aUser.name(), aUser.email());
            return new Dtos.Committed(commit, ws.currentBranch(), ws.head().name());
        });
    }


    /**
     * {@code POST /api/discard}: discards every uncommitted change under the editable trees
     * (tracked files restored from HEAD, new ones deleted) when {@code paths} equals the current
     * set of changed paths; answers the discarded changes, the branch and HEAD.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY}; 400 {@code BAD_REQUEST} without {@code paths}; 409
     *             {@code STALE} when branch or HEAD moved on, or with the current {@code paths}
     *             when the confirmed set is not the current one; 400 {@code BAD_PATH} on a symlink
     *             or an escape; 503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/discard")
    @Operation(
            summary = "Discard every saved, uncommitted change under the editable trees: restore tracked files from HEAD, delete new ones (the confirmed paths must be the current ones)")
    public Dtos.Discarded discard(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.Discard aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        List<String> paths = aBody.paths();
        if (paths == null)
        {
            throw Errors.badRequest("the confirmed paths are required");
        }
        return access.change(aUser, aRequest, aBody.branch(), aBody.head(), (ws, c) ->
        {
            List<ChangedFile> discarded = ws.discard(paths);
            return new Dtos.Discarded(discarded, ws.currentBranch(), ws.head().name());
        });
    }


    /**
     * {@code POST /api/push}: pushes the current branch, never forced, and answers the push outcome
     * with the forge's create-pull-request link against the default branch. Afterwards the shared
     * store is fetched on the pusher's token, so reviewers see the pushed commits at once (a
     * failure of that fetch is logged, the push stands).
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY}; 409 {@code STALE}; 409 {@code DEFAULT_BRANCH}; 409
     *             {@code NON_FAST_FORWARD}; 502 {@code FORGE_UNAVAILABLE} on a transport failure;
     *             503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/push")
    @Operation(
            summary = "Push the current branch, never forced; answers the create-pull-request link")
    public Dtos.Pushed push(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.Expect aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        Dtos.Pushed pushed = access.change(aUser, aRequest, aBody.branch(), aBody.head(), (ws, c) ->
        {
            PushOutcome out = ws.push(c.git());
            return new Dtos.Pushed(out,
                    forge.pullRequestUrl(repository, ws.defaultBranch(), out.branch()));
        });
        // outside the workspace's lock: the store learns the pushed commits now
        access.afterPush(aRequest);
        return pushed;
    }


    /**
     * {@code POST /api/branches/update-from-default}: fetches and merges the remote default branch
     * into the current branch; a conflict or failure resets to the pre-merge HEAD. Answers the
     * merge outcome, the branch and HEAD.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY}; 409 {@code STALE}; 409 {@code DEFAULT_BRANCH} on the
     *             default branch; 409 {@code DIRTY_TREE}; 409 {@code MERGE_CONFLICT}; 502
     *             {@code FORGE_UNAVAILABLE} when the fetch fails in transport; 503
     *             {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/branches/update-from-default")
    @Operation(
            summary = "Fetch and merge the remote default branch into the current branch (clean tree; conflicts abort)")
    public Dtos.Updated updateFromDefault(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.Expect aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        return access.change(aUser, aRequest, aBody.branch(), aBody.head(), (ws, c) ->
        {
            MergeOutcome out = ws.updateFrom(ws.defaultBranch(), access.fetcher(aRequest));
            return new Dtos.Updated(out, ws.currentBranch(), ws.head().name());
        });
    }


    /**
     * {@code POST /api/branches/update-from-remote}: fetches and merges the remote counterpart of
     * the current branch into it (after a non-fast-forward push); a conflict or failure resets to
     * the pre-merge HEAD. Answers the merge outcome, the branch and HEAD.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY}; 409 {@code STALE}; 409 {@code DEFAULT_BRANCH} on the
     *             default branch; 409 {@code DIRTY_TREE}; 404 {@code NOT_FOUND} without a remote
     *             counterpart; 409 {@code MERGE_CONFLICT}; 502 {@code FORGE_UNAVAILABLE} when the
     *             fetch fails in transport; 503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the workspace cannot be read or written
     */
    @PostMapping("/branches/update-from-remote")
    @Operation(
            summary = "Fetch and merge the remote counterpart of the current branch (after a non-fast-forward push)")
    public Dtos.Updated updateFromRemote(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.Expect aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        return access.change(aUser, aRequest, aBody.branch(), aBody.head(), (ws, c) ->
        {
            MergeOutcome out = ws.updateFrom(ws.currentBranch(), access.fetcher(aRequest));
            return new Dtos.Updated(out, ws.currentBranch(), ws.head().name());
        });
    }


    private static void requireName(String aName)
    {
        if (aName == null || aName.isBlank())
        {
            throw Errors.badRequest("a branch name is required");
        }
    }

}
