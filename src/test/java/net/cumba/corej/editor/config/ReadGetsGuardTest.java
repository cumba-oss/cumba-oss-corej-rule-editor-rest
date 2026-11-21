package net.cumba.corej.editor.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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
 * {@code access.read(}, its path the class's {@code @RequestMapping} plus the method's. The
 * comparison is exact (final review R1 L4, replacing a floor of eight that let one of nine go
 * unseen): the scanned paths without {@link #EDIT_MODE_GETS}, together with
 * {@link #KNOWN_EXCEPTIONS}, are {@code READ_GETS}. An edit-mode GET's handler would not serve the
 * anonymous viewer, so its {@code 401} is the intended answer.
 */
class ReadGetsGuardTest
{

    /**
     * {@code READ_GETS} entries the scan cannot see, each with why: a read GET that serves no
     * repository, so it never calls {@code access.read(}.
     */
    static final Map<String, String> KNOWN_EXCEPTIONS = Map.of("/api/engine/ct",
            "EngineController.codelist reads the metadata store's CT, no repository");

    /**
     * Read GETs the scan sees that {@code READ_GETS} must NOT list, each with why: a handler that
     * reads the view through {@code access.read(} but serves only a session in edit mode, so the
     * anonymous viewer is refused by design. The scan holds each to its reason: the handler's body
     * calls {@code requireEditMode()}.
     */
    static final Map<String, String> EDIT_MODE_GETS = Map.of("/api/templates/rule",
            "TemplateController.rule starts a new rule: the action is hidden in read-only mode "
                    + "(PLAN-feature-rule-editor-add-rule-action 3.4) and a read-only session "
                    + "gets 403 READ_ONLY, so an anonymous viewer gets 401");

    private static final Pattern CLASS_PATH = Pattern.compile(
            "@RequestMapping\\(\"([^\"]*)\"\\)\\s*(?:@\\w+(?:\\([^)]*\\))?\\s*)*public class");

    /** A handler annotation; group 2 is the GET path when the annotation is a GET with one. */
    private static final Pattern HANDLER = Pattern.compile(
            "@(GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)(?:\\(\"([^\"]*)\"\\))?");

    /** The {@code GET} paths of {@code aSource} whose handler body calls {@code access.read(}. */
    static List<String> readGets(String aSource)
    {
        return readGets(aSource, false);
    }


    /**
     * The {@code GET} paths of {@code aSource} whose handler body calls {@code access.read(} and,
     * when {@code aEditModeOnly}, also {@code requireEditMode()}.
     */
    static List<String> readGets(String aSource, boolean aEditModeOnly)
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
            if (starts.get(i)[1] == 1 && body.contains("access.read(")
                    && (!aEditModeOnly || body.contains("requireEditMode()")))
            {
                out.add(base + paths.get(i));
            }
        }
        return out;
    }


    /**
     * What keeps {@code scanned} without {@code editMode}, together with {@code exceptions}, from
     * being {@code listed}: a scanned read GET {@code listed} lacks that is not an edit-mode GET, a
     * listed entry neither scanned nor a known exception (stale, or a read GET the scan went blind
     * to), a known exception that is scanned after all or no longer listed (a stale exception), and
     * an edit-mode GET that is listed or whose handler is not in {@code editModeScanned} (it no
     * longer reads, or no longer requires edit mode, so its reason is gone). Empty when they agree.
     */
    static List<String> drift(Collection<String> scanned, Collection<String> editModeScanned,
            Set<String> exceptions, Set<String> editMode, Set<String> listed)
    {
        List<String> out = new ArrayList<>();
        for (String path : new TreeSet<>(scanned))
        {
            if (!listed.contains(path) && !editMode.contains(path))
            {
                out.add("missing from READ_GETS: " + path);
            }
            if (exceptions.contains(path))
            {
                out.add("a known exception the scan sees: " + path);
            }
        }
        for (String path : new TreeSet<>(listed))
        {
            if (!scanned.contains(path) && !exceptions.contains(path))
            {
                out.add("listed, neither scanned nor a known exception: " + path);
            }
        }
        for (String path : new TreeSet<>(exceptions))
        {
            if (!listed.contains(path))
            {
                out.add("a known exception READ_GETS no longer lists: " + path);
            }
        }
        for (String path : new TreeSet<>(editMode))
        {
            if (listed.contains(path))
            {
                out.add("an edit-mode GET READ_GETS lists: " + path);
            }
            if (!editModeScanned.contains(path))
            {
                out.add("an edit-mode GET the scan does not see require edit mode: " + path);
            }
        }
        return out;
    }


    @Test
    void everyReadGetIsListed() throws IOException
    {
        Path web = Path.of(System.getProperty("projectBasedir", "."),
                "src/main/java/net/cumba/corej/editor/web");
        List<String> scanned = new ArrayList<>();
        List<String> editModeScanned = new ArrayList<>();
        try (Stream<Path> files = Files.list(web))
        {
            for (Path f : files.filter(p -> p.toString().endsWith("Controller.java")).toList())
            {
                String source = Files.readString(f, StandardCharsets.UTF_8);
                scanned.addAll(readGets(source));
                editModeScanned.addAll(readGets(source, true));
            }
        }
        assertFalse(scanned.isEmpty(), "the scan found no read GET under " + web);
        assertEquals(List.of(),
                drift(scanned, editModeScanned, KNOWN_EXCEPTIONS.keySet(), EDIT_MODE_GETS.keySet(),
                        Set.of(SecurityConfig.READ_GETS)),
                "the scanned read GETs without the edit-mode ones, and the known exceptions, must"
                        + " be READ_GETS, exactly");
    }


    /**
     * The exact comparison's planted controls: each way the two sides can part is reported, and
     * agreement reports nothing.
     */
    @Test
    void theComparisonReportsEveryWayTheSidesPart()
    {
        Set<String> exceptions = Set.of("/api/x");
        Set<String> editMode = Set.of("/api/e");
        List<String> editScanned = List.of("/api/e");
        assertEquals(List.of(), drift(List.of("/api/a", "/api/b", "/api/e"), editScanned,
                exceptions, editMode, Set.of("/api/a", "/api/b", "/api/x")));
        assertEquals(List.of("missing from READ_GETS: /api/c"),
                drift(List.of("/api/a", "/api/c", "/api/e"), editScanned, exceptions, editMode,
                        Set.of("/api/a", "/api/x")));
        assertEquals(List.of("listed, neither scanned nor a known exception: /api/b"),
                drift(List.of("/api/a", "/api/e"), editScanned, exceptions, editMode,
                        Set.of("/api/a", "/api/b", "/api/x")));
        assertEquals(List.of("a known exception the scan sees: /api/x"),
                drift(List.of("/api/a", "/api/e", "/api/x"), editScanned, exceptions, editMode,
                        Set.of("/api/a", "/api/x")));
        assertEquals(List.of("a known exception READ_GETS no longer lists: /api/x"), drift(
                List.of("/api/a", "/api/e"), editScanned, exceptions, editMode, Set.of("/api/a")));
        assertEquals(List.of("an edit-mode GET READ_GETS lists: /api/e"),
                drift(List.of("/api/a", "/api/e"), editScanned, exceptions, editMode,
                        Set.of("/api/a", "/api/e", "/api/x")));
        // the handler dropped its edit-mode check: still a read GET, so READ_GETS must list it
        assertEquals(List.of("missing from READ_GETS: /api/e"), drift(List.of("/api/a", "/api/e"),
                List.of(), exceptions, Set.of(), Set.of("/api/a", "/api/x")));
        assertEquals(List.of("an edit-mode GET the scan does not see require edit mode: /api/e"),
                drift(List.of("/api/a", "/api/e"), List.of(), exceptions, editMode,
                        Set.of("/api/a", "/api/x")));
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
        assertEquals(List.of(), readGets(source, true));
        assertEquals(List.of("/api/t/rule"),
                readGets("@RequestMapping(\"/api/t\")\npublic class T {\n@GetMapping(\"/rule\")\n"
                        + "Object r() { aUser.requireEditMode(); return access.read(a, b, c); }\n"
                        + "@GetMapping(\"/other\")\nObject o() { return access.read(a, b, c); }\n}\n",
                        true));
        assertEquals(List.of("/api/files"),
                readGets("@RequestMapping(\"/api/files\")\npublic class F {\n@GetMapping\n"
                        + "Object g() { return access.read(a, b, c); }\n}\n"));
    }
}
