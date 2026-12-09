package net.cumba.corej.editor.forge;

import net.cumba.corej.editor.config.RepositoryCoordinates;

/**
 * The forge behind the bound repository, as the login probe needs it (§5.1.3): who the token
 * belongs to, what it may do with the repository, and — decided by the TOKEN, not the role (review
 * M4) — whether it can push. Implemented over {@code java.net.http} for Gitea and GitHub; tests use
 * a fake.
 *
 * <p>
 * Failures are reported as {@code EditorException}s: {@code FORGE_REFUSED} (401) when the token is
 * bad or cannot read the repository — Gitea answers no access with 404, never 401 (measured
 * 2026-10-06) — and {@code FORGE_UNAVAILABLE} (502) when the forge did not answer usably.
 * </p>
 */
public interface ForgeClient
{

    /** {@code GET /user}: the token's owner. */
    ForgeUser user(ForgeCredentials aCredentials);


    /** {@code GET /repos/{owner}/{repo}}: the user's permissions and the default branch. */
    RepositoryAccess repository(ForgeCredentials aCredentials, RepositoryCoordinates aRepository);


    /**
     * The receive-pack advertisement probe:
     * {@code GET <clone-url>/info/refs?service=git-receive-pack} with the token as basic auth. 200
     * means the token can push (edit mode); Gitea answers 403 for a read token (measured
     * 2026-10-06). No ref is updated.
     */
    boolean canReceivePack(ForgeCredentials aCredentials, RepositoryCoordinates aRepository);

    /**
     * What a git-level read probe found. Only a DEFINITIVE answer refuses a token; a forge that
     * cannot answer says nothing about it.
     */
    enum Probe
    {
        /** The forge served the advertisement: the token can fetch the repository. */
        ALLOWED,
        /** 401, 403 or 404: the token cannot fetch it (any more). */
        REFUSED,
        /**
         * 5xx, 429, a redirect (3xx), any other status, a timeout or an I/O failure: no answer
         * either way. A redirect says nothing about the token: the session keeps what its last
         * ALLOWED probe covered, then 502 {@code FORGE_UNAVAILABLE}. The redirect's
         * {@code Location} is logged at INFO.
         */
        UNAVAILABLE
    }

    /**
     * The upload-pack advertisement probe, the git-level twin of {@link #canReceivePack}:
     * {@code GET <clone-url>/info/refs?service=git-upload-pack} with the token as basic auth. It is
     * what authorises READING (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.3): the API's
     * {@code pull} flag describes the user's role, and readers share one object store, so each
     * session proves with its own token — at login and again before newer content — that the forge
     * would let it fetch. Measured 2026-11-19: Gitea answers a missing or bad token 401 and an
     * invisible repository 404; GitHub answers a bad token 401 even for a public repository. Never
     * throws: an unreachable forge is {@link Probe#UNAVAILABLE}.
     */
    Probe canUploadPack(ForgeCredentials aCredentials, RepositoryCoordinates aRepository);

    /**
     * What the anonymous-visibility probe found. Only a DEFINITIVE answer moves the anonymous read
     * mode: a forge that cannot answer says nothing about the repository
     * (PLAN-feature-rule-editor-anonymous-read-ui.md ANR-C9).
     */
    enum Visibility
    {
        /**
         * 200 with the {@code Content-Type} {@code application/x-git-upload-pack-advertisement}
         * (case and parameters ignored): the forge served the advertisement without credentials —
         * the repository is public.
         */
        PUBLIC,
        /**
         * 401, 403, 404 or a redirect (3xx): the repository is not anonymously readable at the
         * configured URL — it is private, gone, or it moved or was renamed (redirects are never
         * followed).
         */
        NOT_PUBLIC,
        /**
         * A 200 of any other content type (an SSO or captive-portal page), 5xx, 429, any other
         * status, a timeout or an I/O failure: no answer either way.
         */
        UNKNOWN
    }

    /**
     * The anonymous-visibility probe for the optional anonymous read mode (§5.1.6):
     * {@code GET <clone-url>/info/refs?service=git-upload-pack} with no credentials. A probe reads
     * the ref advertisement only; it never fetches. Never throws: an unreachable forge is
     * {@link Visibility#UNKNOWN}. Every answer but {@link Visibility#PUBLIC} is logged at INFO with
     * the HTTP status and, for a redirect, its {@code Location}.
     */
    Visibility anonymousVisibility(RepositoryCoordinates aRepository);


    /** The forge's "create pull request" page for a pushed branch (§5.2). */
    String pullRequestUrl(RepositoryCoordinates aRepository, String aDefaultBranch, String aBranch);
}
