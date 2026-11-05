package net.cumba.corej.editor.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.cumba.cdisc.metadata.store.pickle.HttpArchivePickleSource;
import net.cumba.cdisc.metadata.store.seed.CdiscLibraryAccess;
import net.cumba.cdisc.metadata.store.seed.PickleStoreSeeder;
import net.cumba.cdisc.metadata.store.seed.StoreSeedOptions;
import net.cumba.cdisc.metadata.store.seed.StoreSeedReport;
import net.cumba.cdisc.metadata.store.seed.WebApiStoreSeeder;
import net.cumba.corej.editor.config.EditorProperties.SeedType;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The production {@link StoreSeedSource}: the engine's own seeders, exactly as the coreJ CLI's
 * {@code --seed-cache} / {@code --seed-cache-from-api} drive them
 * ({@code CdiscValidate.seedCache}).
 *
 * <ul>
 * <li>{@code GITHUB_PKL}: {@link PickleStoreSeeder} over an {@link HttpArchivePickleSource} of
 * {@link HttpArchivePickleSource#DEFAULT_REPO_URI} at the configured tag, pickles under
 * {@link HttpArchivePickleSource#DEFAULT_REPO_PATH} — no key needed.</li>
 * <li>{@code API}: {@link WebApiStoreSeeder} over {@link CdiscLibraryAccess#open} with OUR key,
 * passed programmatically (never through {@code CDISC_API_KEY}, never into the process
 * environment).</li>
 * </ul>
 *
 * <p>
 * ⛔ This is a SEEDER flow — the one place the editor may read the pickle or the web API
 * (databrowser-meta CLAUDE.md, "CDISC Library content comes from OUR metadata store"); everything
 * else reads the store it writes. The scratch it needs (the extracted pickles, ~420 MB; the API's
 * response cache) lives in a hidden directory beside the staging file, i.e. on the store's volume,
 * and is removed afterwards.
 * </p>
 */
@Component
public class EngineStoreSeedSource implements StoreSeedSource
{

    /** {@code WebApiStoreSeeder.fetchProduct}'s failure wording. */
    private static final Pattern FETCH_FAILED = Pattern.compile(": fetching \\S+ failed \\(");

    /**
     * The engine seed proper, given the request, the options and the scratch directory (visible for
     * tests, PLAN-test-seams-flb TS-12b): {@link EngineStoreSeedSource#seed} owns the options, the
     * scratch and the outcome, the seeder only the engine call. The production one is
     * {@link EngineStoreSeedSource#engineSeeder}.
     */
    @FunctionalInterface
    interface Seeder
    {

        StoreSeedReport seed(Request aRequest, StoreSeedOptions aOptions, Path aScratch)
            throws IOException;
    }

    private final Seeder seeder;

    /**
     * The production source: pickles from the engine's default pickle repository, the API seed
     * through the CDISC Library client's default base URL.
     */
    @Autowired
    public EngineStoreSeedSource()
    {
        this(HttpArchivePickleSource.DEFAULT_REPO_URI, null);
    }


    /**
     * @param aRepoUri
     *            the repository the pickles come from
     * @param aApiBaseUrl
     *            the CDISC Library base URL (https); null = the CDISC Library itself, never the
     *            environment's CDISC_API_URL
     */
    EngineStoreSeedSource(String aRepoUri, @Nullable String aApiBaseUrl)
    {
        this(engineSeeder(aRepoUri, aApiBaseUrl));
    }


    /**
     * @param aSeeder
     *            the engine seed proper (visible for tests, TS-12b)
     */
    EngineStoreSeedSource(Seeder aSeeder)
    {
        seeder = aSeeder;
    }


    @Override
    public Outcome seed(Request aRequest, Path aStaging) throws IOException
    {
        StoreSeedOptions options = StoreSeedOptions.of(aStaging).withRefresh(true)
                .withFetchedAt(Instant.now().toString())
                .withCodetablesDir(aRequest.codetablesDir());
        Path dir = aStaging.toAbsolutePath().getParent();
        if (dir == null)
        {
            throw new IOException("the staging file has no directory");
        }
        // named after the store, so StoreSeeding's sweep finds a killed run's leftover (LOW-5)
        Path scratch = Files.createTempDirectory(dir, StoreSeeding.scratchPrefix(aStaging));
        try
        {
            StoreSeedReport report = seeder.seed(aRequest, options, scratch);
            return outcome(report.summary(), report.productsSeeded() + report.productsCarried(),
                    report.ctPackagesFetched() + report.ctPackagesCarried(),
                    report.ctPackagesMissed(), report.warnings(), detailLines(report),
                    report.sourceRef());
        }
        finally
        {
            deleteTree(scratch);
        }
    }


    /**
     * The report's detail lines, then its {@code codetables: } lines (G-350): what the store's
     * codetables part now holds, or why it holds none — INFO lines, never warnings.
     */
    static List<String> detailLines(StoreSeedReport aReport)
    {
        List<String> lines = new ArrayList<>(aReport.details());
        lines.addAll(aReport.codetableLines());
        return lines;
    }


    /**
     * The production {@link Seeder}: the API seed (a key is required) through
     * {@link CdiscLibraryAccess#open} and {@link WebApiStoreSeeder}, else the pickle seed through
     * an {@link HttpArchivePickleSource} and {@link PickleStoreSeeder}.
     *
     * @param aRepoUri
     *            the repository the pickles come from
     * @param aApiBaseUrl
     *            the CDISC Library base URL (https); null = the CDISC Library itself, never the
     *            environment's CDISC_API_URL
     */
    static Seeder engineSeeder(String aRepoUri, @Nullable String aApiBaseUrl)
    {
        return (aRequest, aOptions, aScratch) ->
        {
            if (aRequest.type() == SeedType.API)
            {
                String key = aRequest.apiKey();
                if (key == null || key.isBlank())
                {
                    throw new IOException("no CDISC Library API key is configured"
                            + " (editor.store.seed.api-key / EDITOR_STORE_SEED_API_KEY)");
                }
                // no response cache (PLAN-feature-seed-from-cdisc-api SC-Q4 / SD-17): the scratch
                // directory serves the pickle path only; a non-https URL is refused by the seed
                CdiscLibraryAccess access = CdiscLibraryAccess.open(key, aApiBaseUrl);
                return new WebApiStoreSeeder(access).seed(aOptions);
            }
            try (HttpArchivePickleSource source = new HttpArchivePickleSource(aRepoUri,
                    aRequest.tag(), HttpArchivePickleSource.DEFAULT_REPO_PATH, null, aScratch))
            {
                return new PickleStoreSeeder(source).seed(aOptions);
            }
        };
    }


    /**
     * The outcome of an engine seed, its warnings split into FETCH failures (the source failed to
     * deliver: the store is incomplete, MED-1) and content warnings; its detail lines passed
     * through (PLAN-seed-sendig-dart-1-2 confirmation look L-c: a seed supplement that REPLACED a
     * copy is reported only there, never in the summary or as a warning).
     */
    static Outcome outcome(String aSummary, int aProducts, int aCtPackages, List<String> aMissed,
            List<String> aWarnings, List<String> aDetails, @Nullable String aSourceRef)
    {
        List<String> failures = new ArrayList<>();
        List<String> content = new ArrayList<>();
        for (String w : aWarnings)
        {
            (isFetchFailure(w) ? failures : content).add(w);
        }
        return new Outcome(aSummary, aProducts, aCtPackages, aMissed, failures, content, aDetails,
                aSourceRef);
    }


    /**
     * Whether a seeder warning reports a FETCH that threw, i.e. a transient failure a later seed
     * may not have — as opposed to a content warning (a footnote marker, an empty projection, a CT
     * package the source does not offer at all). ⚠ The engine reports these only as text, so this
     * matches its two wordings: {@code WebApiStoreSeeder.fetchProduct} ("&lt;key&gt;: fetching
     * &lt;href&gt; failed (…) - skipped") and {@code SeedRun.acquireCtPackages} ("&lt;id&gt;:
     * source failed delivering the CT package (…)"); {@code StoreSeedingTest} pins both wordings.
     */
    static boolean isFetchFailure(String aWarning)
    {
        return aWarning.contains(": source failed delivering the CT package (")
                || FETCH_FAILED.matcher(aWarning).find();
    }


    /** Removes a scratch directory; a leftover is harmless (next seed's sweep), never fatal. */
    static void deleteTree(Path aDir)
    {
        if (!Files.exists(aDir))
        {
            return;
        }
        try (Stream<Path> walk = Files.walk(aDir))
        {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList())
            {
                Files.deleteIfExists(p);
            }
        }
        catch (IOException e)
        {
            StoreSeeding.LOG.warn("seed scratch {} not removed: {}", aDir, e.getMessage());
        }
    }
}
