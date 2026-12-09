package net.cumba.corej.editor.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import net.cumba.corej.editor.config.RepositoryCoordinates;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.testing.FakeForgeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Gitea client against a fake server answering what the live Gitea answered on 2026-10-06
 * (phase 0): an empty {@code full_name}, {@code permissions} with {@code push:false} for a read
 * token, 404 for an invisible repository, and 403 on the receive-pack advertisement for a read
 * token. The write-token side (200) is what the owner's test tokens will confirm later (§8.4).
 */
class GiteaClientTest
{

    private static final ForgeCredentials CREDS = new ForgeCredentials("mw", "t0k3n");

    private FakeForgeServer server;

    private GiteaClient client;

    private RepositoryCoordinates repo;

    @BeforeEach
    void start() throws IOException
    {
        server = new FakeForgeServer();
        client = new GiteaClient(server.baseUrl() + "/api/v1/");
        repo = RepositoryCoordinates.parse(server.baseUrl() + "/acme/rules.git", true, false);
    }


    @AfterEach
    void stop()
    {
        server.close();
    }


    @Test
    void userFallsBackToTheLoginWhenFullNameIsEmpty()
    {
        server.on("/api/v1/user", 200,
                "{\"id\":8,\"login\":\"mw\",\"full_name\":\"\",\"email\":\"mw@example.test\"}");
        ForgeUser u = client.user(CREDS);
        assertEquals(8, u.id());
        assertEquals("mw", u.login());
        assertEquals("mw", u.name(), "an empty full_name falls back to the login");
        assertEquals("mw@example.test", u.email());
        FakeForgeServer.Seen seen = server.seen().get(0);
        assertEquals("token t0k3n", seen.header("Authorization"));
        assertEquals("GET", seen.method());
    }


    @Test
    void userWithoutEmailGetsANoreplyAddress()
    {
        server.on("/api/v1/user", 200, "{\"id\":8,\"login\":\"mw\",\"full_name\":\"M W\"}");
        ForgeUser u = client.user(CREDS);
        assertEquals("M W", u.name());
        assertEquals("mw@noreply.127.0.0.1", u.email());
    }


    @Test
    void repositoryReportsPermissionsAndDefaultBranch()
    {
        server.on("/api/v1/repos/acme/rules", 200, "{\"default_branch\":\"main\",\"private\":true,"
                + "\"permissions\":{\"admin\":false,\"push\":false,\"pull\":true}}");
        RepositoryAccess a = client.repository(CREDS, repo);
        assertTrue(a.pull());
        assertFalse(a.push());
        assertEquals("main", a.defaultBranch());
        assertTrue(a.privateRepository());
    }


    @Test
    void invisibleRepositoryIs404AndReadsAsRefused()
    {
        server.on("/api/v1/repos/acme/rules", 404, "{\"message\":\"not found\"}");
        EditorException e = assertThrows(EditorException.class,
                () -> client.repository(CREDS, repo));
        assertEquals("FORGE_REFUSED", e.code());
        assertEquals(401, e.status().value());
    }


    @Test
    void badTokenIs401AndReadsAsRefused()
    {
        server.on("/api/v1/user", 401, "{\"message\":\"token is required\"}");
        assertEquals("FORGE_REFUSED",
                assertThrows(EditorException.class, () -> client.user(CREDS)).code());
    }


    @Test
    void serverErrorsAndNonJsonAreUnavailable()
    {
        server.on("/api/v1/user", 500, "boom");
        assertEquals("FORGE_UNAVAILABLE",
                assertThrows(EditorException.class, () -> client.user(CREDS)).code());
        server.on("/api/v1/user", 200, "<html>");
        assertEquals("FORGE_UNAVAILABLE",
                assertThrows(EditorException.class, () -> client.user(CREDS)).code());
        server.on("/api/v1/user", 200, "{\"login\":\"mw\"}");
        assertEquals("FORGE_UNAVAILABLE",
                assertThrows(EditorException.class, () -> client.user(CREDS)).code(),
                "no numeric id");
    }


    @Test
    void receivePackProbeIsTrueOnlyFor200AndSendsBasicAuth()
    {
        String path = "/acme/rules.git/info/refs?service=git-receive-pack";
        server.on(path, 403, "");
        assertFalse(client.canReceivePack(CREDS, repo), "403: a read token");
        assertEquals(CREDS.basicAuthorization(), server.seen().get(0).header("Authorization"));
        assertEquals("Basic bXc6dDBrM24=", CREDS.basicAuthorization());
        server.on(path, 200, "001f# service=git-receive-pack\n0000");
        assertTrue(client.canReceivePack(CREDS, repo), "200: a write token");
        server.on(path, 401, "");
        assertFalse(client.canReceivePack(CREDS, repo));
    }


