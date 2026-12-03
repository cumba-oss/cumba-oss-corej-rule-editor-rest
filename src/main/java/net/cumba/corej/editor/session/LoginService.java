package net.cumba.corej.editor.session;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.config.RepositoryCoordinates;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.forge.ForgeCredentials;
import net.cumba.corej.editor.forge.ForgeUser;
import net.cumba.corej.editor.forge.RepositoryAccess;
import net.cumba.corej.editor.git.EvictionTombstones;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.git.StoreState;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Service;

/**
 * Login and logout (§5.1.2–5.1.5). The probe: {@code GET /user} → identity; {@code GET /repos/…} →
 * {@code pull} or refused; the upload-pack advertisement with the user's own token — the git-level
 * proof that the token can READ, at every login (PLAN-bugfix-rule-editor-no-storage-for-readonly
 * 3.3: the API flag alone describes the role, and readers share one object store); {@code push} AND
 * a successful receive-pack advertisement → edit mode (review M4), else read-only. Then the shared
 * store is refreshed when it is older than {@code editor.shared-store.max-age}, the session id
 * rotated, the CSRF token rotated (security review INFO: {@code changeSessionId} keeps the
 * attributes, the pre-login token among them), the session lifetime raised from the short pre-login
 * one to {@code server.servlet.session.timeout} (security review L2), the token and the session's
 * view stored as transient session attributes, the principal saved in the security context, and the
 * session counted as a live one of its user and mode ({@link ActiveSessions}) — admitted by the
 * session limits before any of that, its victims ended after it
 * (PLAN-feature-rule-editor-session-limits). A user whose workspace the server removed (a
 * tombstone, {@link EvictionTombstones}) continues on the branch that workspace was on, when the
 * forge still has it.
 *
 * <p>
 * ⛔ A login creates NO workspace: a user without write access never costs the server a clone (the
 * bug this class had — every login cloned the whole repository, read-only users included).
 * </p>
 */
@Service
public class LoginService
{

    public static final String ROLE_EDIT = "ROLE_EDIT";

    public static final String ROLE_READ = "ROLE_READ";

    private final ForgeClient forge;

    private final RepositoryCoordinates repository;

    private final EditorProperties properties;

    private final SharedStore store;

    private final ActiveSessions sessions;

    private final EvictionTombstones tombstones;

    private final InstantSource clock;

    private final SecurityContextRepository contexts;

    private final CsrfTokenRepository csrfTokens;

    private final Duration sessionTimeout;

    private final Duration readOnlySessionTimeout;

    private final SecurityContextHolderStrategy holder = SecurityContextHolder
            .getContextHolderStrategy();

