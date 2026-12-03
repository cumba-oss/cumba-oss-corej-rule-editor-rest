package net.cumba.corej.editor.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Duration;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.forge.ForgeCredentials;
import net.cumba.corej.editor.git.EvictionTombstones;
import net.cumba.corej.editor.run.RateLimiter;
import net.cumba.corej.editor.session.LoginService;
import net.cumba.corej.editor.session.SessionCredentials;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.web.dto.Dtos;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Login with a forge token, the session's identity, the CSRF token, logout (§5.1). A session the
 * CSRF endpoint creates before any login lives {@code editor.limits.pre-login-session-timeout}
 * (security review L2: an unauthenticated client cannot pile up 8-hour sessions); logins are
 * limited per client ({@code editor.limits.logins-per-minute}, security review L9: each one costs
 * the forge two or three requests of up to 20 s).
 */
@RestController
@RequestMapping("/api/session")
@Tag(name = "session", description = "Login, identity, CSRF, logout")
public class SessionController
{

    private final LoginService logins;

    private final EvictionTombstones tombstones;

    private final RateLimiter loginLimit;

    private final int loginsPerMinute;

    private final int preLoginSeconds;

    private final ClientAddress clients;

    /**
     * Creates the controller over the injected login service, workspace tombstones and
     * client-address keying; the login limit per client and minute and the pre-login session
     * lifetime (at least one second) come from {@code editor.limits}.
     */
    public SessionController(LoginService aLogins, EvictionTombstones aTombstones,
            EditorProperties aProperties, ClientAddress aClients)
    {
        logins = aLogins;
        tombstones = aTombstones;
        loginsPerMinute = aProperties.getLimits().getLoginsPerMinute();
        loginLimit = new RateLimiter(loginsPerMinute, Duration.ofMinutes(1));
        preLoginSeconds = (int) Math.clamp(
                aProperties.getLimits().getPreLoginSessionTimeout().toSeconds(), 1L,
                Integer.MAX_VALUE);
        clients = aClients;
    }


    /**
     * {@code GET /api/session/csrf}, open to everyone: the CSRF header name, parameter name and
     * token. Reading the token creates the session when there is none; a session without a login is
     * cut to {@code editor.limits.pre-login-session-timeout}.
     *
     * @throws EditorException
     *             500 {@code CSRF_INACTIVE} when CSRF protection is not active (a server
     *             misconfiguration)
     */
    @GetMapping("/csrf")
    @Operation(summary = "The CSRF token to send as X-CSRF-TOKEN on every mutating request, "
            + "the login included; re-fetch after login and after logout")
    public Dtos.CsrfInfo csrf(HttpServletRequest aRequest)
    {
        Object attr = aRequest.getAttribute(CsrfToken.class.getName());
        if (!(attr instanceof CsrfToken token))
        {
            throw Errors.csrfInactive();
        }
        // reading the token stores it, creating the session: short-lived until a login
        Dtos.CsrfInfo info = new Dtos.CsrfInfo(token.getHeaderName(), token.getParameterName(),
                token.getToken());
        HttpSession session = aRequest.getSession(false);
        if (session != null && session.getAttribute(SessionCredentials.ATTRIBUTE) == null)
        {
            session.setMaxInactiveInterval(preLoginSeconds);
        }
        return info;
    }


