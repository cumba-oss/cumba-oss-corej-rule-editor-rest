package net.cumba.corej.editor.error;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * The editor's error vocabulary: one factory per {@code code}, so a controller test can assert the
 * code and the SPA can switch on it. Every mutating rule of PLAN-rule-editor §5.8 answers through
 * one of these.
 */
public final class Errors
{

    private Errors()
    {
    }


    /** 401 — no session, and anonymous read is not available for this instance. */
    public static EditorException unauthenticated(String aMessage)
    {
        return new EditorException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", aMessage);
    }


    /**
     * 401 {@code ANONYMOUS_READ_OFF} — a request without a session to a read endpoint while the
     * anonymous read mode is configured ({@code editor.anonymous.enabled}) but serves nothing right
     * now: the repository is not public (any more), or no snapshot could be fetched yet
     * (PLAN-feature-rule-editor-anonymous-read-ui.md ANR-C8). The client tells "the mode went off"
     * from "this needs a login" ({@code UNAUTHENTICATED}) without a second request.
     */
    public static EditorException anonymousReadOff()
    {
        return new EditorException(HttpStatus.UNAUTHORIZED, "ANONYMOUS_READ_OFF",
                "this instance serves no anonymous reading right now; log in first: "
                        + "POST /api/session/login");
    }


    /** 401 — the forge refused the token, or it cannot read the configured repository. */
    public static EditorException forgeRefused(String aMessage)
    {
        return new EditorException(HttpStatus.UNAUTHORIZED, "FORGE_REFUSED", aMessage);
    }


    /** 502 — the forge API or the git remote did not answer usably. */
    public static EditorException forgeUnavailable(String aMessage)
    {
        return new EditorException(HttpStatus.BAD_GATEWAY, "FORGE_UNAVAILABLE", aMessage);
    }


    /** 403 — a read-only session called a mutating endpoint (§5.8.1). */
    public static EditorException readOnly()
    {
        return new EditorException(HttpStatus.FORBIDDEN, "READ_ONLY",
                "this session's token can read the repository but not write it: "
                        + "save, commit and push are refused");
    }


    /** 400 — a repository path outside the allow-list, or malformed (§5.8.2). */
    public static EditorException badPath(String aPath, String aWhy)
    {
        return new EditorException(HttpStatus.BAD_REQUEST, "BAD_PATH",
                "path '" + aPath + "' refused: " + aWhy, Map.of("path", aPath));
    }


    /** 400 — a malformed request that is not a path problem. */
    public static EditorException badRequest(String aMessage)
    {
        return new EditorException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", aMessage);
    }


    /** 404 — the file, branch or rule does not exist. */
    public static EditorException notFound(String aWhat)
    {
        return new EditorException(HttpStatus.NOT_FOUND, "NOT_FOUND", aWhat + " not found");
    }


    /**
     * 409 — the request's {@code {branch, head, blob}} no longer describes the workspace (§5.8.4).
     * The details carry the current branch and HEAD so the UI can reload.
     */
    public static EditorException stale(String aWhat, String aBranch, String aHead)
    {
        return new EditorException(HttpStatus.CONFLICT, "STALE",
                "stale request: " + aWhat + " changed since the client read it",
                Map.of("branch", aBranch, "head", aHead));
    }


    /**
     * 409 — a discard named other files than the workspace's uncommitted ones (another tab saved or
     * committed since the user confirmed). The details carry the current {@code paths}, branch and
     * HEAD, so the UI can ask again.
     */
    public static EditorException staleChanges(List<String> aPaths, String aBranch, String aHead)
    {
        return new EditorException(HttpStatus.CONFLICT, "STALE",
                "stale request: the uncommitted files changed since the client listed them",
                Map.of("paths", List.copyOf(aPaths), "branch", aBranch, "head", aHead));
    }


    /** 409 — a branch switch or update needs a clean working tree (§5.2). */
    public static EditorException dirtyTree(List<String> aPaths)
    {
        return new EditorException(HttpStatus.CONFLICT, "DIRTY_TREE",
                "the working tree has uncommitted changes: commit or discard them first",
                Map.of("paths", List.copyOf(aPaths)));
    }


    /** 409 — writes, commits and pushes on the default branch are refused (§5.2, review M2). */
    public static EditorException defaultBranch(String aBranch)
    {
        return new EditorException(HttpStatus.CONFLICT, "DEFAULT_BRANCH",
                "'" + aBranch + "' is the default branch: changes reach it only through a "
                        + "pull request, so create a branch first",
                Map.of("branch", aBranch));
    }


    /** 409 — the remote branch moved on; the push is reported, never forced (§5.2). */
    public static EditorException nonFastForward(String aBranch)
    {
        return new EditorException(HttpStatus.CONFLICT, "NON_FAST_FORWARD",
                "the remote '" + aBranch + "' has commits this workspace lacks: "
                        + "update from the remote branch, then push again",
                Map.of("branch", aBranch));
    }


