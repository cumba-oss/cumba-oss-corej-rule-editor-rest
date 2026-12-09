package net.cumba.corej.editor.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.session.EvictedSessions;
import net.cumba.corej.editor.session.LoginService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * The session-cookie security chain (§5.1.4, review L1):
 * <ul>
 * <li>CSRF on with the session-bound token repository; the SPA fetches the token from
 * {@code GET /api/session/csrf} and sends it as {@code X-CSRF-TOKEN} on every mutating request, the
 * login POST included;</li>
 * <li>no form login, no basic auth, no Spring logout endpoint: {@code POST /api/session/login} and
 * {@code /logout} are the editor's own;</li>
 * <li>no session before it is needed; the login rotates the id;</li>
 * <li>an unauthenticated API call answers 401 as an RFC 9457 problem ({@code UNAUTHENTICATED}),
 * never a redirect — {@code SESSION_EVICTED} (with the evicted session's {@code mode} and the
 * {@code reason}) once for a client whose session the session limits ended
 * (PLAN-feature-rule-editor-session-limits SLM-C4), {@code ANONYMOUS_READ_OFF} for a read while the
 * anonymous mode is configured but serves nothing right now; a CSRF failure 403
 * ({@code CSRF});</li>
 * <li>the read endpoints — the engine's buffer-in POSTs included — are served to a session, and to
 * nobody else unless the instance serves the anonymous snapshot right now (§5.1.6). That is decided
 * HERE, before a body is read (security review M2: an unauthenticated POST was deserialised in full
 * before the endpoint answered 401); everything else under {@code /api} needs a session;</li>
 * <li>the CSRF token is rotated by the login ({@link LoginService}), so a token seen before the
 * login is worthless after it;</li>
 * <li>CORS only for the origins in {@code editor.cors.allowed-origins} (§4.2, the
 * sibling-subdomains shape), with credentials and the CSRF header; with the list empty — the
 * default, the same-origin shapes — a cross-origin request is refused and no
 * {@code Access-Control-Allow-Origin} header is ever written.</li>
 * </ul>
 * Cookie flags ({@code HttpOnly; Secure; SameSite=Lax}) and {@code persistent=false} are
 * {@code server.servlet.session.*} in {@code application.yaml}.
 */
@Configuration
public class SecurityConfig
{

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The endpoints a session — or, when it is served, the anonymous snapshot — may read. */
    static final String[] READ_GETS =
    {
            "/api/explorer", "/api/search", "/api/files", "/api/files/content", "/api/scenarios",
            "/api/related", "/api/engine/functions", "/api/engine/cdt-directives",
            "/api/engine/schema", "/api/engine/ct", "/api/packages", "/api/status"
    };

    /** The login; open, and never answered with a session-limit tombstone. */
    static final String LOGIN_PATH = "/api/session/login";

    /**
     * The engine's read-only POSTs: a buffer in, an analysis / a grid / a verdict out; and the
     * package export, which reads the view and writes nothing (PLAN-feature-rule-editor-packaging
     * PK-C7: an anonymous caller exports the snapshot on the anonymous pool, like a run).
     */
    static final String[] READ_POSTS =
    {
            "/api/analyse", "/api/cdt/parse", "/api/cdt/splice", "/api/cdt/expectations",
            "/api/run", "/api/packages/export"
    };

    /**
     * The read endpoints as ONE method-aware matcher — {@code GET} of {@link #READ_GETS},
     * {@code POST} of {@link #READ_POSTS} — used both by the access rules and by the entry point's
     * choice of {@code ANONYMOUS_READ_OFF}, so the two cannot drift
     * (PLAN-feature-rule-editor-anonymous-read-ui.md ANR-C8).
     */
    static final RequestMatcher READ_REQUESTS = readRequests();

    private static RequestMatcher readRequests()
    {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        List<RequestMatcher> matchers = new ArrayList<>();
        for (String path : READ_GETS)
        {
            matchers.add(paths.matcher(HttpMethod.GET, path));
        }
        for (String path : READ_POSTS)
        {
            matchers.add(paths.matcher(HttpMethod.POST, path));
        }
        return new OrRequestMatcher(matchers);
    }


    /**
     * Keeps the security context in the HTTP session, so a login authenticates the session's later
     * requests.
     */
    @Bean
    public SecurityContextRepository securityContextRepository()
    {
        return new HttpSessionSecurityContextRepository();
    }


    /** The session-bound CSRF token store; the login rotates the token through it. */
    @Bean
    public CsrfTokenRepository csrfTokenRepository()
    {
        return new HttpSessionCsrfTokenRepository();
    }