    /**
     * {@code POST /api/session/login}: probes the forge with {@code login} and {@code token} (both
     * stripped), opens the session (edit mode needs push rights and a pushable token, else
     * read-only) and rotates the session id and the CSRF token; answers the session's identity and
     * mode, with the notice of a workspace the server removed, when there is one. No workspace is
     * made: an editor's appears with their first write.
     *
     * @throws EditorException
     *             429 {@code RATE_LIMITED} beyond {@code editor.limits.logins-per-minute} per
     *             client (0 or less: no limit); 400 {@code BAD_REQUEST} for a missing or blank
     *             login or token; 401 {@code FORGE_REFUSED}; 502 {@code FORGE_UNAVAILABLE}; 503
     *             {@code SESSIONS_FULL} when the session limits refuse it
     *             (PLAN-feature-rule-editor-session-limits; a session they end answers
     *             {@code 401 SESSION_EVICTED} once, with its {@code mode} and {@code reason})
     */
    @PostMapping("/login")
    @Operation(summary = "Probe the forge with a personal access token and open a session; "
            + "the token decides the mode (edit needs push rights AND a pushable token); "
            + "429 RATE_LIMITED beyond the per-client login limit; 503 SESSIONS_FULL when the "
            + "session limits refuse it (a session they end answers 401 SESSION_EVICTED once, "
            + "with its mode and reason); rotates the CSRF token")
    public Dtos.SessionInfo login(@RequestBody Dtos.LoginRequest aRequest, HttpServletRequest aHttp,
            HttpServletResponse aResponse)
    {
        if (loginsPerMinute > 0 && !loginLimit.tryAcquire(clients.key(aHttp)))
        {
            throw new EditorException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "logins are limited to " + loginsPerMinute + " per minute per client");
        }
        if (aRequest.login() == null || aRequest.token() == null || aRequest.login().isBlank()
                || aRequest.token().isBlank())
        {
            throw Errors.badRequest("login and token are required");
        }
        SessionUser user = logins.login(
                new ForgeCredentials(aRequest.login().strip(), aRequest.token().strip()), aHttp,
                aResponse);
        return info(user);
    }


    /**
     * {@code GET /api/session}: the session user's id, login, name, email, mode and default branch,
     * and — until it is dismissed or the user writes again — the {@code notice} of a workspace of
     * theirs the server removed: the branch it was on (where the session continues), when and why
     * it went, and the unsaved work that was lost with it.
     *
     * @throws EditorException
     *             401 {@code UNAUTHENTICATED} without a session
     */
    @GetMapping
    @Operation(summary = "The current session's identity and mode (401 without a session)")
    public Dtos.SessionInfo current(@AuthenticationPrincipal @Nullable SessionUser aUser)
    {
        if (aUser == null)
        {
            throw Errors.unauthenticated("no session");
        }
        return info(aUser);
    }


    /**
     * {@code POST /api/session/logout}: drops the session and the token it holds; answers 204.
     */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Drop the session and its token")
    public void logout(HttpServletRequest aHttp, HttpServletResponse aResponse)
    {
        logins.logout(aHttp, aResponse);
    }


    /**
     * {@code POST /api/session/notice/dismiss}: the user has read the notice of their removed
     * workspace; it is dropped, and with it the refusal of writes stamped for another branch
     * ({@code 409 WORKSPACE_EVICTED}). Answers 204, with or without a notice.
     *
     * @throws EditorException
     *             401 {@code UNAUTHENTICATED} without a session
     * @throws IOException
     *             when the notice cannot be removed
     */
    @PostMapping("/notice/dismiss")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Dismiss the notice of a workspace the server removed")
    public void dismissNotice(@AuthenticationPrincipal @Nullable SessionUser aUser)
        throws IOException
    {
        if (aUser == null)
        {
            throw Errors.unauthenticated("no session");
        }
        tombstones.dismiss(aUser.id());
    }


    private Dtos.SessionInfo info(SessionUser aUser)
    {
        // an author's notice: a read-only session has no workspace to have lost (a user whose
        // old per-login clone the retention removed is not told about a workspace they never used)
        Dtos.WorkspaceNotice notice = aUser.canWrite()
                ? tombstones.read(aUser.id())
                        .map(t -> new Dtos.WorkspaceNotice(t.branch(), t.head(), t.at().toString(),
                                t.reason(), t.lostBranches(), t.lostUncommitted()))
                        .orElse(null)
                : null;
        return new Dtos.SessionInfo(aUser.id(), aUser.login(), aUser.name(), aUser.email(),
                aUser.mode(), aUser.defaultBranch(), notice);
    }
}
