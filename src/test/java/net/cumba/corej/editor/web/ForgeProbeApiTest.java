package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.account;
import static net.cumba.corej.editor.web.ApiTestSupport.body;
import static net.cumba.corej.editor.web.ApiTestSupport.csrf;
import static net.cumba.corej.editor.web.ApiTestSupport.freshClient;
import static net.cumba.corej.editor.web.ApiTestSupport.json;
import static net.cumba.corej.editor.web.ApiTestSupport.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.git.StoreFixtures;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestClock;
import net.cumba.corej.editor.web.ApiTestSupport.Account;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * PLAN-bugfix-rule-editor-no-storage-for-readonly test 9: reads are authorised at git level — the
 * upload-pack advertisement with the user's own token — at every login and again before newer
 * content, never by the forge API's {@code pull} flag alone (RV-RO H2). Readers share one object
 * store, so this is what bounds what a revoked user can still read; a forge that merely cannot
 * answer logs nobody out (RV-RENR-CL M5).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(
{
        ApiTestSupport.Fakes.class, ForgeProbeApiTest.Seams.class
})
@ExtendWith(HomeStaysCleanExtension.class)
class ForgeProbeApiTest
{

    /** The token every fetch into the store carried, in order ({@link StoreFixtures#NONE}). */
    private static final List<String> FETCH_TOKENS = Collections
            .synchronizedList(new ArrayList<>());

    private static final Duration REPROBE = Duration.ofMinutes(5);

    private static final Duration GRACE = Duration.ofMinutes(30);

    /** A clock the tests move, and a store that records whose token each fetch carried. */
    @TestConfiguration
    static class Seams
    {

        @Bean
        @Primary
        TestClock testClock()
        {
            return new TestClock();
        }


        @Bean
        @Primary
        SharedStore recordingStore(EditorProperties aProperties)
        {
            return StoreFixtures.recording(aProperties, FETCH_TOKENS);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root", () -> root().toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
        aRegistry.add("editor.shared-store.reprobe-interval", REPROBE::toString);
        aRegistry.add("editor.shared-store.probe-grace", GRACE::toString);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private TestClock clock;

    @Autowired
    private SharedStore store;

    private static Path root()
    {
        return ApiTestSupport.root().resolve("workspaces-forge-probe");
    }


    private static String rule(String aNote)
    {
        return """
                Core:
                  Id: "FDA-SD1142"
                  Status: "Published"
                Description: "Dataset size exceeds the limit (%s)."
                Check:
                  expression: >-
                    dataset_size() > 5 and var_label("DOMAIN") != ""
                """.formatted(aNote);
    }


    /** As a colleague: a new commit on the default branch of the remote; answers its id. */
    private static String push(String aNote) throws IOException, GitAPIException
    {
        return ApiTestSupport.remote().commitAndPush(RemoteRepo.DEFAULT_BRANCH,
                Map.of(RemoteRepo.CHECK_F, rule(aNote)), aNote).name();
    }


    private MvcResult status(MockHttpSession aSession) throws Exception
    {
        return mvc.perform(get("/api/status").session(aSession)).andReturn();
    }


    /** The head a session's status answers; the request must succeed. */
    private String head(MockHttpSession aSession) throws Exception
    {
        MvcResult r = status(aSession);
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r).path("head").asString();
    }


    private String ruleText(MockHttpSession aSession) throws Exception
    {
        MvcResult r = mvc.perform(
                get("/api/files/content").param("path", RemoteRepo.CHECK_F).session(aSession))
                .andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r).path("content").asString();
    }


    private void fetchAs(MockHttpSession aSession) throws Exception
    {
        assertEquals(200, mvc.perform(get("/api/branches").param("fetch", "true").session(aSession))
                .andReturn().getResponse().getStatus());
    }


    private boolean hasSession(MockHttpSession aSession) throws Exception
    {
        return mvc.perform(get("/api/session").session(aSession)).andReturn().getResponse()
                .getStatus() == 200;
    }


