package net.cumba.corej.editor.testing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * A JDK {@link HttpServer} playing a forge's API and its git smart-HTTP endpoints: each path is
 * answered by a function of the exchange, and every request is recorded (method, path, headers) so
 * a test can assert what the client sent.
 */
public final class FakeForgeServer implements AutoCloseable
{

    /** One answer, with the {@code Content-Type} it is served as. */
    public record Reply(int status, String body, String contentType)
    {

        /** An answer served as {@code application/json}. */
        public Reply(int aStatus, String aBody)
        {
            this(aStatus, aBody, "application/json");
        }
    }

    /** The media type a git smart-HTTP server serves the upload-pack advertisement as. */
    public static final String UPLOAD_PACK_ADVERTISEMENT = "application/x-git-upload-pack-advertisement";

    /** One recorded request. */
    public record Seen(String method, String path, Map<String, List<String>> headers)
    {

        /**
         * The first value of the header {@code aName}, else the empty string. The lookup ignores
         * case, as HTTP header names do (the JDK server normalises them, {@code Content-type}).
         */
        public String header(String aName)
        {
            List<String> v = headers.get(aName);
            return v == null || v.isEmpty() ? "" : v.get(0);
        }
    }

    private final HttpServer server;

    private final Map<String, Function<HttpExchange, Reply>> routes = new ConcurrentHashMap<>();

    private final List<Seen> seen = new ArrayList<>();

    /**
     * Starts the server on an ephemeral port of the loopback address; every path is 404 until
     * routed. {@link #close()} stops it.
     *
     * @throws IOException
     *             when the server cannot bind
     */
    public FakeForgeServer() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }


    /** {@code http://<bound loopback address>:<port>}, an IPv6 literal bracketed. */
    public String baseUrl()
    {
        return baseUrl(server.getAddress());
    }


    /** The base URL of a server bound to {@code aAddress}. */
    static String baseUrl(InetSocketAddress aAddress)
    {
        InetAddress host = aAddress.getAddress();
        String literal = host instanceof Inet6Address ? "[" + host.getHostAddress() + "]"
                : host.getHostAddress();
        return "http://" + literal + ":" + aAddress.getPort();
    }


    /** Routes an exact path (query string included) to a constant reply. */
    public FakeForgeServer on(String aPathAndQuery, int aStatus, String aBody)
    {
        routes.put(aPathAndQuery, x -> new Reply(aStatus, aBody));
        return this;
    }


    /** Routes an exact path (query string included) to a constant reply of a content type. */
    public FakeForgeServer on(String aPathAndQuery, int aStatus, String aBody, String aContentType)
    {
        routes.put(aPathAndQuery, x -> new Reply(aStatus, aBody, aContentType));
        return this;
    }


    /** Routes an exact path to a function of the exchange (to inspect headers). */
    public FakeForgeServer on(String aPathAndQuery, Function<HttpExchange, Reply> aReply)
    {
        routes.put(aPathAndQuery, aReply);
        return this;
    }


    public synchronized List<Seen> seen()
    {
        return List.copyOf(seen);
    }


    private void handle(HttpExchange aExchange) throws IOException
    {
        String path = aExchange.getRequestURI().getPath();
        String query = aExchange.getRequestURI().getRawQuery();
        String key = query == null ? path : path + "?" + query;
        synchronized (this)
        {
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            aExchange.getRequestHeaders().forEach((k, v) -> headers.put(k, List.copyOf(v)));
            seen.add(new Seen(aExchange.getRequestMethod(), key,
                    Collections.unmodifiableMap(headers)));
        }
        Function<HttpExchange, Reply> route = routes.get(key);
        Reply reply = route == null ? new Reply(404, "{\"message\":\"not found\"}")
                : route.apply(aExchange);
        byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
        aExchange.getResponseHeaders().add("Content-Type", reply.contentType());
        aExchange.sendResponseHeaders(reply.status(), body.length);
        try (OutputStream out = aExchange.getResponseBody())
        {
            out.write(body);
        }
    }


    @Override
    public void close()
    {
        server.stop(0);
    }
}
