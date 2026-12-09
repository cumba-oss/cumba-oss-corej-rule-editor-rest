package net.cumba.corej.editor.forge;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import net.cumba.corej.editor.config.BuildInfo;
import net.cumba.corej.editor.config.RepositoryCoordinates;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the Gitea and GitHub clients share: one {@link HttpClient}, JSON GETs with the forge's
 * authorization header, and the two git smart-HTTP advertisement probes, which are forge-neutral.
 */
abstract class HttpForgeClient implements ForgeClient
{

    private static final System.Logger LOG = System.getLogger(HttpForgeClient.class.getName());

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /** The media type of a smart-HTTP upload-pack ref advertisement. */
    static final String UPLOAD_PACK_ADVERTISEMENT = "application/x-git-upload-pack-advertisement";

    private static final String USER_AGENT = BuildInfo.ARTIFACT_ID;

    private final HttpClient http;

    private final JsonMapper json = JsonMapper.builder().build();

    private final String apiUrl;

    protected HttpForgeClient(String aApiUrl, HttpClient aHttp)
    {
        String api = aApiUrl.strip();
        if (api.isEmpty())
        {
            throw new IllegalArgumentException("editor.forge.api-url is not set");
        }
        while (api.endsWith("/"))
        {
            api = api.substring(0, api.length() - 1);
        }
        apiUrl = api;
        http = aHttp;
    }


    static HttpClient defaultHttpClient()
    {
        return HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }


    /** The API base without a trailing slash. */
    protected final String apiUrl()
    {
        return apiUrl;
    }


    /** The forge's {@code Authorization} header value for a token. */
    protected abstract String authorization(ForgeCredentials aCredentials);


    /** Extra headers every API request carries (GitHub's Accept / API version). */
    protected Map<String, String> apiHeaders()
    {
        return Map.of();
    }