    @Test
    void aTokenTheApiLetsPullButGitRefusesCannotLogIn() throws Exception
    {
        // the API says pull = true (the account's grant); the git endpoint refuses the token
        Account reader = account(forge, false, true);
        forge.uploadPack(reader.token(), ForgeClient.Probe.REFUSED);
        MockHttpSession session = new MockHttpSession();
        MvcResult refused = mvc.perform(json(post("/api/session/login"), session,
                csrf(mvc, session),
                "{\"login\":\"" + reader.login() + "\",\"token\":\"" + reader.token() + "\"}")
                        .with(freshClient()))
                .andReturn();
        assertEquals(401, refused.getResponse().getStatus(),
                "the login is decided by the git-level probe, not the API's pull flag");
        assertEquals("FORGE_REFUSED", body(refused).path("code").asString());
        assertFalse(hasSession(session), "no session was established");
        assertEquals(1, forge.uploadPackProbes(reader.token()));

        // a forge that cannot answer the probe is not a refusal: 502, try again
        forge.uploadPack(reader.token(), ForgeClient.Probe.UNAVAILABLE);
        MvcResult down = mvc.perform(json(post("/api/session/login"), session, csrf(mvc, session),
                "{\"login\":\"" + reader.login() + "\",\"token\":\"" + reader.token() + "\"}")
                        .with(freshClient()))
                .andReturn();
        assertEquals(502, down.getResponse().getStatus());
        assertEquals("FORGE_UNAVAILABLE", body(down).path("code").asString());
    }


    @Test
    void aRevokedReaderIsRefusedBeforeAnyNewerContent() throws Exception
    {
        Account b = account(forge, false, true);
        MockHttpSession reader = login(mvc, b);
        MockHttpSession colleague = login(mvc, account(forge, true, true));
        String seen = head(reader); // B's probe now covers what the store holds
        int probes = forge.uploadPackProbes(b.token());

        // revoked - with nothing new in the store B keeps what was already visible to it
        forge.uploadPack(b.token(), ForgeClient.Probe.REFUSED);
        assertEquals(seen, head(reader));
        assertEquals(probes, forge.uploadPackProbes(b.token()), "no new content, no probe");

        // a colleague pushes and another session fetches: the store holds newer content
        String newer = push("after B was revoked");
        fetchAs(colleague);
        assertEquals(newer, head(colleague), "the colleague reads it");

        MvcResult refused = status(reader);
        assertEquals(401, refused.getResponse().getStatus(),
                "B must not read what was fetched after its last successful probe");
        assertEquals("FORGE_REFUSED", body(refused).path("code").asString());
        assertEquals(probes + 1, forge.uploadPackProbes(b.token()), "B's own token was asked");
        assertFalse(hasSession(reader), "and the session is gone");
    }


    @Test
    void aRevokedReaderIsRefusedWhenTheReprobeIntervalHasPassed() throws Exception
    {
        Account b = account(forge, false, true);
        MockHttpSession reader = login(mvc, b);
        String seen = head(reader);
        forge.uploadPack(b.token(), ForgeClient.Probe.REFUSED);

        clock.advance(REPROBE.minusSeconds(1));
        assertEquals(seen, head(reader), "still believed: at most one interval");
        clock.advance(Duration.ofSeconds(1));
        MvcResult refused = status(reader);
        assertEquals(401, refused.getResponse().getStatus());
        assertEquals("FORGE_REFUSED", body(refused).path("code").asString());
        assertFalse(hasSession(reader));
    }


    @Test
    void aForgeThatCannotAnswerKeepsTheSessionOnWhatItsLastProbeCovered() throws Exception
    {
        Account b = account(forge, false, true);
        MockHttpSession reader = login(mvc, b);
        MockHttpSession colleague = login(mvc, account(forge, true, true));
        push("what B's probe covers");
        fetchAs(colleague);
        String covered = head(reader);
        String coveredText = ruleText(reader);
        assertTrue(coveredText.contains("what B's probe covers"), coveredText);

        String newer = push("fetched during the outage");
        fetchAs(colleague);
        // 5xx, 429, a timeout: the forge says nothing about B's token (HttpForgeClient maps them)
        forge.uploadPack(b.token(), ForgeClient.Probe.UNAVAILABLE);

        assertEquals(covered, head(reader), "the PROBED state's commit, never the newer one");
        assertEquals(coveredText, ruleText(reader));
        assertNotEquals(newer, head(reader));
        assertTrue(hasSession(reader), "an outage logs nobody out");

        clock.advance(GRACE.minusSeconds(1));
        assertEquals(covered, head(reader), "bridged for the whole grace period");
        clock.advance(Duration.ofSeconds(1));
        MvcResult down = status(reader);
        assertEquals(502, down.getResponse().getStatus(), "past the grace: nothing unconfirmed");
        assertEquals("FORGE_UNAVAILABLE", body(down).path("code").asString());
        assertTrue(hasSession(reader), "still not logged out");

        forge.uploadPack(b.token(), ForgeClient.Probe.ALLOWED);
        assertEquals(newer, head(reader), "the forge answers again: the newer content");
        assertTrue(ruleText(reader).contains("fetched during the outage"));
    }