    /**
     * Grants a read to a signed-in session, or to anyone while the anonymous snapshot is served
     * (security review M2). Evaluated per request: anonymous mode switches off when the repository
     * turns private and on again when it is public again (§5.1.6), and this gate follows at once.
     */
    static AuthorizationManager<RequestAuthorizationContext> readers(AnonymousClone aAnonymous)
    {
        AuthenticationTrustResolver trust = new AuthenticationTrustResolverImpl();
        return (authentication, context) -> new AuthorizationDecision(
                trust.isAuthenticated(authentication.get()) || aAnonymous.available());
    }


    /**
     * The CORS policy from {@code editor.cors.allowed-origins}: exact origins only (no patterns),
     * credentials on (the session cookie), the CSRF header allowed, the export's headers exposed
     * and the API's methods. An empty list registers a configuration that matches nothing, so
     * Spring Security's CORS filter refuses every cross-origin request. Not a bean: Spring MVC's
     * {@code HandlerMappingIntrospector} is a {@code CorsConfigurationSource} too, and a second one
     * makes the by-type injection ambiguous.
     */
    static CorsConfigurationSource corsConfigurationSource(EditorProperties aProperties)
    {
        var cors = new CorsConfiguration();
        cors.setAllowedOrigins(List.copyOf(aProperties.getCors().getAllowedOrigins()));
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Content-Type", "X-CSRF-TOKEN"));
        // the package export's file name and summary, readable by a sibling-origin SPA
        cors.setExposedHeaders(List.of("Content-Disposition", "X-Export-Report"));
        cors.setAllowCredentials(true);
        cors.setMaxAge(3600L);
        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", cors);
        return source;
    }


