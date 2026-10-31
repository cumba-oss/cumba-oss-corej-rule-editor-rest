package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.editor.config.TrustedForwardedHeadersFilter;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The body limit (security review M2): a declared length past it is refused before the chain, an
 * undeclared (chunked) one is counted and cut off while it is read.
 */
class RequestSizeFilterTest
{

    /** A request that declares no length, like a chunked upload. */
    static MockHttpServletRequest chunked(byte[] aBody)
    {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/analyse")
        {

            @Override
            public long getContentLengthLong()
            {
                return -1;
            }


            @Override
            public int getContentLength()
            {
                return -1;
            }
        };
        r.setContent(aBody);
        return r;
    }


    @Test
    void aDeclaredLengthPastTheLimitIsRefusedBeforeTheChain() throws Exception
    {
        RequestSizeFilter f = new RequestSizeFilter(10);
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/analyse");
        r.setContent(new byte[11]);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        // the mock infers UTF-8 for any +json type by itself; a container (Tomcat) does not, so
        // what the filter sets is recorded, not what the mock answers
        AtomicReference<String> encoding = new AtomicReference<>();
        HttpServletResponseWrapper recording = new HttpServletResponseWrapper(resp)
        {

            @Override
            public void setCharacterEncoding(String aCharset)
            {
                encoding.set(aCharset);
                super.setCharacterEncoding(aCharset);
            }
        };
        AtomicReference<ServletRequest> reached = new AtomicReference<>();
        f.doFilter(r, recording, (req, res) -> reached.set(req));
        assertEquals(413, resp.getStatus());
        assertTrue(resp.getContentAsString().contains("\"code\":\"TOO_LARGE\""));
        assertTrue(String.valueOf(resp.getContentType()).startsWith("application/problem+json"),
                resp.getContentType());
        assertEquals("UTF-8", encoding.get(), "the filter declares the body's charset itself");
        assertEquals(null, reached.get(), "the chain never saw it");
    }


    @Test
    void anUndeclaredBodyIsCutOffWhileItIsRead() throws Exception
    {
        RequestSizeFilter f = new RequestSizeFilter(10);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        f.doFilter(chunked(new byte[20]), resp,
                (req, res) -> assertThrows(RequestSizeFilter.TooLarge.class,
                        () -> req.getInputStream().readAllBytes()));
        f.doFilter(chunked("x".repeat(20).getBytes(StandardCharsets.UTF_8)), resp,
                (req, res) -> assertThrows(IOException.class,
                        () -> req.getReader().transferTo(java.io.Writer.nullWriter())));
        f.doFilter(chunked(new byte[10]), resp,
                (req, res) -> assertEquals(10, req.getInputStream().readAllBytes().length));
        assertFalse(EditorExceptionHandler.causedByTooLarge(new IllegalStateException("x")));
        assertTrue(EditorExceptionHandler
                .causedByTooLarge(new IllegalStateException(new RequestSizeFilter.TooLarge(10))));
    }


    @Test
    void theSizeFilterRunsBeforeTheForwardedHeadersFilter()
    {
        // RS11: both declared HIGHEST_PRECEDENCE + 10, so their relative order was unspecified
        // although this filter's javadoc puts it "in front of everything else"
        int size = OrderUtils.getOrder(RequestSizeFilter.class, Ordered.LOWEST_PRECEDENCE);
        int forwarded = OrderUtils.getOrder(TrustedForwardedHeadersFilter.class,
                Ordered.LOWEST_PRECEDENCE);
        assertTrue(size < forwarded, "size " + size + " before forwarded " + forwarded);
    }


    /** Reads the whole body through the filtered request's reader. */
    private static String readThroughTheFilter(MockHttpServletRequest aRequest) throws Exception
    {
        AtomicReference<String> text = new AtomicReference<>();
        new RequestSizeFilter(100).doFilter(aRequest, new MockHttpServletResponse(), (req, res) ->
        {
            StringWriter out = new StringWriter();
            req.getReader().transferTo(out);
            text.set(out.toString());
        });
        return text.get();
    }


    @Test
    void theReaderDecodesTheDeclaredCharsetElseUtf8() throws Exception
    {
        MockHttpServletRequest none = chunked("\u00e9t\u00e9".getBytes(StandardCharsets.UTF_8));
        assertEquals(null, none.getCharacterEncoding(), "precondition: no charset declared");
        assertEquals("\u00e9t\u00e9", readThroughTheFilter(none), "no charset: UTF-8");
        MockHttpServletRequest latin = chunked(
                "\u00e9t\u00e9".getBytes(StandardCharsets.ISO_8859_1));
        latin.setCharacterEncoding(StandardCharsets.ISO_8859_1.name());
        assertEquals("\u00e9t\u00e9", readThroughTheFilter(latin), "the declared charset");
        MockHttpServletRequest bad = chunked(new byte[1]);
        bad.setCharacterEncoding("no-such-charset");
        assertThrows(UnsupportedEncodingException.class, () -> readThroughTheFilter(bad));
    }

    /** A container stream whose readiness the test sets, recording what is handed to it. */
    static final class ContainerStream extends ServletInputStream
    {

        boolean finished;

        boolean ready;

        @Nullable
        ReadListener listener;

        boolean closed;

        @Override
        public int read()
        {
            return -1;
        }


        @Override
        public boolean isFinished()
        {
            return finished;
        }


        @Override
        public boolean isReady()
        {
            return ready;
        }


        @Override
        public void setReadListener(ReadListener aListener)
        {
            listener = aListener;
        }


        @Override
        public void close()
        {
            closed = true;
        }
    }

    @Test
    void theCountingStreamAnswersForTheContainerStream() throws IOException
    {
        // the non-blocking read API (Servlet 3.1) passes through the counting wrapper unchanged
        ContainerStream in = new ContainerStream();
        try (in;
                RequestSizeFilter.CountingStream counted = new RequestSizeFilter.CountingStream(in,
                        10))
        {
            assertFalse(counted.isFinished());
            assertFalse(counted.isReady());
            in.finished = true;
            in.ready = true;
            assertTrue(counted.isFinished());
            assertTrue(counted.isReady());
            ReadListener listener = new ReadListener()
            {

                @Override
                public void onDataAvailable()
                {
                    // nothing to read in this test
                }


                @Override
                public void onAllDataRead()
                {
                    // nothing to read in this test
                }


                @Override
                public void onError(Throwable aError)
                {
                    // nothing fails in this test
                }
            };
            counted.setReadListener(listener);
            assertSame(listener, in.listener);
            counted.close();
            assertTrue(in.closed);
        }
    }
}
