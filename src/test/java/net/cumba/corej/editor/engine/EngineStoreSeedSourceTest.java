package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.cumba.cdisc.metadata.store.seed.StoreSeedOptions;
import net.cumba.cdisc.metadata.store.seed.StoreSeedReport;
import net.cumba.corej.editor.config.EditorProperties.SeedType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The production source around the engine's seeders (PLAN-test-seams-flb TS-12b): what
 * {@link EngineStoreSeedSource#seed} hands the seeder — the request, refresh options on the staging
 * file, a scratch directory on the store's volume — and what it makes of the engine's report: the
 * products and CT packages SUMMED over fresh and carried, the warnings split into fetch failures
 * and content, the scratch removed whatever the seed did. The two engine branches themselves (the
 * API key check, an unreachable source) are pinned in {@link StoreSeedingTest}.
 */
class EngineStoreSeedSourceTest
{

    private static final StoreSeedSource.Request REQUEST = new StoreSeedSource.Request(
            SeedType.GITHUB_PKL, "v0.17.1", null);

    private static final String FETCH_FAILURE = "CDASH 2.2: fetching /mdr/cdash/2-2 failed"
            + " (timeout) - skipped";

    private static final String CT_FAILURE = "sdtmct-2024-03-29: source failed delivering the CT"
            + " package (503)";

    /** A report of distinct counts, so a sum can never be mistaken for a single addend. */
    private static StoreSeedReport report(Path aTarget)
    {
        return new StoreSeedReport(3, 4, 5, 6, List.of("CT-MISSED"),
                List.of(FETCH_FAILURE, "a content warning", CT_FAILURE), "the source ref", aTarget,
                0L, StoreSeedReport.Normalisations.NONE, List.of(), List.of("stale erratum"),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }


    @Test
    void theOutcomeSumsFreshAndCarriedAndSplitsTheWarnings(@TempDir Path aDir) throws IOException
    {
        Path staging = aDir.resolve("metadata-store.zip.seed-staging-1");
        List<Path> scratches = new ArrayList<>();
        List<StoreSeedOptions> options = new ArrayList<>();
        StoreSeedReport[] given = new StoreSeedReport[1];
        Instant before = Instant.now();
        EngineStoreSeedSource source = new EngineStoreSeedSource((aRequest, aOptions, aScratch) ->
        {
            assertSame(REQUEST, aRequest, "the request is passed through");
            assertTrue(Files.isDirectory(aScratch), "the scratch exists while the seed runs");
            Files.writeString(aScratch.resolve("extracted.pkl"), "pickle");
            scratches.add(aScratch);
            options.add(aOptions);
            given[0] = report(aOptions.target());
            return given[0];
        });

        StoreSeedSource.Outcome o = source.seed(REQUEST, staging);

        assertEquals(3 + 4, o.products(), "products seeded + carried");
        assertEquals(5 + 6, o.ctPackages(), "CT packages fetched + carried");
        assertEquals(List.of("CT-MISSED"), o.ctPackagesMissed());
        assertEquals(List.of(FETCH_FAILURE, CT_FAILURE), o.fetchFailures());
        assertEquals(List.of("a content warning"), o.warnings());
        assertFalse(o.complete());
        assertEquals(given[0].summary(), o.summary());
        assertEquals(given[0].details(), o.details());
        assertFalse(o.details().isEmpty(), "the stale erratum is a detail line");
        assertEquals("the source ref", o.sourceRef());

        StoreSeedOptions opts = options.get(0);
        assertEquals(staging, opts.target(), "the seed writes the staging file");
        assertTrue(opts.refresh(), "an editor seed always refreshes");
        Instant fetched = Instant.parse(opts.fetchedAt());
        assertFalse(fetched.isBefore(before), "fetched now: " + fetched);
        Path scratch = scratches.get(0);
        assertEquals(aDir.toAbsolutePath(), scratch.getParent(), "on the store's volume");
        assertTrue(scratch.getFileName().toString()
                .startsWith("metadata-store.zip" + StoreSeeding.SCRATCH_INFIX), scratch.toString());
        assertFalse(Files.exists(scratch), "the scratch is removed after the seed");
    }


    /**
     * G-350: the request's codetables folder reaches the seed options, and the report's
     * {@code codetables:} lines follow its detail lines in the outcome (logged, never warnings).
     */
    @Test
    void theCodetablesFolderReachesTheSeedAndItsLinesTheDetails(@TempDir Path aDir)
        throws IOException
    {
        Path folder = aDir.resolve("codetables");
        StoreSeedSource.Request request = new StoreSeedSource.Request(SeedType.GITHUB_PKL,
                "v0.17.1", null, folder);
        List<StoreSeedOptions> options = new ArrayList<>();
        StoreSeedReport[] given = new StoreSeedReport[1];
        EngineStoreSeedSource source = new EngineStoreSeedSource((aRequest, aOptions, aScratch) ->
        {
            options.add(aOptions);
            given[0] = new StoreSeedReport(3, 4, 5, 6, List.of(), List.of(), "ref",
                    aOptions.target(), 0L, StoreSeedReport.Normalisations.NONE, List.of(),
                    List.of("stale erratum"), List.of(), List.of(), List.of(), List.of(), List.of(),
                    List.of(),
                    List.of("codetables: read 1 editions from " + folder + ": DD@2023-06-30"));
            return given[0];
        });

        StoreSeedSource.Outcome o = source.seed(request,
                aDir.resolve("metadata-store.zip.seed-staging-3"));

        assertEquals(folder, options.get(0).codetablesDir());
        List<String> expected = new ArrayList<>(given[0].details());
        expected.add("codetables: read 1 editions from " + folder + ": DD@2023-06-30");
        assertFalse(given[0].details().isEmpty(), "the stale erratum is a detail line");
        assertEquals(expected, o.details());
        assertEquals(List.of(), o.warnings());
        assertEquals("Request[type=GITHUB_PKL, tag=v0.17.1, codetablesDir=" + folder + "]",
                request.toString());
    }


    @Test
    void aFailingSeedLeavesNoScratch(@TempDir Path aDir) throws IOException
    {
        Path staging = aDir.resolve("metadata-store.zip.seed-staging-2");
        EngineStoreSeedSource source = new EngineStoreSeedSource((aRequest, aOptions, aScratch) ->
        {
            Files.createDirectories(aScratch.resolve("pickles/sdtmig"));
            Files.writeString(aScratch.resolve("pickles/sdtmig/3-4.pkl"), "half a pickle");
            throw new IOException("the source went away");
        });
        IOException e = assertThrows(IOException.class, () -> source.seed(REQUEST, staging));
        assertEquals("the source went away", e.getMessage());
        assertEquals(List.of(), StoreSeedingTest.names(aDir), "the scratch is removed");
    }
}