    @Test
    void uploadPackProbeRefusesOnlyOnADefinitiveAnswerAndSendsBasicAuth() throws IOException
    {
        // PLAN-bugfix-rule-editor-no-storage-for-readonly 3.3: the read probe has THREE outcomes.
        // Only 401 / 403 / 404 refuse a token (measured 2026-11-19: Gitea answers a bad token 401
        // and an invisible repository 404); anything else says nothing about it.
        String path = "/acme/rules.git/info/refs?service=git-upload-pack";
        server.on(path, 200, "001e# service=git-upload-pack\n0000",
                FakeForgeServer.UPLOAD_PACK_ADVERTISEMENT);
        assertEquals(ForgeClient.Probe.ALLOWED, client.canUploadPack(CREDS, repo));
        assertEquals(CREDS.basicAuthorization(), server.seen().get(0).header("Authorization"),
                "the session's own token");
        for (int refused : new int[]
        {
                401, 403, 404
        })
        {
            server.on(path, refused, "");
            assertEquals(ForgeClient.Probe.REFUSED, client.canUploadPack(CREDS, repo),
                    "HTTP " + refused);
        }
        for (int noAnswer : new int[]
        {
                500, 502, 503, 429, 302, 400
        })
        {
            server.on(path, noAnswer, "");
            assertEquals(ForgeClient.Probe.UNAVAILABLE, client.canUploadPack(CREDS, repo),
                    "HTTP " + noAnswer + " is no verdict on the token");
        }
        // and a forge that is not there at all: never an exception, never a refusal
        String base;
        try (FakeForgeServer gone = new FakeForgeServer())
        {
            base = gone.baseUrl();
        }
        assertEquals(ForgeClient.Probe.UNAVAILABLE, new GiteaClient(base + "/api/v1")
                .canUploadPack(CREDS, RepositoryCoordinates.parse(base + "/a/b.git", true, false)));
    }


    @Test
    void anonymousProbeIsPublicOnlyFor200WithoutAuth()
    {
        String path = "/acme/rules.git/info/refs?service=git-upload-pack";
        server.on(path, 200, "001e# service=git-upload-pack\n0000",
                FakeForgeServer.UPLOAD_PACK_ADVERTISEMENT);
        assertEquals(ForgeClient.Visibility.PUBLIC, client.anonymousVisibility(repo));
        assertEquals("", server.seen().get(0).header("Authorization"));
    }


    @Test
    void anonymousProbeAnswersThreeWays()
    {
        // ANR-C9: only a definitive answer moves the anonymous mode
        String path = "/acme/rules.git/info/refs?service=git-upload-pack";
        for (int notPublic : new int[]
        {
                401, 403, 404, 301, 302, 307, 308
        })
        {
            server.on(path, notPublic, "");
            assertEquals(ForgeClient.Visibility.NOT_PUBLIC, client.anonymousVisibility(repo),
                    "HTTP " + notPublic + ": not readable at the configured URL (never followed)");
        }
        for (int noAnswer : new int[]
        {
                429, 500, 502, 503, 504, 400, 201
        })
        {
            server.on(path, noAnswer, "");
            assertEquals(ForgeClient.Visibility.UNKNOWN, client.anonymousVisibility(repo),
                    "HTTP " + noAnswer + " is no verdict on the repository");
        }
        assertEquals(ForgeClient.Visibility.NOT_PUBLIC, HttpForgeClient.visibility(300, ""));
        assertEquals(ForgeClient.Visibility.NOT_PUBLIC, HttpForgeClient.visibility(399, ""));
        assertEquals(ForgeClient.Visibility.UNKNOWN, HttpForgeClient.visibility(299, ""));
        assertEquals(ForgeClient.Visibility.UNKNOWN, HttpForgeClient.visibility(400, ""));
    }


    @Test
    void anonymousProbeIsPublicOnlyForTheAdvertisementContentType()
    {
        // review RV-ANR-CR L2: an SSO or captive-portal page answers 200 too - no verdict
        String path = "/acme/rules.git/info/refs?service=git-upload-pack";
        server.on(path, 200, "<html>sign in</html>", "text/html; charset=utf-8");
        assertEquals(ForgeClient.Visibility.UNKNOWN, client.anonymousVisibility(repo));
        server.on(path, 200, "001e# service=git-upload-pack\n0000",
                "Application/X-Git-Upload-Pack-Advertisement ; charset=utf-8");
        assertEquals(ForgeClient.Visibility.PUBLIC, client.anonymousVisibility(repo),
                "media type compared case-insensitively, parameters ignored");
        assertEquals(ForgeClient.Visibility.UNKNOWN, HttpForgeClient.visibility(200, ""));
        assertEquals(ForgeClient.Visibility.UNKNOWN,
                HttpForgeClient.visibility(200, "application/x-git-upload-pack-advertisementx"));
        assertEquals(ForgeClient.Visibility.PUBLIC,
                HttpForgeClient.visibility(200, FakeForgeServer.UPLOAD_PACK_ADVERTISEMENT));
    }


