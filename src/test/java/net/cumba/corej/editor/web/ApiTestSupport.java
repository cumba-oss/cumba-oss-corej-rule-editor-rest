package net.cumba.corej.editor.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.editor.forge.ForgeUser;
import net.cumba.corej.editor.forge.RepositoryAccess;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestDirs;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the MVC tests share: a bare remote under a temp root (created once per JVM, lazily, so a
 * {@code @DynamicPropertySource} can point {@code editor.repository.url} at it), the fake forge
 * bean, and the real CSRF-then-login flow of the SPA.
 */
final class ApiTestSupport
{

    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String CSRF_HEADER = "X-CSRF-TOKEN";

    private static Path root;

    private static RemoteRepo remote;

    private static final AtomicInteger CLIENTS = new AtomicInteger();

    private ApiTestSupport()
    {
    }

    /** The fake forge beside the configured one; {@code @Primary} so every injection takes it. */
    @TestConfiguration
    static class Fakes
    {

        @Bean
        @Primary
        FakeForge fakeForge()
        {
            return new FakeForge();
        }
    }

    static synchronized Path root()
    {
        if (root == null)
        {
            try
            {
                // under <basedir>/target, never the cwd (the Pitest minions run in the checkout)
                root = TestDirs.create("rule-editor-api-");
            }
            catch (IOException e)
            {
                throw new UncheckedIOException(e);
            }
        }
        return root;
    }


    static synchronized RemoteRepo remote()
    {
        if (remote == null)
        {
            try
            {
                remote = RemoteRepo.create(root().resolve("remote"));
            }
            catch (IOException | GitAPIException e)
            {
                throw new IllegalStateException(e);
            }
        }
        return remote;
    }

    /** A forge account a test made for itself, so no other test's switches reach it. */
    record Account(String login, String token, long id)
    {
    }

    private static final AtomicInteger ACCOUNTS = new AtomicInteger(7000);

    /**
     * A new user on {@code aForge} with a token of their own: allowed to push or read-only, on a
     * repository the forge reports as private or public.
     */
    static Account account(FakeForge aForge, boolean aWrite, boolean aPrivateRepository)
    {
        int id = ACCOUNTS.incrementAndGet();
        String login = (aWrite ? "editor" : "reader") + id;
        String token = login + "-token";
        aForge.grant(token, new FakeForge.Grant(
                new ForgeUser(id, login, login, login + "@example.test"),
                new RepositoryAccess(true, aWrite, RemoteRepo.DEFAULT_BRANCH, aPrivateRepository),
                aWrite));
        return new Account(login, token, id);
    }


    static MockHttpSession login(MockMvc aMvc, Account aAccount) throws Exception
    {
        return login(aMvc, aAccount.login(), aAccount.token());
    }


    static String csrf(MockMvc aMvc, MockHttpSession aSession) throws Exception
    {
        MvcResult r = aMvc.perform(get("/api/session/csrf").session(aSession))
                .andExpect(status().isOk()).andReturn();
        return JSON.readTree(r.getResponse().getContentAsString()).path("token").asString();
    }


    /**
     * A peer address no other request of this JVM used (RFC 2544 benchmark range): a login from it
     * starts a fresh per-client login bucket, so a login never depends on how many logins ran
     * before it in the same context (a cached context outlives its test class, and under Pitest
     * every mutant re-runs the same logins within the minute).
     */
    static RequestPostProcessor freshClient()
    {
        String address = freshAddress();
        return r ->
        {
            r.setRemoteAddr(address);
            return r;
        };
    }


    /** A client address no other request of this JVM used (see {@link #freshClient}). */
    static String freshAddress()
    {
        int n = CLIENTS.incrementAndGet();
        return "198.18." + (n / 250 % 250) + "." + (n % 250 + 1);
    }


    /**
     * The SPA's login: fetch the CSRF token, POST the credentials with it (from a fresh client).
     */
    static MockHttpSession login(MockMvc aMvc, String aLogin, String aToken) throws Exception
    {
        MockHttpSession session = new MockHttpSession();
        String csrf = csrf(aMvc, session);
        aMvc.perform(post("/api/session/login").with(freshClient()).session(session)
                .header(CSRF_HEADER, csrf).contentType(MediaType.APPLICATION_JSON)
                .content("{\"login\":\"" + aLogin + "\",\"token\":\"" + aToken + "\"}"))
                .andExpect(status().isOk());
        return session;
    }


    static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder aBuilder,
            MockHttpSession aSession, String aCsrf, String aBody)
    {
        return aBuilder.session(aSession).header(CSRF_HEADER, aCsrf)
                .contentType(MediaType.APPLICATION_JSON).content(aBody);
    }


    static JsonNode body(MvcResult aResult) throws Exception
    {
        return JSON.readTree(aResult.getResponse().getContentAsString());
    }
}