    @Test
    void aFetchCompletingWhileAProbeIsInFlightIsNotCreditedToIt() throws Exception
    {
        Account b = account(forge, false, true);
        MockHttpSession reader = login(mvc, b);
        head(reader);
        String beforeTheProbe = push("in the store before B's probe is sent");
        store.refreshNow(null);

        // while the forge answers B's probe, yet newer content reaches the store
        AtomicBoolean inFlight = new AtomicBoolean(true);
        String[] during = new String[1];
        forge.duringUploadPackProbe(() ->
        {
            if (inFlight.getAndSet(false))
            {
                try
                {
                    during[0] = push("fetched while B's probe was in flight");
                    store.refreshNow(null);
                }
                catch (IOException | GitAPIException e)
                {
                    throw new IllegalStateException(e);
                }
            }
        });
        String served;
        try
        {
            served = head(reader);
        }
        finally
        {
            forge.duringUploadPackProbe(() ->
            {
            });
        }
        assertFalse(inFlight.get(), "precondition: the read did probe");
        assertEquals(beforeTheProbe, served, "the state read BEFORE the probe was sent");
        int probes = forge.uploadPackProbes(b.token());
        assertEquals(during[0], head(reader), "the next read");
        assertEquals(probes + 1, forge.uploadPackProbes(b.token()), "re-probes for it");
    }


    @Test
    void otherUsersLoginsDoNotMultiplyASessionsProbes() throws Exception
    {
        Account b = account(forge, false, true);
        MockHttpSession reader = login(mvc, b);
        String seen = head(reader);
        int probes = forge.uploadPackProbes(b.token());

        // churn: twenty logins, each fetching the store - and finding nothing new
        for (int i = 0; i < 20; i++)
        {
            login(mvc, account(forge, false, true));
            assertEquals(seen, head(reader));
        }
        assertEquals(probes, forge.uploadPackProbes(b.token()),
                "the sequence counts new content, not fetches: no probe");

        clock.advance(REPROBE);
        assertEquals(seen, head(reader));
        assertEquals(probes + 1, forge.uploadPackProbes(b.token()), "once per interval");
        assertEquals(seen, head(reader));
        assertEquals(probes + 1, forge.uploadPackProbes(b.token()), "and believed again");
    }


    @Test
    void aFetchCarriesItsOwnSessionsTokenAndNoneForAPublicRepository() throws Exception
    {
        Account onPrivate = account(forge, false, true);
        Account onPublic = account(forge, false, false);

        FETCH_TOKENS.clear();
        MockHttpSession privateSession = login(mvc, onPrivate);
        assertEquals(List.of(onPrivate.token()), List.copyOf(FETCH_TOKENS),
                "the login's fetch carries the token of the user who logged in");
        MockHttpSession publicSession = login(mvc, onPublic);
        fetchAs(publicSession);
        assertEquals(List.of(onPrivate.token(), StoreFixtures.NONE, StoreFixtures.NONE),
                List.copyOf(FETCH_TOKENS), "a public repository is fetched without a token");
        fetchAs(privateSession);
        assertEquals(onPrivate.token(), FETCH_TOKENS.get(FETCH_TOKENS.size() - 1));

        // used for the one fetch, written nowhere
        byte[] needle = onPrivate.token().getBytes(StandardCharsets.UTF_8);
        int files = 0;
        try (Stream<Path> walk = Files.walk(root().resolve(SharedStore.DIR)))
        {
            for (Path p : walk.filter(Files::isRegularFile).toList())
            {
                files++;
                assertFalse(
                        new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1)
                                .contains(new String(needle, StandardCharsets.ISO_8859_1)),
                        p + " holds a session's token");
            }
        }
        assertTrue(files > 3, "the scan read the store's files (" + files + ")");
    }


    @Test
    void theStatusOfAReadOnlySessionIsItsViewOfTheStore() throws Exception
    {
        MockHttpSession reader = login(mvc, account(forge, false, true));
        JsonNode st = body(status(reader));
        assertEquals("main", st.path("branch").asString());
        assertEquals("BRANCH", st.path("refKind").asString());
        assertEquals(ApiTestSupport.remote().tip("main").name(), st.path("head").asString());
        assertTrue(st.path("readOnly").asBoolean());
        assertEquals(0, st.path("uncommitted").size());
        assertFalse(st.path("unpushed").path("unpushed").asBoolean());
    }
}