    /** 409 — the merge conflicted and was aborted by resetting to the pre-merge HEAD (§5.2). */
    public static EditorException mergeConflict(String aRef, List<String> aPaths, String aHead)
    {
        return new EditorException(HttpStatus.CONFLICT, "MERGE_CONFLICT",
                "merging '" + aRef + "' conflicts; the workspace was reset to its pre-merge "
                        + "HEAD (conflict resolution is not supported in this version)",
                Map.of("ref", aRef, "paths", List.copyOf(aPaths), "head", aHead));
    }


    /** 409 — nothing is staged for a commit. */
    public static EditorException nothingToCommit()
    {
        return new EditorException(HttpStatus.CONFLICT, "NOTHING_TO_COMMIT",
                "no saved changes to commit");
    }


    /** 409 — the branch already exists locally or on the remote. */
    public static EditorException branchExists(String aBranch)
    {
        return new EditorException(HttpStatus.CONFLICT, "BRANCH_EXISTS",
                "branch '" + aBranch + "' already exists", Map.of("branch", aBranch));
    }


    /** 409 — deleting a branch that still holds unpushed work. */
    public static EditorException unpushed(String aBranch)
    {
        return new EditorException(HttpStatus.CONFLICT, "UNPUSHED",
                "branch '" + aBranch + "' has commits the remote lacks; push them first",
                Map.of("branch", aBranch));
    }


    /** 409 — the current branch cannot be deleted. */
    public static EditorException currentBranch(String aBranch)
    {
        return new EditorException(HttpStatus.CONFLICT, "CURRENT_BRANCH",
                "'" + aBranch + "' is checked out; switch to another branch first",
                Map.of("branch", aBranch));
    }


    /**
     * 500 — CSRF protection is not active, so no token can be handed out: a server
     * misconfiguration, never the forge being down.
     */
    public static EditorException csrfInactive()
    {
        return new EditorException(HttpStatus.INTERNAL_SERVER_ERROR, "CSRF_INACTIVE",
                "CSRF protection is not active on this server");
    }


    /**
     * 500 — the retention sweep retired the session's workspace twice while the request waited for
     * it: a server fault, not a busy workspace to retry.
     */
    public static EditorException workspaceRetired()
    {
        return new EditorException(HttpStatus.INTERNAL_SERVER_ERROR, "WORKSPACE_RETIRED",
                "the workspace was removed twice while this request waited for it");
    }


    /**
     * 409 — a write while the session looks at a tag (PLAN-bugfix-rule-editor-no-storage-for-
     * readonly 3.4): a tag is reviewable like a branch and never writable.
     */
    public static EditorException tagView(String aTag)
    {
        return new EditorException(HttpStatus.CONFLICT, "TAG_VIEW",
                "Tags are read-only. Create a branch to change this content.", Map.of("tag", aTag));
    }


    /**
     * 409 — a new rule's id that the view already has (a check file, a docs sidecar or a scenario
     * directory) or that the client holds open in an unsaved tab
     * (PLAN-feature-rule-editor-add-rule-action 3.2).
     */
    public static EditorException ruleExists(String aId, String aWhere)
    {
        return new EditorException(HttpStatus.CONFLICT, "RULE_EXISTS",
                "A rule " + aId + " exists: " + aWhere + ".", Map.of("id", aId));
    }


    /**
     * 400 — a package the editor cannot produce (PLAN-feature-rule-editor-packaging PK-C5): an
     * export the corpus build would refuse, or a {@code package-standards.json} entry the packaging
     * cannot load. The details carry {@code aProblems} as the list "problems" (each with a code, a
     * rule id, a file and a message) and whatever else {@code aDetails} adds.
     */
    public static EditorException packageInvalid(String aMessage, List<?> aProblems,
            Map<String, Object> aDetails)
    {
        Map<String, Object> details = new java.util.LinkedHashMap<>(aDetails);
        details.put("problems", List.copyOf(aProblems));
        return new EditorException(HttpStatus.BAD_REQUEST, "PACKAGE_INVALID", aMessage, details);
    }


    /**
     * 409 — a package created by the wizard that exists already: a rule of the view names its
     * {@code (family, standard, version)} (or another triple stored under the same file name).
     */
    public static EditorException packageExists(String aFile, String aFamily, String aStandard,
            String aVersion)
    {
        return new EditorException(HttpStatus.CONFLICT, "PACKAGE_EXISTS",
                "The package " + aFile + " exists: a rule of family " + aFamily + " names ("
                        + aStandard + ", " + aVersion + "). Add rules to it instead.",
                Map.of("file", aFile));
    }


