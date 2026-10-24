package net.cumba.corej.editor.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/** The fake forge itself: what it records must be what the client sent, at the address it bound. */
class FakeForgeServerTest
{

    @Test
    void recordedHeadersAreLookedUpCaseInsensitively() throws IOException, InterruptedException
    {
        // RS9: the JDK normalises names (Content-type, X-csrf-token) and Map.copyOf lost the
        // case-insensitive lookup, so header("Content-Type") silently answered ""
        try (FakeForgeServer server = new FakeForgeServer();
                HttpClient client = HttpClient.newHttpClient())
        {
            server.on("/api/v1/x", 200, "{}");
            client.send(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/x"))
                    .header("Content-Type", "application/json").header("X-CSRF-TOKEN", "t0k")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                    HttpResponse.BodyHandlers.discarding());
            FakeForgeServer.Seen seen = server.seen().get(0);
            assertEquals("application/json", seen.header("Content-Type"));
            assertEquals("application/json", seen.header("content-type"));
            assertEquals("t0k", seen.header("X-CSRF-TOKEN"));
            assertEquals("", seen.header("X-Absent"));
        }
    }


    @Test
    void theBaseUrlNamesTheBoundAddress() throws IOException
    {
        // RS10: baseUrl() hard-coded 127.0.0.1 although the server binds the loopback address,
        // which is ::1 under java.net.preferIPv6Addresses=true
        byte[] v6 = new byte[16];
        v6[15] = 1;
        assertEquals("http://127.0.0.1:8080",
                FakeForgeServer.baseUrl(new InetSocketAddress(InetAddress.getByAddress(new byte[]
                {
                        127, 0, 0, 1
                }), 8080)));
        assertEquals("http://[0:0:0:0:0:0:0:1]:8080",
                FakeForgeServer.baseUrl(new InetSocketAddress(InetAddress.getByAddress(v6), 8080)));
        try (FakeForgeServer server = new FakeForgeServer())
        {
            InetAddress loopback = InetAddress.getLoopbackAddress();
            String host = loopback instanceof Inet6Address ? "[" + loopback.getHostAddress() + "]"
                    : loopback.getHostAddress();
            assertEquals("http://" + host + ":", server.baseUrl().replaceAll("\\d+$", ""));
        }
    }
}