    /**
     * Creates the service over the injected forge client, editor settings (the repository and its
     * configured default branch), shared store, live-session count, workspace tombstones, clock,
     * security-context and CSRF token stores, and the post-login session lifetime
     * {@code server.servlet.session.timeout} (default eight hours) — of a read-only session
     * {@code editor.limits.read-only-session-timeout} when that is set (SL-Q5).
     *
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    public LoginService(ForgeClient aForge, EditorProperties aProperties, SharedStore aStore,
            ActiveSessions aSessions, EvictionTombstones aTombstones, InstantSource aClock,
            SecurityContextRepository aContexts, CsrfTokenRepository aCsrfTokens,
            @Value("${server.servlet.session.timeout:8h}") Duration aSessionTimeout)
    {
        forge = aForge;
        repository = aProperties.coordinates();
        properties = aProperties;
        store = aStore;
        sessions = aSessions;
        tombstones = aTombstones;
        clock = aClock;
        contexts = aContexts;
        csrfTokens = aCsrfTokens;
        sessionTimeout = aSessionTimeout;
        readOnlySessionTimeout = aProperties.getLimits()
                .effectiveReadOnlySessionTimeout(aSessionTimeout);
    }


    /**
     * Probes the forge, refreshes the shared store when it is stale and establishes the session,
     * looking at the default branch.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             401 {@code FORGE_REFUSED} when the token is bad, cannot read the repository by
     *             the API's account, or is refused by the git endpoint; 502
     *             {@code FORGE_UNAVAILABLE} when the forge did not answer, the store's first fetch
     *             failed, or the repository lacks the default branch; 503 {@code WORKSPACE_BUSY}
     *             when a running fetch of the store did not end in time; 503 {@code SESSIONS_FULL}
     *             when the session limits refuse the login ({@link ActiveSessions#admit})
     */
    public SessionUser login(ForgeCredentials aCredentials, HttpServletRequest aRequest,
            HttpServletResponse aResponse)
    {
        ForgeUser user = forge.user(aCredentials);
        RepositoryAccess access = forge.repository(aCredentials, repository);
        if (!access.pull())
        {
            throw Errors.forgeRefused(
                    "the token cannot read " + repository.owner() + "/" + repository.name());
        }
        // what the probe covers is what the store held BEFORE it was sent: content that arrives
        // while the forge answers is not credited to this probe (the first read re-probes)
        StoreState covered = store.state().orElse(null);
        switch (forge.canUploadPack(aCredentials, repository))
        {
        case REFUSED -> throw Errors.forgeRefused("the forge's git endpoint refused the token for "
                + repository.owner() + "/" + repository.name());
        case UNAVAILABLE -> throw Errors
                .forgeUnavailable("the forge's git endpoint did not answer the read probe");
        case ALLOWED ->
        {
            // the token can fetch: go on
        }
        }
        SessionView view = new SessionView(RefKey.branch(defaultBranchOf(access)),
                new SessionView.Probed(covered, clock.instant()), access.privateRepository());
        boolean write = access.push() && forge.canReceivePack(aCredentials, repository);
        String defaultBranch = view.ref().name();
        SessionUser principal = new SessionUser(user.id(), user.login(), user.name(), user.email(),
                write ? AccessMode.EDIT : AccessMode.READ_ONLY, defaultBranch);

        SessionCredentials credentials = new SessionCredentials(aCredentials);
        // the store first: a failed first fetch leaves no half-established session behind
        StoreState state = store.refresh(view.fetchCredentials(credentials),
                properties.getSharedStore().getMaxAge());
        if (state.ref(view.ref()).isEmpty())
        {
            throw Errors.forgeUnavailable("the repository has no branch '" + defaultBranch + "'");
        }
        // a removed workspace's AUTHOR continues where that workspace was, never silently
        // elsewhere. A read-only session owns no workspace and writes nothing: its view stays
        if (write)
        {
            tombstones.read(user.id()).map(t -> RefKey.branch(t.branch()))
                    .filter(branch -> state.ref(branch).isPresent()).ifPresent(view::moveTo);
        }

        HttpSession existing = aRequest.getSession(false);
        // the session limits: decided and reserved before the session is established, so a
        // refusal (503 SESSIONS_FULL) leaves the request's session exactly as it was
        ActiveSessions.Admission admission = sessions.admit(user.id(), principal.mode(), existing);
        boolean established = false;
        try
        {
            if (existing != null)
            {
                aRequest.changeSessionId();
            }
            HttpSession session = aRequest.getSession(true);
            Duration lifetime = write ? sessionTimeout : readOnlySessionTimeout;
            session.setMaxInactiveInterval((int) Math.min(Integer.MAX_VALUE, lifetime.toSeconds()));
            // a token the client saw before the login is worthless after it: the SPA re-fetches
            csrfTokens.saveToken(null, aRequest, aResponse);
            session.setAttribute(SessionCredentials.ATTRIBUTE, credentials);
            session.setAttribute(SessionView.ATTRIBUTE, view);
            Authentication auth = UsernamePasswordAuthenticationToken.authenticated(principal, null,
                    List.of(new SimpleGrantedAuthority(write ? ROLE_EDIT : ROLE_READ)));
            SecurityContext context = holder.createEmptyContext();
            context.setAuthentication(auth);
            holder.setContext(context);
            contexts.saveContext(context, aRequest, aResponse);
            admission.establish(session);
            established = true;
        }
        finally
        {
            if (!established)
            {
                // the login failed after its admission: free the slot, restore the victims
                admission.release();
            }
        }
        // only now, and outside the registry's lock: the sessions this login ends
        admission.evictVictims();
        return principal;
    }


    private String defaultBranchOf(RepositoryAccess aAccess)
    {
        return properties.getRepository().configuredDefaultBranch().orElse(aAccess.defaultBranch());
    }


    /** Invalidates the session (drops the token) and clears the security context. */
    public void logout(HttpServletRequest aRequest, HttpServletResponse aResponse)
    {
        SecurityContextLogoutHandler handler = new SecurityContextLogoutHandler();
        handler.setSecurityContextRepository(contexts);
        handler.logout(aRequest, aResponse, holder.getContext().getAuthentication());
    }


    /** The session's credentials; 401 when the session carries none. */
    public static SessionCredentials credentials(HttpServletRequest aRequest)
    {
        HttpSession session = aRequest.getSession(false);
        Object c = session == null ? null : session.getAttribute(SessionCredentials.ATTRIBUTE);
        if (c instanceof SessionCredentials sc)
        {
            return sc;
        }
        throw Errors.unauthenticated("no login in this session");
    }
}
