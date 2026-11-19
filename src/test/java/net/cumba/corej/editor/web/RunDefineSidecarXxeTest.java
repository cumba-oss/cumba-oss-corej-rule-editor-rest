package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.body;
import static net.cumba.corej.editor.web.ApiTestSupport.csrf;
import static net.cumba.corej.editor.web.ApiTestSupport.json;
import static net.cumba.corej.editor.web.ApiTestSupport.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.cdisc.define.NamespaceAgnosticAttrFactory;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * PLAN-bugfix-define-xml-xxe red 10b: the rule editor's route to the Define-XML parser. An
 * authenticated edit user saves a {@code #define-xml} sidecar into a scenario's own suite directory
 * on a non-default branch ({@code PUT /api/files/content}) and runs the scenario
 * ({@code POST /api/run}) through the real child JVM worker. The sidecar's PATH is confined to the
 * tree; an entity INSIDE it was not: before the cumba-cdisc-define fix the worker expanded a local
 * file and fetched an external DTD from an "attacker" server. Now the run stops with
 * {@code FAIL SIDECAR} naming the parser's DOCTYPE refusal, the attacker server sees no request,
 * and the file's content is in no part of the answer.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
class RunDefineSidecarXxeTest
{

    private static final String SIDECAR = "CDISC-CG0270-xxe-define.xml";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-xxe").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "false");
        aRegistry.add("editor.metadata-store", () ->
        {
            try
            {
                return TestStore.file().toString();
            }
            catch (IOException e)
            {
                throw new IllegalStateException(e);
            }
        });
        aRegistry.add("editor.run.timeout", () -> "PT120S");
        aRegistry.add("editor.run.max-heap", () -> "256m");
    }

    @Autowired
    private MockMvc mvc;

    @TempDir
    Path tempDir;

    private static String quote(String aText)
    {
        return Json.write(aText);
    }


    @Test
    void red10b_aSidecarWithAnExternalEntityStopsTheRunAndCallsNothing() throws Exception
    {
        String marker = "SECRET-" + UUID.randomUUID();
        Path secret = Files.writeString(tempDir.resolve("secret.txt"), marker,
                StandardCharsets.UTF_8);
        AtomicInteger requests = new AtomicInteger();
        byte[] dtd = ("<!ENTITY y \"" + marker + "-HTTP\">").getBytes(StandardCharsets.UTF_8);
        HttpServer attacker = HttpServer
                .create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        attacker.createContext("/", exchange ->
        {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, dtd.length);
            try (OutputStream out = exchange.getResponseBody())
            {
                out.write(dtd);
            }
        });
        attacker.start();
        try
        {
            String define = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <!DOCTYPE ODM SYSTEM "http://%s:%d/x.dtd" [<!ENTITY x SYSTEM "%s">]>
                    <ODM xmlns="http://www.cdisc.org/ns/odm/v1.3"
                         xmlns:def="http://www.cdisc.org/ns/def/v2.1" FileOID="x"
                         FileType="Snapshot" ODMVersion="1.3.2"
                         CreationDateTime="2026-01-01T00:00:00">
                      <Study OID="ST">
                        <GlobalVariables><StudyName>&x;</StudyName>
                          <StudyDescription>&y;</StudyDescription>
                          <ProtocolName>p</ProtocolName></GlobalVariables>
                        <MetaDataVersion OID="MDV" Name="m" def:DefineVersion="2.1.0"/>
                      </Study>
                    </ODM>
                    """.formatted(attacker.getAddress().getHostString(),
                    attacker.getAddress().getPort(), secret.toUri());

            MockHttpSession s = login(mvc, "mw", FakeForge.WRITE_TOKEN);
            String csrf = csrf(mvc, s);
            JsonNode st = body(mvc.perform(get("/api/status").session(s)).andReturn());
            // (i) a non-default branch: the default branch refuses every write (DEFAULT_BRANCH)
            JsonNode branch = body(mvc
                    .perform(json(post("/api/branches"), s, csrf,
                            "{\"name\":\"xxe-sidecar\",\"branch\":\"" + st.path("branch").asString()
                                    + "\",\"head\":\"" + st.path("head").asString() + "\"}"))
                    .andExpect(status().isOk()).andReturn());
            String head = branch.path("head").asString();
            // (ii) the sidecar in the scenario's OWN suite directory, the only one exported
            String scenarioDir = RemoteRepo.SCENARIO_B_INVALID.substring(0,
                    RemoteRepo.SCENARIO_B_INVALID.lastIndexOf('/'));
            mvc.perform(json(put("/api/files/content"), s, csrf,
                    "{\"path\":\"" + scenarioDir + "/" + SIDECAR + "\",\"content\":" + quote(define)
                            + ",\"branch\":\"xxe-sidecar\",\"head\":\"" + head
                            + "\",\"blob\":null}"))
                    .andExpect(status().isOk());
            // (iii) the rule and the scenario in scope (CG0270 on AE), the sidecar named
            String scenario = RemoteRepo.SCENARIO_B_INVALID_TEXT.replace(
                    "#expectViolationCount 1\n",
                    "#expectViolationCount 1\n#define-xml " + SIDECAR + "\n");
            assertTrue(scenario.contains("#define-xml " + SIDECAR), "the sidecar is named");

            MvcResult run = mvc
                    .perform(json(post("/api/run"), s, csrf,
                            "{\"path\":\"" + RemoteRepo.CHECK_B + "\",\"content\":"
                                    + quote(RemoteRepo.CHECK_B_TEXT) + ",\"scenarioPath\":\""
                                    + RemoteRepo.SCENARIO_B_INVALID + "\",\"scenarioContent\":"
                                    + quote(scenario) + "}"))
                    .andExpect(status().isOk()).andReturn();
            String answer = run.getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode report = body(run).path("report");

            assertEquals(0, requests.get(), "the worker called the attacker server");
            assertFalse(answer.contains(marker), "the file's content reached the answer");
            assertEquals("child", report.path("worker").asString(), "a real worker ran it");
            assertEquals("FAIL", report.path("outcome").asString(), report.toString());
            assertEquals("SIDECAR", report.path("code").asString(), report.toString());
            assertTrue(answer.contains(NamespaceAgnosticAttrFactory.DOCTYPE_REFUSED),
                    "the stop names the refusal: " + report);
        }
        finally
        {
            attacker.stop(0);
        }
    }
}