    /**
     * {@code GET <api>/<path>} as JSON. 2xx → the document; 401 / 403 / 404 → {@code FORGE_REFUSED}
     * (Gitea reports a missing or invisible repository as 404 and never challenges, so all three
     * mean "this token cannot see it"); anything else → {@code FORGE_UNAVAILABLE}.
     */
    protected final JsonNode getJson(ForgeCredentials aCredentials, String aPath)
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(apiUrl + aPath)).GET()
                .timeout(TIMEOUT).header("Authorization", authorization(aCredentials))
                .header("Accept", "application/json").header("User-Agent", USER_AGENT);
        apiHeaders().forEach(b::setHeader);
        HttpResponse<String> r = send(b.build(), "the forge API " + aPath);
        int status = r.statusCode();
        if (status == 401 || status == 403 || status == 404)
        {
            throw Errors.forgeRefused(
                    "the forge refused the token for " + aPath + " (HTTP " + status + ")");
        }
        if (status < 200 || status >= 300)
        {
            throw Errors
                    .forgeUnavailable("the forge API answered HTTP " + status + " for " + aPath);
        }
        try
        {
            return json.readTree(r.body());
        }
        catch (JacksonException e)
        {
            EditorException ex = Errors
                    .forgeUnavailable("the forge API answered non-JSON for " + aPath);
            ex.initCause(e);
            throw ex;
        }
    }


    @Override
    public boolean canReceivePack(ForgeCredentials aCredentials, RepositoryCoordinates aRepository)
    {
        HttpRequest req = HttpRequest.newBuilder(advertisement(aRepository, "git-receive-pack"))
                .GET().timeout(TIMEOUT).header("Authorization", aCredentials.basicAuthorization())
                .header("User-Agent", USER_AGENT).build();
        return send(req, "the receive-pack probe").statusCode() == 200;
    }


    @Override
    public Probe canUploadPack(ForgeCredentials aCredentials, RepositoryCoordinates aRepository)
    {
        HttpRequest req = HttpRequest.newBuilder(advertisement(aRepository, "git-upload-pack"))
                .GET().timeout(TIMEOUT).header("Authorization", aCredentials.basicAuthorization())
                .header("User-Agent", USER_AGENT).build();
        HttpResponse<String> r;
        try
        {
            r = send(req, "the upload-pack probe");
        }
        catch (EditorException e)
        {
            // no answer is not a refusal: the caller keeps the session
            return Probe.UNAVAILABLE;
        }
        int status = r.statusCode();
        if (status == 200)
        {
            return Probe.ALLOWED;
        }
        if (status >= 300 && status < 400)
        {
            // a redirect says nothing about the token; name where it pointed
            LOG.log(System.Logger.Level.INFO,
                    "upload-pack probe of " + aRepository.url() + ": HTTP " + status + location(r)
                            + " (redirect not followed; no verdict on the token)");
        }
        return status == 401 || status == 403 || status == 404 ? Probe.REFUSED : Probe.UNAVAILABLE;
    }


    @Override
    public Visibility anonymousVisibility(RepositoryCoordinates aRepository)
    {
        HttpRequest req = HttpRequest.newBuilder(advertisement(aRepository, "git-upload-pack"))
                .GET().timeout(TIMEOUT).header("User-Agent", USER_AGENT).build();
        HttpResponse<String> r;
        try
        {
            r = send(req, "the anonymous visibility probe");
        }
        catch (EditorException e)
        {
            // an unreachable forge says nothing about the repository: no verdict, not "private"
            LOG.log(System.Logger.Level.INFO, "anonymous visibility probe of " + aRepository.url()
                    + ": no answer (" + e.getMessage() + ") -> " + Visibility.UNKNOWN);
            return Visibility.UNKNOWN;
        }
        String contentType = r.headers().firstValue("Content-Type").orElse("");
        Visibility v = visibility(r.statusCode(), contentType);
        if (v != Visibility.PUBLIC)
        {
            LOG.log(System.Logger.Level.INFO,
                    "anonymous visibility probe of " + aRepository.url() + ": HTTP "
                            + r.statusCode() + location(r)
                            + (r.statusCode() == 200 ? ", Content-Type '" + contentType + "'" : "")
                            + " -> " + v);
        }
        return v;
    }


    /**
     * The anonymous probe's verdict for an HTTP status and its {@code Content-Type} (ANR-C9): 200
     * carrying the upload-pack advertisement media type public — any other 200 (an SSO or
     * captive-portal page) no answer; 401 / 403 / 404 and every 3xx — the client never follows a
     * redirect, and a repository that moved or was renamed no longer lives at the configured URL —
     * not public; anything else no answer.
     */
    static Visibility visibility(int aStatus, String aContentType)
    {
        if (aStatus == 200)
        {
            return isAdvertisement(aContentType) ? Visibility.PUBLIC : Visibility.UNKNOWN;
        }
        if (aStatus == 401 || aStatus == 403 || aStatus == 404 || (aStatus >= 300 && aStatus < 400))
        {
            return Visibility.NOT_PUBLIC;
        }
        return Visibility.UNKNOWN;
    }


    /** Whether a {@code Content-Type} names the advertisement; case ignored, parameters too. */
    static boolean isAdvertisement(String aContentType)
    {
        int semicolon = aContentType.indexOf(';');
        String media = semicolon < 0 ? aContentType : aContentType.substring(0, semicolon);
        return UPLOAD_PACK_ADVERTISEMENT.equals(media.strip().toLowerCase(Locale.ROOT));
    }


    /**
     * {@code ", Location <url>"} for a response that carries one, else {@code ""}. The logged URL
     * drops user-info, query and fragment, so no credential or token a redirect carries reaches the
     * log.
     */
    static String location(HttpResponse<?> aResponse)
    {
        return aResponse.headers().firstValue("Location").map(l -> ", Location " + safeUrl(l))
                .orElse("");
    }


    /** {@code aUrl} without user-info, query and fragment; {@code (unparseable)} if not a URI. */
    static String safeUrl(String aUrl)
    {
        try
        {
            URI u = new URI(aUrl.strip());
            return new URI(u.getScheme(), null, u.getHost(), u.getPort(), u.getPath(), null, null)
                    .toString();
        }
        catch (URISyntaxException e)
        {
            return "(unparseable)";
        }
    }


    private static URI advertisement(RepositoryCoordinates aRepository, String aService)
    {
        String base = aRepository.url();
        while (base.endsWith("/"))
        {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + "/info/refs?service=" + aService);
    }


    private HttpResponse<String> send(HttpRequest aRequest, String aWhat)
    {
        try
        {
            return http.send(aRequest, HttpResponse.BodyHandlers.ofString());
        }
        catch (IOException e)
        {
            EditorException ex = Errors
                    .forgeUnavailable(aWhat + " did not answer: " + e.getMessage());
            ex.initCause(e);
            throw ex;
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            EditorException ex = Errors.forgeUnavailable(aWhat + " was interrupted");
            ex.initCause(e);
            throw ex;
        }
    }


    /** A JSON string field, {@code ""} when absent or null. */
    protected static String text(JsonNode aNode, String aField)
    {
        JsonNode n = aNode.path(aField);
        return n.isNull() || n.isMissingNode() ? "" : n.asString("");
    }
}