    @Test
    void aLoggedRedirectLocationCarriesNoCredentialOrQuery()
    {
        String path = "/acme/rules.git/info/refs?service=git-upload-pack";
        server.on(path, x ->
        {
            x.getResponseHeaders().add("Location",
                    "https://u:secret@sso.example.test/login?token=abc#f");
            return new FakeForgeServer.Reply(302, "");
        });
        assertEquals(ForgeClient.Visibility.NOT_PUBLIC, client.anonymousVisibility(repo));
        assertEquals(ForgeClient.Probe.UNAVAILABLE, client.canUploadPack(CREDS, repo),
                "a redirect says nothing about the token");
        assertEquals("https://sso.example.test/login",
                HttpForgeClient.safeUrl("https://u:secret@sso.example.test/login?token=abc#f"));
        assertEquals("/moved/rules.git", HttpForgeClient.safeUrl("/moved/rules.git?x=1"));
        assertEquals("(unparseable)", HttpForgeClient.safeUrl("http://bad host/ x"));
    }


    @Test
    void anUnreachableForgeIsAnUnknownVisibility() throws IOException
    {
        String base;
        try (FakeForgeServer gone = new FakeForgeServer())
        {
            base = gone.baseUrl();
        }
        GiteaClient c = new GiteaClient(base + "/api/v1");
        assertEquals(ForgeClient.Visibility.UNKNOWN,
                c.anonymousVisibility(RepositoryCoordinates.parse(base + "/a/b.git", true, false)),
                "no answer, not \"private\": the mode keeps serving (ANR-F5)");
        assertEquals("FORGE_UNAVAILABLE",
                assertThrows(EditorException.class, () -> c.user(CREDS)).code());
    }


    @Test
    void pullRequestUrlIsTheCompareView()
    {
        RepositoryCoordinates r = RepositoryCoordinates
                .parse("https://forge.example.test/cumba/cumba-corej-rules.git");
        assertEquals("https://forge.example.test/cumba/cumba-corej-rules/compare/main...fix-x",
                client.pullRequestUrl(r, "main", "fix-x"));
    }


    @Test
    void credentialsNeverPrintTheToken()
    {
        assertFalse(CREDS.toString().contains("t0k3n"), CREDS.toString());
        assertEquals("ForgeCredentials[login=mw, token=***]", CREDS.toString(),
                "the login stays readable in a log line");
        assertThrows(IllegalArgumentException.class, () -> new ForgeCredentials("mw", " "));
        assertThrows(IllegalArgumentException.class, () -> new GiteaClient(" "));
    }


    @Test
    void aRedirectIsNoAnswer()
    {
        // only 2xx is a document; a 3xx is never followed and never parsed
        server.on("/api/v1/user", 300, "{\"id\":8,\"login\":\"mw\"}");
        assertEquals("FORGE_UNAVAILABLE",
                assertThrows(EditorException.class, () -> client.user(CREDS)).code());
    }


    @Test
    void aTrailingSlashOnTheCloneUrlIsDroppedForTheProbes()
    {
        RepositoryCoordinates slashed = RepositoryCoordinates
                .parse(server.baseUrl() + "/acme/rules.git/", true, false);
        server.on("/acme/rules.git/info/refs?service=git-upload-pack", 200,
                "001e# service=git-upload-pack\n0000", FakeForgeServer.UPLOAD_PACK_ADVERTISEMENT);
        assertEquals(ForgeClient.Visibility.PUBLIC, client.anonymousVisibility(slashed));
        assertEquals("/acme/rules.git/info/refs?service=git-upload-pack",
                server.seen().get(0).path());
    }


    @Test
    void anInterruptedCallIsUnavailableAndKeepsTheInterrupt() throws IOException
    {
        // a forge that accepts the connection and never answers: the call waits until interrupted
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()))
        {
            GiteaClient c = new GiteaClient(
                    "http://127.0.0.1:" + silent.getLocalPort() + "/api/v1");
            EditorException e;
            boolean stillInterrupted;
            Thread.currentThread().interrupt();
            try
            {
                e = assertThrows(EditorException.class, () -> c.user(CREDS));
            }
            finally
            {
                stillInterrupted = Thread.interrupted();
            }
            assertTrue(stillInterrupted, "the interrupt is restored for the caller");
            assertEquals("FORGE_UNAVAILABLE", e.code());
            assertTrue(e.getMessage().contains("was interrupted"), e.getMessage());
        }
    }
}
