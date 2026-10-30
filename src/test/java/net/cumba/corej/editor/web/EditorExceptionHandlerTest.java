package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.ServletWebRequest;

/** No server path reaches a client (security review L8), and every problem has a code (#9). */
class EditorExceptionHandlerTest
{

    @Test
    void serverPathsNeverReachAClient()
    {
        Path root = Path.of("/var/lib/rule-editor/workspaces").toAbsolutePath();
        EditorExceptionHandler h = new EditorExceptionHandler(root);
        var git = h.handleEditor(Errors.git("git commit failed",
                new IOException("Cannot lock " + root.resolve("8/.git/index"))));
        String detail = String.valueOf(git.getBody().getDetail());
        assertFalse(detail.contains(root.toString()), detail);
        assertEquals("git commit failed: Cannot lock " + EditorExceptionHandler.WORKSPACES
                + "/8/.git/index".replace('/', java.io.File.separatorChar), detail);
        var io = h.handleIo(new IOException("/etc/rule-editor/secret: denied"));
        assertFalse(String.valueOf(io.getBody().getDetail()).contains("/etc"),
                "an I/O failure answers a generic text");
        assertEquals("IO_FAILED", io.getBody().getProperties().get("code"));
        var unexpected = h.handleUnexpected(new IllegalStateException(root + " broke"));
        assertEquals("INTERNAL", unexpected.getBody().getProperties().get("code"));
        assertFalse(String.valueOf(unexpected.getBody().getDetail()).contains(root.toString()));
    }


    @Test
    void springStatusesMapToCodes()
    {
        assertEquals("BAD_REQUEST", EditorExceptionHandler.codeOf(HttpStatus.BAD_REQUEST));
        assertEquals("NOT_FOUND", EditorExceptionHandler.codeOf(HttpStatus.NOT_FOUND));
        assertEquals("METHOD_NOT_ALLOWED",
                EditorExceptionHandler.codeOf(HttpStatus.METHOD_NOT_ALLOWED));
        assertEquals("UNSUPPORTED_MEDIA_TYPE",
                EditorExceptionHandler.codeOf(HttpStatus.UNSUPPORTED_MEDIA_TYPE));
        assertEquals("TOO_LARGE", EditorExceptionHandler.codeOf(HttpStatus.CONTENT_TOO_LARGE));
        assertEquals("INTERNAL", EditorExceptionHandler.codeOf(HttpStatus.BAD_GATEWAY));
        assertEquals("HTTP_409", EditorExceptionHandler.codeOf(HttpStatus.CONFLICT));
    }

    /** What the handler's {@code System.Logger} records (it is backed by java.util.logging). */
    static final class LogCapture extends Handler implements AutoCloseable
    {

        private final Logger logger = Logger.getLogger(EditorExceptionHandler.class.getName());

        private final @Nullable Level previous = logger.getLevel();

        final List<LogRecord> records = new CopyOnWriteArrayList<>();

        LogCapture()
        {
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }


        @Override
        public void publish(LogRecord aRecord)
        {
            records.add(aRecord);
        }


        @Override
        public void flush()
        {
            // records are kept in memory
        }


        @Override
        public void close()
        {
            logger.removeHandler(this);
            logger.setLevel(previous);
        }
    }

    @Test
    void theDetailsOfAServerFaultGoToTheLogOnly()
    {
        // the client is told "the server log has the details": they must be there
        EditorExceptionHandler h = new EditorExceptionHandler((Path) null);
        IOException io = new IOException("disk gone");
        IllegalStateException bug = new IllegalStateException("bug");
        EditorException editor = Errors.git("git push failed", new IOException("remote hung up"));
        try (LogCapture log = new LogCapture())
        {
            h.handleIo(io);
            h.handleUnexpected(bug);
            h.handleEditor(editor);
            h.handleEditor(Errors.badRequest("a client error is not logged"));
            assertEquals(3, log.records.size(), "one record per server fault");
            assertSame(io, log.records.get(0).getThrown());
            assertEquals(Level.WARNING, log.records.get(0).getLevel());
            assertSame(bug, log.records.get(1).getThrown());
            assertEquals(Level.SEVERE, log.records.get(1).getLevel());
            assertSame(editor, log.records.get(2).getThrown());
            assertEquals(Level.WARNING, log.records.get(2).getLevel());
        }
    }


    @Test
    void aCodeAlreadyOnSpringsProblemIsKeptAndAMissingOneAdded()
    {
        EditorExceptionHandler h = new EditorExceptionHandler((Path) null);
        ServletWebRequest request = new ServletWebRequest(new MockHttpServletRequest(),
                new MockHttpServletResponse());
        ProblemDetail coded = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        coded.setProperty("code", "MINE");
        var kept = h.handleExceptionInternal(new IllegalStateException("x"), coded,
                new HttpHeaders(), HttpStatus.BAD_REQUEST, request);
        assertEquals("MINE", ((ProblemDetail) kept.getBody()).getProperties().get("code"));
        ProblemDetail other = ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
        other.setProperty("path", "/x");
        var added = h.handleExceptionInternal(new IllegalStateException("x"), other,
                new HttpHeaders(), HttpStatus.NOT_FOUND, request);
        assertEquals("NOT_FOUND", ((ProblemDetail) added.getBody()).getProperties().get("code"));
        assertEquals("/x", ((ProblemDetail) added.getBody()).getProperties().get("path"));
    }
}
