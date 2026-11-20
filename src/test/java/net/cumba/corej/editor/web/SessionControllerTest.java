package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.git.EvictionTombstones;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.session.ActiveSessions;
import net.cumba.corej.editor.session.LoginService;
import net.cumba.corej.editor.testing.FakeForge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

/** The session endpoints outside the security chain: what a misconfigured server answers. */
class SessionControllerTest
{

    @TempDir
    Path tmp;

    @Test
    void inactiveCsrfProtectionIsAServerFaultNotAnUnavailableForge() throws IOException
    {
        // RS5: without a CsrfToken request attribute csrf() answered 502 FORGE_UNAVAILABLE —
        // the forge is not down, the server is misconfigured
        EditorProperties props = new EditorProperties();
        props.getRepository().setUrl("https://forge.example.test/acme/rules.git");
        props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
        EvictionTombstones tombstones = new EvictionTombstones(props);
        LoginService logins = new LoginService(new FakeForge(), props, new SharedStore(props),
                new ActiveSessions(), tombstones, InstantSource.system(),
                new HttpSessionSecurityContextRepository(), new HttpSessionCsrfTokenRepository(),
                Duration.ofHours(8));
        SessionController controller = new SessionController(logins, tombstones, props,
                new ClientAddress(props));
        MockHttpServletRequest noToken = new MockHttpServletRequest("GET", "/api/session/csrf");
        EditorException e = assertThrows(EditorException.class, () -> controller.csrf(noToken));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, e.status());
        assertEquals("CSRF_INACTIVE", e.code());
    }
}
