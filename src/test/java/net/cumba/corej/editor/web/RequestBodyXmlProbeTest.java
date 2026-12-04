package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.CSRF_HEADER;
import static net.cumba.corej.editor.web.ApiTestSupport.csrf;
import static net.cumba.corej.editor.web.ApiTestSupport.login;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.TestStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * PLAN-bugfix-define-xml-xxe red 13 (row S20), the rule editor's half (RV-P00 M1): every
 * {@code @RequestBody} endpoint, sent by a logged-in edit user with a valid CSRF token an XML body
 * whose DOCTYPE declares an external {@code file:} and an {@code http:} entity, referenced in every
 * field. {@code jackson-dataformat-xml} is on this service's class path (through {@code -ruletest}
 * and the Define-XML parser), so whether Spring binds an XML body is not obvious (RV-XX-9). The
 * endpoints are ENUMERATED from the handler mappings (RV-P00 L6), so a new {@code @RequestBody}
 * endpoint reds this test until its measured answer is added to {@link #EXPECTED}. Pinned, as
 * MEASURED: the converters that read {@code application/xml} ({@link #XML_READERS}: one is
 * registered), each endpoint's answer ({@link #EXPECTED}: never a bound XML body), and that the
 * attacker server sees no request and the marker is in no response or console line, whatever the
 * status code.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(
{
        HomeStaysCleanExtension.class, OutputCaptureExtension.class
})
class RequestBodyXmlProbeTest
{

    /**
     * Measured 2026-11-20 (red 13; {@code /api/templates/strip} at its landing, 885298a; the two
     * package endpoints at their landing, PLAN-feature-rule-editor-packaging P3): what each
     * endpoint answers an XML body. Every one answers 400: no endpoint restricts {@code consumes},
     * so the registered XML converter ({@link #XML_READERS}) reads the body and refuses it; no
     * entity is resolved.
     */
    private static final Map<String, Integer> EXPECTED = new TreeMap<>(Map.ofEntries(
            Map.entry("POST /api/analyse", 400), Map.entry("POST /api/branches", 400),
            Map.entry("POST /api/branches/delete", 400),
            Map.entry("POST /api/branches/switch", 400),
            Map.entry("POST /api/branches/update-from-default", 400),
            Map.entry("POST /api/branches/update-from-remote", 400),
            Map.entry("POST /api/cdt/expectations", 400), Map.entry("POST /api/cdt/parse", 400),
            Map.entry("POST /api/cdt/splice", 400), Map.entry("POST /api/commit", 400),
            Map.entry("POST /api/discard", 400), Map.entry("POST /api/push", 400),
            Map.entry("POST /api/packages/export", 400), Map.entry("POST /api/run", 400),
            Map.entry("POST /api/session/login", 400), Map.entry("POST /api/templates/strip", 400),
            Map.entry("PUT /api/files/content", 400),
            Map.entry("PUT /api/packages/standards", 400)));

    /**
     * Measured 2026-11-20 (RV-P00 M1): the message converters that read {@code application/xml}. An
     * XML converter IS registered ({@code jackson-dataformat-xml} is on the class path).
     */
    private static final List<String> XML_READERS = List
            .of("MappingJackson2XmlHttpMessageConverter");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-xml-body").toString());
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
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    @Autowired
    private RequestMappingHandlerAdapter adapter;

    @TempDir
    Path tempDir;

    private HttpServer attacker;

    private final AtomicInteger requests = new AtomicInteger();

    private String marker;

    private String body;

    @BeforeEach
    void setUp() throws IOException
    {
        marker = "SECRET-" + UUID.randomUUID();
        Path secret = Files.writeString(tempDir.resolve("secret.txt"), marker,
                StandardCharsets.UTF_8);
        attacker = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        byte[] served = (marker + "-HTTP").getBytes(StandardCharsets.UTF_8);
        attacker.createContext("/", exchange ->
        {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, served.length);
            try (OutputStream out = exchange.getResponseBody())
            {
                out.write(served);
            }
        });
        attacker.start();
        String entities = "<!DOCTYPE r [<!ENTITY x SYSTEM \"" + secret.toUri()
                + "\"><!ENTITY h SYSTEM \"http://" + attacker.getAddress().getHostString() + ":"
                + attacker.getAddress().getPort() + "/h.txt\">]>";
        body = "<?xml version=\"1.0\"?>" + entities + "<r><login>&x;</login><token>&h;</token>"
                + "<name>&x;&h;</name><path>&x;</path><content>&x;</content>"
                + "<message>&h;</message><rule>&x;</rule><text>&x;</text></r>";
    }


    @AfterEach
    void tearDown()
    {
        attacker.stop(0);
    }


    /** "METHOD pattern" of every handler method with a {@code @RequestBody} parameter. */
    private Map<String, HttpMethod> requestBodyEndpoints()
    {
        Map<String, HttpMethod> out = new TreeMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods()
                .entrySet())
        {
            boolean readsBody = false;
            for (MethodParameter p : e.getValue().getMethodParameters())
            {
                readsBody |= p.hasParameterAnnotation(RequestBody.class);
            }
            if (!readsBody)
            {
                continue;
            }
            for (var method : e.getKey().getMethodsCondition().getMethods())
            {
                for (String pattern : e.getKey().getPatternValues())
                {
                    out.put(method.name() + " " + pattern, HttpMethod.valueOf(method.name()));
                }
            }
        }
        return out;
    }


    @Test
    void red13_anXmlBodyWithExternalEntitiesIsRefusedByEveryRequestBodyEndpoint(
            CapturedOutput aOutput)
        throws Exception
    {
        MockHttpSession session = login(mvc, "mw", FakeForge.WRITE_TOKEN);
        String csrf = csrf(mvc, session);
        Map<String, Integer> statuses = new TreeMap<>();
        StringBuilder responses = new StringBuilder();
        for (Map.Entry<String, HttpMethod> e : requestBodyEndpoints().entrySet())
        {
            String path = e.getKey().substring(e.getKey().indexOf(' ') + 1).replaceAll("\\{[^}]*}",
                    "x");
            MvcResult result = mvc.perform(request(e.getValue(), path).session(session)
                    .header(CSRF_HEADER, csrf).contentType(MediaType.APPLICATION_XML).content(body))
                    .andReturn();
            statuses.put(e.getKey(), result.getResponse().getStatus());
            responses.append(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        }
        List<String> xmlReaders = adapter.getMessageConverters().stream()
                .filter(c -> c.canRead(Object.class, MediaType.APPLICATION_XML))
                .map(c -> c.getClass().getSimpleName()).toList();
        assertSoftly(soft ->
        {
            soft.assertThat(statuses).as("the measured answers of the enumerated endpoints")
                    .isEqualTo(EXPECTED);
            soft.assertThat(xmlReaders).as("the converters that read application/xml")
                    .isEqualTo(XML_READERS);
            soft.assertThat(responses.toString()).as("the responses").doesNotContain(marker);
            soft.assertThat(requests.get()).as("the attacker server was called").isZero();
            soft.assertThat(aOutput.getAll()).as("console / log output").doesNotContain(marker);
        });
    }
}