    /**
     * 503 — an export's worker did not finish: it ran past the run timeout, out of its heap, was
     * interrupted by a server shutdown or failed. The {@code reason} is the worker's stop code
     * ({@code TIMEOUT}, {@code WORKER_FAILED}, {@code TOO_LARGE}, {@code INTERRUPTED}).
     */
    public static EditorException exportAborted(String aReason, String aMessage)
    {
        return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, "EXPORT_ABORTED", aMessage,
                Map.of("reason", aReason));
    }


    /**
     * 503 — a fetch into the shared store did not end within
     * {@code editor.limits.workspace-lock-wait}: the request waited for it instead of fetching a
     * second time, and gave up. The same code as a busy workspace, since the remedy is the same.
     */
    public static EditorException storeBusy()
    {
        return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, "WORKSPACE_BUSY",
                "the repository is being fetched from the forge for another request — try again "
                        + "shortly");
    }


    /**
     * 503 — a workspace is being opened, published, removed or — another author's — created for
     * longer than {@code editor.limits.workspace-lock-wait}.
     */
    public static EditorException workspaceBusy(String aMessage)
    {
        return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, "WORKSPACE_BUSY", aMessage);
    }


    /**
     * 503 — the cap on author workspaces is reached and none can be evicted
     * (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4, RO-Q3): refused before anything was
     * written, so the edits stay in the browser tab.
     *
     * @param aMaxCount
     *            {@code editor.workspace.max-count}; 0 when only the byte budget is set
     * @param aMaxBytes
     *            {@code editor.workspace.max-bytes}; 0 when off
     */
    public static EditorException workspaceCapacity(int aMaxCount, long aMaxBytes)
    {
        String most = aMaxCount > 0 ? "the most author workspaces it allows (" + aMaxCount + ")"
                : "as many bytes of author workspaces as it allows (" + aMaxBytes + ")";
        return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, "WORKSPACE_CAPACITY",
                "The server holds " + most + ", and every one holds unsaved or unpushed work or "
                        + "is in use. Your edits are kept in this tab; try again later or ask the "
                        + "administrator.",
                Map.of("maxCount", aMaxCount, "maxBytes", aMaxBytes));
    }


    /**
     * 503 — a login refused by the session limits (PLAN-feature-rule-editor-session-limits SLM-C6):
     * the server already holds the most logged-in sessions of the mode it allows — for edit, none
     * of them idle long enough to be evicted. No {@code Retry-After}: a slot frees at an unknown
     * time.
     *
     * @param aMode
     *            the mode the login asked for, {@code EDIT} or {@code READ_ONLY}
     * @param aLimit
     *            the limit met
     */
    public static EditorException sessionsFull(String aMode, int aLimit)
    {
        String what = "EDIT".equals(aMode)
                ? "edit sessions (" + aLimit
                        + "), and none has been idle long enough to be ended for yours"
                : "read-only sessions (" + aLimit + ")";
        return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, "SESSIONS_FULL",
                "The server holds the most " + what + ". Try again later or ask the administrator.",
                Map.of("mode", aMode, "limit", aLimit));
    }


    /**
     * 401 {@code SESSION_EVICTED} — a login on a session that another login's admission has just
     * chosen as its victim and is ending (PLAN-feature-rule-editor-session-limits, T2 fold): the
     * client logs in again on a fresh session. The entry point's 401 for a request of an ended
     * session is written by {@code SecurityConfig}.
     */
    public static EditorException sessionEvicted(String aMode, String aReason)
    {
        return new EditorException(HttpStatus.UNAUTHORIZED, "SESSION_EVICTED",
                "the server is ending this session at its session limit; log in again",
                Map.of("mode", aMode, "reason", aReason));
    }


    /**
     * 503 {@code SESSIONS_FULL} — the user's own sessions fill {@code max-sessions-per-user} and
     * none can be ended for the new one (every other one is itself still logging in).
     */
    public static EditorException userSessionsFull(String aMode, int aLimit)
    {
        return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, "SESSIONS_FULL",
                "You already hold the most sessions one user may (" + aLimit
                        + "), and each is still logging in. Try again shortly.",
                Map.of("mode", aMode, "limit", aLimit, "scope", "USER"));
    }


    /**
     * 409 — the server removed this user's workspace, and the write is stamped for another branch
     * than the one it was on: refused instead of silently landing elsewhere. The details carry the
     * branch to continue on.
     */
    public static EditorException workspaceEvicted(String aBranch)
    {
        return new EditorException(HttpStatus.CONFLICT, "WORKSPACE_EVICTED",
                "Your workspace was removed by the server. Reload to continue on '" + aBranch
                        + "'; your open tabs are kept.",
                Map.of("branch", aBranch));
    }


    /** 500 — a git operation failed for a reason that is not one of the contract's states. */
    public static EditorException git(String aMessage, Throwable aCause)
    {
        EditorException e = new EditorException(HttpStatus.INTERNAL_SERVER_ERROR, "GIT_FAILED",
                aMessage + ": " + aCause.getMessage());
        e.initCause(aCause);
        return e;
    }
}
