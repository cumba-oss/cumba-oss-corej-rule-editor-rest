package net.cumba.corej.editor.web;

import static net.cumba.corej.editor.web.ApiTestSupport.CSRF_HEADER;
import static net.cumba.corej.editor.web.ApiTestSupport.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import net.cumba.corej.authoring.RuleIdMapPackaging;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.PackageFixtures;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.TestDirs;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * PLAN-feature-rule-editor-packaging P5 (RV-Q42-Q43 M1): the editor's export of the REAL corpus
 * equals the corpus build's own trees at the same head — every package of the release shape against
 * {@code target/rules-release}, the DRAFT-inclusive shape against {@code target/rules}:
 * {@code packages.json}, every package file and {@code LICENSE} byte for byte, {@code source/}
 * excluded by name (PK-C8; the expected side is built with {@code -Dcorpus.provenance=false}, so
 * its {@code packages.json} has no {@code corpus} key either). The export runs the real path: a
 * remote whose default branch holds the corpus's {@code rules-src/} and its id-map registers, an
 * editor session on it, {@code POST /api/packages/export}, the run pool's child worker — at the
 * shipped {@code editor.run.*} defaults (heap cap, timeout), so a corpus that outgrew them is red
 * here. Each export prints its wall time (the plan's "Export cost" risk). The anonymous pool is not
 * exercised here: a whole-corpus export does not reliably fit its 20 s timeout (P5 measured a
 * worker of 15–28 s on a loaded machine); the anonymous path's bytes are
 * {@link PackageExportTest}'s.
 *
 * <p>
 * The trees come from a corpus build (they are not in this repository):
 * <ul>
 * <li>{@value #RELEASE_DIR} — the corpus clone's {@code target/rules-release};</li>
 * <li>{@value #RULES_DIR} — its {@code target/rules} (default: the release tree's sibling
 * {@code rules});</li>
 * <li>{@value #ROOT_DIR} — the clone whose {@code rules-src/} and registers seed the branch, the
 * commit the trees were built from (default: the release tree's grandparent, {@code <clone>});</li>
 * <li>{@value #REQUIRED}{@code =true} — a missing tree FAILS instead of skipping (the pack check
 * and any gate that means to run this test pass it; without it, e.g. in this repository's own CI,
 * the class skips).</li>
 * </ul>
 */
@Tag("slow")
@SpringBootTest
@AutoConfigureMockMvc
@Import(ApiTestSupport.Fakes.class)
@ExtendWith(HomeStaysCleanExtension.class)
class PackageExportRealCorpusTest
{

    /** The corpus build's release tree ({@code target/rules-release}). */
    static final String RELEASE_DIR = "corpus.release.dir";

    /** The corpus build's DRAFT-inclusive tree ({@code target/rules}). */
    static final String RULES_DIR = "corpus.rules.dir";

    /** The corpus clone the trees were built from: its {@code rules-src/} and registers. */
    static final String ROOT_DIR = "corpus.root.dir";

    /** {@code true}: a missing tree fails the class instead of skipping it. */
    static final String REQUIRED = "corpus.release.required";

    /** Q11's provenance bundle in the release tree: not the editor's (PK-C8), excluded by name. */
    static final String SOURCE_BUNDLE = "source";

    /** The id-map registers the editor reads from the branch (PK-C9). */
    static final List<String> REGISTERS = List.of(RuleIdMapPackaging.REGISTER_FILE,
            RuleIdMapPackaging.BASELINE_FILE);

    /** Where the corpus is, resolved by {@link #theCorpusTreesAreThere()}. */
    private record Corpus(Path root, Path release, Path rules)
    {
    }

    private static @Nullable Corpus corpus;

    private static @Nullable RemoteRepo remote;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeForge forge;

    @Autowired
    private EditorProperties properties;

    /**
     * Before the application context: the three trees are there, or the class skips — or fails,
     * under {@value #REQUIRED}.
     */
    @BeforeAll
    static void theCorpusTreesAreThere()
    {
        boolean required = Boolean.getBoolean(REQUIRED);
        String release = System.getProperty(RELEASE_DIR, "");
        List<String> missing = new ArrayList<>();
        if (release.isBlank())
        {
            missing.add(RELEASE_DIR + " is not set");
        }
        else
        {
            Path releaseDir = Path.of(release).toAbsolutePath().normalize();
            Path rulesDir = path(RULES_DIR, releaseDir.resolveSibling("rules"));
            Path parent = releaseDir.getParent();
            Path rootDir = path(ROOT_DIR, parent == null ? releaseDir : parent.getParent());
            check(missing, RELEASE_DIR, releaseDir, "packages.json");
            check(missing, RULES_DIR, rulesDir, "packages.json");
            check(missing, ROOT_DIR, rootDir, CorpusLayout.CHECKS);
            check(missing, ROOT_DIR, rootDir, "rules-src/package-standards.json");
            corpus = new Corpus(rootDir, releaseDir, rulesDir);
        }
        if (!missing.isEmpty())
        {
            corpus = null;
            if (required)
            {
                fail(REQUIRED + "=true, but the corpus trees are missing: " + missing);
            }
            Assumptions.abort("no corpus build to compare with (" + missing + "); pass "
                    + RELEASE_DIR + " (and " + REQUIRED + "=true to make this a failure)");
        }
    }


    private static Path path(String aProperty, @Nullable Path aDefault)
    {
        String value = System.getProperty(aProperty, "");
        if (!value.isBlank())
        {
            return Path.of(value).toAbsolutePath().normalize();
        }
        return aDefault == null ? Path.of(aProperty) : aDefault;
    }


    private static void check(List<String> someMissing, String aProperty, Path aDir, String aChild)
    {
        if (!Files.exists(aDir.resolve(aChild)))
        {
            someMissing.add(aProperty + ": no " + aChild + " in " + aDir);
        }
    }


    private static Corpus corpus()
    {
        Corpus c = corpus;
        if (c == null)
        {
            throw new IllegalStateException("the corpus was not resolved before the context");
        }
        return c;
    }


    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        // no editor.run.* here: the export runs at the shipped defaults
        aRegistry.add("editor.repository.url", () -> remote().url());
        aRegistry.add("editor.workspace-root",
                () -> ApiTestSupport.root().resolve("workspaces-real-corpus").toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
    }


    /**
     * The remote (one per JVM, under {@code target}): its default branch holds the miniature
     * corpus's non-rule files with the real corpus's {@code rules-src/} and id-map registers over
     * them, byte for byte as the clone holds them.
     */
    static synchronized RemoteRepo remote()
    {
        if (remote == null)
        {
            try
            {
                remote = create(TestDirs.create("rule-editor-real-corpus-").resolve("remote"));
            }
            catch (IOException | GitAPIException e)
            {
                throw new IllegalStateException(e);
            }
        }
        return remote;
    }


    // the seed's Git belongs to the RemoteRepo, which closes it
    @SuppressWarnings("PMD.CloseResource")
    private static RemoteRepo create(Path aDir) throws IOException, GitAPIException
    {
        RemoteRepo r = RemoteRepo.create(aDir);
        Git git = r.seed();
        for (String path : RemoteRepo.INITIAL_FILES.keySet())
        {
            if (path.startsWith(CorpusLayout.CHECKS + "/")
                    || path.startsWith(CorpusLayout.DOCS + "/")
                    || path.startsWith(CorpusLayout.SCENARIOS + "/"))
            {
                git.rm().addFilepattern(path).call();
            }
        }
        Path root = corpus().root();
        copyTree(root.resolve("rules-src"), r.seedDir().resolve("rules-src"));
        for (String register : REGISTERS)
        {
            Path source = root.resolve(register);
            if (Files.exists(source))
            {
                Path target = r.seedDir().resolve(register);
                Files.createDirectories(target.getParent());
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                git.add().addFilepattern(register).call();
            }
        }
        git.add().addFilepattern("rules-src").call();
        r.commitAndPush(RemoteRepo.DEFAULT_BRANCH, Map.of(), "the real corpus");
        return r;
    }


    private static void copyTree(Path aFrom, Path aTo) throws IOException
    {
        try (Stream<Path> walk = Files.walk(aFrom))
        {
            for (Path p : walk.filter(Files::isRegularFile).toList())
            {
                Path target = aTo.resolve(aFrom.relativize(p).toString());
                Files.createDirectories(target.getParent());
                Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }


    /**
     * A tree's files, relative path → bytes, without {@value #SOURCE_BUNDLE}/ (PK-C8: excluded by
     * name, the editor cannot produce it).
     */
    static Map<String, byte[]> tree(Path aRoot)
    {
        Map<String, byte[]> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(aRoot))
        {
            for (Path p : walk.filter(Files::isRegularFile).toList())
            {
                Path rel = aRoot.relativize(p);
                if (!SOURCE_BUNDLE.equals(rel.getName(0).toString()))
                {
                    out.put(rel.toString().replace('\\', '/'), Files.readAllBytes(p));
                }
            }
        }
        catch (IOException e)
        {
            throw new UncheckedIOException(e);
        }
        return out;
    }


    /**
     * Every package of the DRAFT-inclusive tree's manifest (the release shape leaves out DRAFT), or
     * only those of one family.
     */
    private static String selection(boolean anIncludeDraft, @Nullable String aFamily)
    {
        JsonNode manifest = JSON.readTree(
                new String(tree(corpus().rules()).get("packages.json"), StandardCharsets.UTF_8));
        List<String> refs = new ArrayList<>();
        for (JsonNode p : manifest.path("packages"))
        {
            if (aFamily != null && !aFamily.equals(p.path("family").asString()))
            {
                continue;
            }
            refs.add("{\"family\":\"" + p.path("family").asString() + "\",\"standard\":\""
                    + p.path("standard").asString() + "\",\"version\":\""
                    + p.path("version").asString() + "\"}");
        }
        return "{\"packages\":[" + String.join(",", refs) + "],\"includeDraft\":" + anIncludeDraft
                + "}";
    }


    /** A new editor's export of every package, timed and printed. */
    private Map<String, byte[]> export(String aShape, String aSelection) throws Exception
    {
        MockHttpSession session = ApiTestSupport.login(mvc,
                ApiTestSupport.account(forge, true, true));
        String csrf = ApiTestSupport.csrf(mvc, session);
        Duration timeout = properties.getRun().getTimeout();
        long t0 = System.nanoTime();
        MvcResult r = mvc
                .perform(post("/api/packages/export").session(session).header(CSRF_HEADER, csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(aSelection))
                .andReturn();
        long millis = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        assertEquals("application/zip", r.getResponse().getContentType());
        JsonNode summary = JSON
                .readTree(r.getResponse().getHeader(PackageController.EXPORT_REPORT_HEADER));
        System.out.println("[P5 export cost] " + aShape + ": " + summary.path("packages").asInt()
                + " packages, " + summary.path("rules").asInt() + " rules, "
                + r.getResponse().getContentAsByteArray().length + " zip bytes, " + millis
                + " ms wall (timeout " + timeout.toMillis() + " ms, max-heap "
                + properties.getRun().getMaxHeap() + ")");
        return PackageFixtures.unzip(r.getResponse().getContentAsByteArray());
    }


    /** The zip equals the corpus build's tree: the same files, each byte for byte. */
    private static void assertSameTree(Path anExpected, Map<String, byte[]> aZip)
    {
        Map<String, byte[]> expected = tree(anExpected);
        assertTrue(expected.containsKey("packages.json") && expected.containsKey("LICENSE"),
                anExpected + " is no package tree");
        assertEquals(expected.keySet(), aZip.keySet(), "the files of " + anExpected);
        List<String> differing = new ArrayList<>();
        expected.forEach((file, bytes) ->
        {
            if (!Arrays.equals(bytes, aZip.get(file)))
            {
                differing.add(file);
            }
        });
        assertEquals(List.of(), differing, "files differing from " + anExpected);
    }


    @Test
    void theReleaseExportOfTheRealCorpusEqualsTheCorpusBuildsReleaseTree() throws Exception
    {
        Map<String, byte[]> zip = export("release", selection(false, null));
        assertSameTree(corpus().release(), zip);
        assertFalse(JSON.readTree(new String(zip.get("packages.json"), StandardCharsets.UTF_8))
                .has("corpus"), "PK-C8: no corpus provenance");
    }


    @Test
    void theDraftInclusiveExportOfTheRealCorpusEqualsTheCorpusBuildsFullTree() throws Exception
    {
        assertSameTree(corpus().rules(), export("full", selection(true, null)));
    }


    /**
     * Lane-2 review M1 (b): an export of one family copies only that family's directories — and
     * still produces each of its packages byte for byte as the corpus build does (no member lost to
     * the selective copy).
     */
    @Test
    void aSingleFamilysExportEqualsTheCorpusBuildsPackagesOfThatFamily() throws Exception
    {
        String family = "FDA";
        Map<String, byte[]> zip = export("family " + family, selection(false, family));
        Map<String, byte[]> expected = tree(corpus().release());
        List<String> differing = new ArrayList<>();
        int packages = 0;
        for (String file : zip.keySet())
        {
            if ("packages.json".equals(file) || "LICENSE".equals(file))
            {
                continue;
            }
            packages++;
            assertTrue(file.startsWith("rules-" + family.toLowerCase(Locale.ROOT) + "-"), file);
            if (!Arrays.equals(expected.get(file), zip.get(file)))
            {
                differing.add(file);
            }
        }
        long expectedPackages = expected.keySet().stream()
                .filter(f -> f.startsWith("rules-" + family.toLowerCase(Locale.ROOT) + "-"))
                .count();
        assertTrue(packages > 0, "a vacuous family export");
        assertEquals(expectedPackages, packages, "the family's packages");
        assertEquals(List.of(), differing, "packages differing from the corpus build's");
    }
}