    /**
     * The editor's single filter chain: session-bound CSRF, the {@code editor.cors.allowed-origins}
     * CORS policy, the session-stored security context, session-id rotation on login, no form
     * login, basic auth or logout endpoint, and no HSTS header (the TLS proxy owns it). Access:
     * {@code /api/info}, {@code /api/session/csrf}, the OpenAPI document and Swagger UI GETs and
     * {@code POST /api/session/login} are open; {@code READ_GETS} / {@code READ_POSTS} need a
     * session or the served anonymous snapshot ({@link #READ_REQUESTS}); every other
     * {@code /api/**} needs a session; anything else is open. Refusals answer
     * {@code application/problem+json}: 401 {@code UNAUTHENTICATED} ({@code SESSION_EVICTED} once
     * for a session the session limits ended, {@code ANONYMOUS_READ_OFF} for a read while the
     * anonymous mode is configured but serves nothing), 403 {@code CSRF} for a missing or invalid
     * token, 403 {@code FORBIDDEN} otherwise.
     *
     * @param aHttp
     *            the builder being configured
     * @param aContexts
     *            where the security context is stored
     * @param aCsrfTokens
     *            the CSRF token store
     * @param aProperties
     *            the editor settings supplying the CORS origins
     * @param aAnonymous
     *            the anonymous snapshot whose availability opens the reads
     * @param aEvicted
     *            the tombstones of the sessions the session limits ended
     * @return the built chain
     * @throws Exception
     *             as {@code HttpSecurity} configuration and {@code build()} declare
     */
    @Bean
    public SecurityFilterChain editorSecurity(HttpSecurity aHttp,
            SecurityContextRepository aContexts, CsrfTokenRepository aCsrfTokens,
            EditorProperties aProperties, AnonymousClone aAnonymous, EvictedSessions aEvicted)
        throws Exception
    {
        AuthorizationManager<RequestAuthorizationContext> readers = readers(aAnonymous);
        aHttp.csrf(c -> c.csrfTokenRepository(aCsrfTokens))
                .cors(c -> c.configurationSource(corsConfigurationSource(aProperties)))
                .securityContext(sc -> sc.securityContextRepository(aContexts))
                // The TLS proxy owns HSTS (README, DOCKER.md): behind a trusted proxy the
                // forwarded request is secure, and the default writer would add it here too.
                .headers(h -> h.httpStrictTransportSecurity(HeadersConfigurer.HstsConfig::disable))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                        .sessionFixation().changeSessionId())
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable).logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(
                                (req, resp, ex) -> unauthenticated(req, resp, aEvicted, aAnonymous))
                        .accessDeniedHandler(deniedHandler(aEvicted)))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/api/info", "/api/session/csrf",
                                "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html",
                                "/swagger-ui/**")
                        .permitAll().requestMatchers(HttpMethod.POST, LOGIN_PATH).permitAll()
                        // Reads: a session, or the anonymous snapshot while it is served —
                        // decided before the body is read; CSRF still applies to the POSTs.
                        .requestMatchers(READ_REQUESTS).access(readers).requestMatchers("/api/**")
                        .authenticated().anyRequest().permitAll());
        return aHttp.build();
    }


    /**
     * The authentication entry point's answer: {@code 401 SESSION_EVICTED} once when the request's
     * session id is the tombstone of a session the session limits ended (SLM-C4) — the tombstone is
     * taken, so the next call answers {@code UNAUTHENTICATED} — else {@code 401 ANONYMOUS_READ_OFF}
     * for a read endpoint ({@link #READ_REQUESTS}) while the anonymous mode is configured — such a
     * read reaches the entry point only because the mode served nothing when it was authorised, so
     * the answer does not ask again (ANR-C8) — else {@code 401 UNAUTHENTICATED} — also for a read
     * while the mode is not configured, and for every session-only endpoint. Only a request that
     * needs a session reaches it: the {@code permitAll} paths and an anonymous read never do, so a
     * stale cookie never blocks the re-login (RV-Q42-Q43 M1).
     */
    static void unauthenticated(HttpServletRequest aRequest, HttpServletResponse aResponse,
            EvictedSessions aEvicted, AnonymousClone aAnonymous)
        throws IOException
    {
        Optional<EvictedSessions.Eviction> eviction = aEvicted
                .take(aRequest.getRequestedSessionId());
        if (eviction.isPresent())
        {
            evicted(aResponse, eviction.get());
        }
        else if (READ_REQUESTS.matches(aRequest) && aAnonymous.configured())
        {
            // an anonymous read reaches the entry point only because the readers' check denied it
            // (the mode served nothing then); asking available() again would only race a
            // concurrent re-enable into a misleading UNAUTHENTICATED (review RV-ANR-CR L1)
            EditorException off = Errors.anonymousReadOff();
            problem(aResponse, off.status(), off.code(), String.valueOf(off.getMessage()));
        }
        else
        {
            problem(aResponse, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "log in first: POST /api/session/login");
        }
    }


    private static void evicted(HttpServletResponse aResponse, EvictedSessions.Eviction aEviction)
        throws IOException
    {
        String why = aEviction.reason() == EvictedSessions.Reason.USER_LIMIT
                ? "you opened more sessions than one user may hold at once"
                : "it was idle when another author logged in at the server's limit of edit "
                        + "sessions";
        problem(aResponse, HttpStatus.UNAUTHORIZED, "SESSION_EVICTED",
                "the server ended this session: " + why + ". Log in again to continue",
                Map.of("mode", aEviction.mode().name(), "reason", aEviction.reason().name()));
    }


    /**
     * The 403s: {@code CSRF} for a missing or invalid token, {@code FORBIDDEN} otherwise. A CSRF
     * failure of a client whose session the session limits ended — its cached token belonged to
     * that session, so its first mutating request fails here, before the entry point (Q42 T2, lane
     * 1 M1) — answers {@code 401 SESSION_EVICTED} once instead; never on the login itself, so a
     * stale cookie never blocks the re-login (RV-Q42-Q43 M1).
     */
    private static AccessDeniedHandler deniedHandler(EvictedSessions aEvicted)
    {
        return (req, resp, ex) ->
        {
            if (ex instanceof CsrfException)
            {
                Optional<EvictedSessions.Eviction> eviction = isLogin(req) ? Optional.empty()
                        : aEvicted.take(req.getRequestedSessionId());
                if (eviction.isPresent())
                {
                    evicted(resp, eviction.get());
                }
                else
                {
                    problem(resp, HttpStatus.FORBIDDEN, "CSRF",
                            "missing or invalid CSRF token: GET /api/session/csrf and send it as "
                                    + "X-CSRF-TOKEN");
                }
            }
            else
            {
                // the 403 a rule refusing a LOGGED-IN user (roles, per-workspace rights,
                // @PreAuthorize) reaches, so such a refusal never reads as a CSRF failure
                problem(resp, HttpStatus.FORBIDDEN, "FORBIDDEN", String.valueOf(ex.getMessage()));
            }
        };
    }


    private static boolean isLogin(HttpServletRequest aRequest)
    {
        String path = aRequest.getRequestURI().substring(aRequest.getContextPath().length());
        return LOGIN_PATH.equals(path);
    }


    private static void problem(HttpServletResponse aResponse, HttpStatus aStatus, String aCode,
            String aDetail)
        throws IOException
    {
        problem(aResponse, aStatus, aCode, aDetail, Map.of());
    }


    private static void problem(HttpServletResponse aResponse, HttpStatus aStatus, String aCode,
            String aDetail, Map<String, String> aExtra)
        throws IOException
    {
        aResponse.setStatus(aStatus.value());
        aResponse.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        aResponse.setCharacterEncoding(StandardCharsets.UTF_8.name());
        var body = JSON.createObjectNode();
        body.put("type", "about:blank");
        body.put("title", aStatus.getReasonPhrase());
        body.put("status", aStatus.value());
        body.put("detail", aDetail);
        body.put("code", aCode);
        aExtra.forEach(body::put);
        aResponse.getWriter().write(JSON.writeValueAsString(body));
    }
}
