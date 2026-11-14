package net.cumba.corej.editor.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Every {@code GET} handler that serves a read through {@code access.read} is listed in
 * {@link SecurityConfig#READ_GETS} (RV-O12-M-A M1): an endpoint missing there answers an
 * anonymous-snapshot viewer {@code 401} while the handler itself would serve it, and the SPA maps
 * the failure to an empty catalogue without a word — {@code /api/engine/cdt-directives} shipped
 * that way. The scan reads the controllers' sources: a {@code @GetMapping} method whose body calls
 * {@code access.read(}, its path the class's {@code @RequestMapping} plus the method's.
 */
class ReadGetsGuardTest
{

    private static final Pattern CLASS_PATH = Pattern.compile(
            "@RequestMapping\\(\"([^\"]*)\"\\)\\s*(?:@\\w+(?:\\([^)]*\\))?\\s*)*public class");

    /** A handler annotation; group 2 is the GET path when the annotation is a GET with one. */
    private static final Pattern HANDLER = Pattern.compile(
            "@(GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)(?:\\(\"([^\"]*)\"\\))?");

    /** The {@code GET} paths of {@code aSource} whose handler body calls {@code access.read(}. */
    static List<String> readGets(String aSource)
    {
        Matcher c = CLASS_PATH.matcher(aSource);
        String base = c.find() ? c.group(1) : "";
        List<String> out = new ArrayList<>();
        Matcher h = HANDLER.matcher(aSource);
        List<int[]> starts = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        while (h.find())
        {
            starts.add(new int[]
            {
                    h.start(), "GetMapping".equals(h.group(1)) ? 1 : 0
            });
            paths.add(h.group(2) == null ? "" : h.group(2));
        }
        for (int i = 0; i < starts.size(); i++)
        {
            int end = i + 1 < starts.size() ? starts.get(i + 1)[0] : aSource.length();
            String body = aSource.substring(starts.get(i)[0], end);
            if (starts.get(i)[1] == 1 && body.contains("access.read("))
            {
                out.add(base + paths.get(i));
            }
        }
        return out;
    }


    @Test
    void everyReadGetIsListed() throws IOException
    {
        Path web = Path.of(System.getProperty("projectBasedir", "."),
                "src/main/java/net/cumba/corej/editor/web");
        Set<String> listed = Set.of(SecurityConfig.READ_GETS);
        List<String> missing = new ArrayList<>();
        int seen = 0;
        try (Stream<Path> files = Files.list(web))
        {
            for (Path f : files.filter(p -> p.toString().endsWith("Controller.java")).toList())
            {
                for (String path : readGets(Files.readString(f, StandardCharsets.UTF_8)))
                {
                    seen++;
                    if (!listed.contains(path))
                    {
                        missing.add(f.getFileName() + ": GET " + path);
                    }
                }
            }
        }
        assertEquals(List.of(), missing, "access.read GETs missing from READ_GETS");
        assertTrue(seen >= 8, "the scan found " + seen + " read GETs: "
                + Arrays.toString(SecurityConfig.READ_GETS));
    }


    /** The scan must see an unlisted read GET, or the test above is a tautology. */
    @Test
    void theScanSeesAReadGetAndIgnoresOtherHandlers()
    {
        String source = """
                @RestController
                @RequestMapping("/api")
                public class XController
                {
                    @GetMapping("/engine/new")
                    public Object a() { return access.read(u, r, v -> v); }

                    @GetMapping("/session-only")
                    public Object b() { return service.thing(); }

                    @PostMapping("/engine/post")
                    public Object c() { return access.read(u, r, v -> v); }
                }
                """;
        assertEquals(List.of("/api/engine/new"), readGets(source));
        assertEquals(List.of("/api/files"),
                readGets("@RequestMapping(\"/api/files\")\npublic class F {\n@GetMapping\n"
                        + "Object g() { return access.read(a, b, c); }\n}\n"));
    }
}
