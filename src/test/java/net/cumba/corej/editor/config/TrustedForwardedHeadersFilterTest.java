package net.cumba.corej.editor.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletRequest;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.editor.web.ClientAddress;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.WebUtils;

/**
 * The forwarded-headers filter without the MVC stack: it also runs on async and error dispatches, a
 * forwarded port is accepted over its whole range, and a refusal is a UTF-8 problem document.
 */
@SuppressWarnings("PMD.AvoidUsingHardCodedIP") // documentation range (RFC 5737)
class TrustedForwardedHeadersFilterTest
{

    static final String PROXY = "192.0.2.10";

    static final String HOST = "editor.example.org";

    private static TrustedForwardedHeadersFilter filter()
    {
        EditorProperties props = new EditorProperties();
        props.setTrustedProxies(List.of(PROXY));
        return new TrustedForwardedHeadersFilter(new ClientAddress(props));
    }


    /** A plain-HTTP request from the trusted proxy that forwarded {@code https}. */
    private static MockHttpServletRequest behindTls()
    {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/api/info");
        r.setRemoteAddr(PROXY);
        r.setServerName(HOST);
        r.setServerPort(80);
        r.addHeader("Host", HOST);
        r.addHeader("X-Forwarded-Proto", "https");
        return r;
    }


    /** The request the chain saw behind the filter. */
    private static ServletRequest filtered(MockHttpServletRequest aRequest) throws Exception
    {
        AtomicReference<ServletRequest> seen = new AtomicReference<>();
        filter().doFilter(aRequest, new MockHttpServletResponse(), (req, res) -> seen.set(req));
        assertNotNull(seen.get(), "the chain was reached");
        return seen.get();
    }


    @Test
    void anAsyncDispatchIsFilteredToo() throws Exception
    {
        MockHttpServletRequest r = behindTls();
        r.setDispatcherType(DispatcherType.ASYNC);
        ServletRequest seen = filtered(r);
        assertEquals("https", seen.getScheme(), "the async dispatch sees the forwarded scheme");
        assertTrue(seen.isSecure());
    }


    @Test
    void anErrorDispatchIsFilteredToo() throws Exception
    {
        MockHttpServletRequest r = behindTls();
        r.setDispatcherType(DispatcherType.ERROR);
        r.setAttribute(WebUtils.ERROR_REQUEST_URI_ATTRIBUTE, "/api/info");
        ServletRequest seen = filtered(r);
        assertEquals("https", seen.getScheme(), "the error page sees the forwarded scheme");
        assertEquals(443, seen.getServerPort());
    }


    @Test
    void theWholePortRangeIsAccepted() throws Exception
    {
        for (int port : new int[]
        {
                1, 65_535
        })
        {
            MockHttpServletRequest r = behindTls();
            r.addHeader("X-Forwarded-Port", String.valueOf(port));
            assertEquals(port, filtered(r).getServerPort());
        }
    }


    @Test
    void aRefusalIsAUtf8ProblemDocument() throws Exception
    {
        MockHttpServletRequest r = behindTls();
        r.addHeader("X-Forwarded-Port", "0");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        AtomicReference<ServletRequest> seen = new AtomicReference<>();
        filter().doFilter(r, resp, (req, res) -> seen.set(req));
        assertEquals(null, seen.get(), "the chain never saw it");
        assertEquals(400, resp.getStatus());
        assertEquals("application/problem+json;charset=UTF-8", resp.getContentType(),
                "the charset is declared explicitly");
        assertEquals("UTF-8", resp.getCharacterEncoding());
        assertTrue(resp.getContentAsString().contains("\"code\":\"BAD_REQUEST\""));
    }


    @Test
    void aHostWithAnEmptyNameStillNamesItsPort()
    {
        assertEquals(8080, TrustedForwardedHeadersFilter.Forwarded.explicitPort(":8080"));
    }
}
