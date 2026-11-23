package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.read.ListAppender;
import com.sun.management.UnixOperatingSystemMXBean;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.cumba.cdisc.metadata.store.CodetableState;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.pickle.LocalPickleSource;
import net.cumba.cdisc.metadata.store.seed.PickleStoreSeeder;
import net.cumba.cdisc.metadata.store.seed.SeedFixtures;
import net.cumba.cdisc.metadata.store.seed.StoreErrata;
import net.cumba.cdisc.metadata.store.seed.StoreReferenceLists;
import net.cumba.cdisc.metadata.store.seed.StoreSeedOptions;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.config.EditorProperties.SeedType;
import net.cumba.corej.editor.testing.TestStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * The start-up seed (owner, 2026-10-08) against a fake source — no test reaches the network: absent
 * → seeded → open without a restart; an older format re-seeded, a newer one never; a changed tag
 * re-seeds a store this instance seeded, a store mounted by hand is left alone; NONE; a failure is
 * a reason and the service keeps running; the API key never reaches a reason or a log line.
 */
class StoreSeedingTest
{

    static final String KEY = "s3cr3t-API-KEY-0815";

    /** A seed supplement REPLACED line, as {@code StoreSeedReport.details()} words it. */
    static final String DETAIL = "seed supplement REPLACED the existing store's copy:"
            + " standards/sendig/dart-1-2: its source-served copy was corrected under another"
            + " errata register and is not carried - the E14 owner 2026-10-07 seed supplement"
            + " replaces it";

    /** A source writing the fixture store; optionally blocking until released, counting calls. */
    static class FakeSource implements StoreSeedSource
    {

        final AtomicInteger calls = new AtomicInteger();

        final CountDownLatch release = new CountDownLatch(1);

        final CountDownLatch entered = new CountDownLatch(1);

        boolean block;

        volatile Request last;

        @Override
        public Outcome seed(Request aRequest, Path aStaging) throws IOException
        {
            calls.incrementAndGet();
            last = aRequest;
            entered.countDown();
            if (block)
            {
                try
                {
                    assertTrue(release.await(30, TimeUnit.SECONDS));
                }
                catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            write(aRequest, aStaging);
            return new Outcome("2 products, 1 CT package", 2, 1, List.of("one warning"),
                    "fake@" + aRequest.tag());
        }


        void write(Request aRequest, Path aStaging) throws IOException
        {
            TestStore.write(aStaging, "seeded " + aRequest.type() + " " + aRequest.tag());
        }
    }

    static EditorProperties props(SeedType aType, String aTag, String aKey)
    {
        EditorProperties p = new EditorProperties();
        p.getStore().getSeed().setType(aType);
        p.getStore().getSeed().setPklTag(aTag);
        p.getStore().getSeed().setApiKey(aKey);
        return p;
    }


    static EditorProperties props(SeedType aType, String aTag)
    {
        return props(aType, aTag, null);
    }


    static void await(Optional<CompletableFuture<Void>> aRun) throws Exception
    {
        assertTrue(aRun.isPresent(), "a seed was started");
        aRun.get().get(30, TimeUnit.SECONDS);
    }


    static String provenance(EngineStore aStore)
    {
        return aStore.store().orElseThrow().manifest().provenance().get(0).ref();
    }


    static void writeFormat(Path aFile, int aVersion) throws IOException
    {
        try (OutputStream out = Files.newOutputStream(aFile);
                ZipOutputStream zip = new ZipOutputStream(out))
        {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(("{\"formatVersion\":" + aVersion + "}").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }


    static List<String> names(Path aDir) throws IOException
    {
        try (Stream<Path> s = Files.list(aDir))
        {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }


    @Test
    void anAbsentStoreIsSeededInTheBackgroundAndOpensWithoutARestart(@TempDir Path aDir)
        throws Exception
    {
        Path file = aDir.resolve("vol").resolve("metadata-store.zip");
        FakeSource source = new FakeSource();
        source.block = true;
        try (EngineStore store = new EngineStore(file))
        {
            assertEquals(EngineStore.Condition.ABSENT, store.condition());
            long generation = store.generation();
            StoreSeeding seeding = new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"),
                    source);
            Optional<CompletableFuture<Void>> run = seeding.start();
            // the service serves while the seed runs: no store, the reason says why
            assertTrue(source.entered.await(30, TimeUnit.SECONDS));
            assertFalse(store.available());
            assertEquals("metadata store is being seeded (GITHUB_PKL v0.17.1)…",
                    store.unavailableReason());
            assertEquals(EngineStore.Condition.SEEDING, store.condition());
            assertEquals(new EngineStore.Status(false, -1,
                    "metadata store is being seeded (GITHUB_PKL v0.17.1)…", true,
                    "seeding (GITHUB_PKL v0.17.1)…"), store.status());
            assertFalse(Files.exists(file), "nothing at the final path while seeding");
            source.release.countDown();
            await(run);
            assertTrue(store.available(), store.unavailableReason());
            assertEquals("", store.unavailableReason());
            assertEquals(EngineStore.Condition.OPEN, store.condition());
            assertFalse(store.seeding());
            assertEquals("", store.seedStatus(), "a complete seed leaves nothing to say");
            assertTrue(store.generation() > generation, "the generation moved");
            assertEquals("seeded GITHUB_PKL v0.17.1", provenance(store));
            assertEquals(new StoreSeedSource.Request(SeedType.GITHUB_PKL, "v0.17.1", null),
                    source.last);
            StoreSeeding.Sidecar sidecar = StoreSeeding.readSidecar(file).orElseThrow();
            assertEquals("GITHUB_PKL", sidecar.type());
            assertEquals("v0.17.1", sidecar.tag());
            assertEquals("fake@v0.17.1", sidecar.source());
            assertFalse(sidecar.seededAt().isBlank());
            assertTrue(sidecar.complete(), "recorded complete");
            assertNull(sidecar.pending());
            assertEquals(
                    List.of("metadata-store.zip", "metadata-store.zip.seed.json",
                            "metadata-store.zip.seed.lock"),
                    names(file.getParent()), "no staging file or scratch is left behind");
            assertTrue(seeding.start().isEmpty(), "one seed per start");
        }
    }


    @Test
    void anOlderFormatIsReseededANewerOneNever(@TempDir Path aDir) throws Exception
    {
        Path older = aDir.resolve("older.zip");
        writeFormat(older, 4);
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(older))
        {
            assertEquals(EngineStore.Condition.OLDER_FORMAT, store.condition());
            assertTrue(store.formatMismatch());
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source).start());
            assertTrue(store.available(), store.unavailableReason());
            assertFalse(store.formatMismatch());
        }
        Path newer = aDir.resolve("newer.zip");
        writeFormat(newer, 99);
        byte[] before = Files.readAllBytes(newer);
        try (EngineStore store = new EngineStore(newer))
        {
            assertEquals(EngineStore.Condition.NEWER_FORMAT, store.condition());
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty());
            assertFalse(store.available());
            assertTrue(store.unavailableReason().contains("newer build"),
                    store.unavailableReason());
        }
        assertArrayEquals(before, Files.readAllBytes(newer), "a newer store is never replaced");
        assertEquals(1, source.calls.get());
    }


    @Test
    void aChangedTagReseedsAStoreThisInstanceSeededAndTheOldOneServesMeanwhile(@TempDir Path aDir)
        throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.write(file, "old");
        StoreSeeding.writeSidecar(file,
                new StoreSeeding.Sidecar("GITHUB_PKL", "v0.16.0", "2026-01-01T00:00:00Z", null));
        FakeSource source = new FakeSource();
        source.block = true;
        try (EngineStore store = new EngineStore(file))
        {
            long generation = store.generation();
            Optional<CompletableFuture<Void>> run = new StoreSeeding(store,
                    props(SeedType.GITHUB_PKL, "v0.17.1"), source).start();
            assertTrue(source.entered.await(30, TimeUnit.SECONDS));
            assertTrue(store.available(), "the previous store serves until the new one is in");
            assertTrue(store.seeding(), "seeding shows while the old store serves (LOW-4)");
            assertEquals("seeding (GITHUB_PKL v0.17.1)…", store.seedStatus());
            assertEquals("", store.unavailableReason());
            assertEquals("old", provenance(store));
            assertEquals(generation, store.generation());
            source.release.countDown();
            await(run);
            assertEquals("seeded GITHUB_PKL v0.17.1", provenance(store));
            assertFalse(store.seeding());
            assertEquals("", store.seedStatus());
            assertTrue(store.generation() > generation);
            assertEquals("v0.17.1", StoreSeeding.readSidecar(file).orElseThrow().tag());
        }
        // the same source again: nothing to do
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, " v0.17.1 "), source)
                    .start().isEmpty());
        }
        // another TYPE re-seeds too
        FakeSource api = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.API, "v0.17.1", KEY), api).start());
            assertEquals("seeded API null", provenance(store));
            StoreSeeding.Sidecar sidecar = StoreSeeding.readSidecar(file).orElseThrow();
            assertEquals("API", sidecar.type());
            assertNull(sidecar.tag(), "API has no tag");
            assertEquals(KEY, api.last.apiKey(), "the key reaches the source");
            assertFalse(api.last.toString().contains(KEY), "but never its toString");
        }
        // API stays API whatever the pkl-tag says
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(
                    new StoreSeeding(store, props(SeedType.API, "v9", KEY), api).start().isEmpty());
        }
    }


    @Test
    void aStoreMountedByHandIsLeftAloneAndNoneNeverSeeds(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.write(file, "by hand");
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty());
            assertEquals("by hand", provenance(store));
        }
        // an unreadable seed record counts as none
        Files.writeString(StoreSeeding.sidecarOf(file), "{not json", StandardCharsets.UTF_8);
        assertTrue(StoreSeeding.readSidecar(file).isEmpty());
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty());
        }
        Path absent = aDir.resolve("absent.zip");
        try (EngineStore store = new EngineStore(absent))
        {
            assertTrue(new StoreSeeding(store, props(SeedType.NONE, "v0.17.1"), source).start()
                    .isEmpty());
            assertEquals("the configured metadata store file does not exist",
                    store.unavailableReason(), "NONE: today's behaviour");
        }
        try (EngineStore store = new EngineStore((Path) null))
        {
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty(), "no file configured: nothing to seed into");
        }
        assertFalse(Files.exists(absent));
        assertEquals(0, source.calls.get());
    }


    @Test
    void theDecisionTable()
    {
        Path p = Path.of("store.zip");
        StoreSeeding.Sidecar pkl = new StoreSeeding.Sidecar("GITHUB_PKL", "v1", "t", null);
        assertTrue(StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.ABSENT,
                Optional.empty()).seed());
        assertTrue(StoreSeeding
                .decide(SeedType.API, null, p, EngineStore.Condition.OLDER_FORMAT, Optional.of(pkl))
                .seed());
        assertFalse(StoreSeeding.decide(SeedType.GITHUB_PKL, "v2", p,
                EngineStore.Condition.NEWER_FORMAT, Optional.of(pkl)).seed());
        assertFalse(StoreSeeding.decide(SeedType.GITHUB_PKL, "v2", p,
                EngineStore.Condition.UNREADABLE, Optional.of(pkl)).seed());
        assertTrue(StoreSeeding
                .decide(SeedType.GITHUB_PKL, "v2", p, EngineStore.Condition.OPEN, Optional.of(pkl))
                .seed());
        assertFalse(StoreSeeding
                .decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN, Optional.of(pkl))
                .seed());
        assertFalse(StoreSeeding
                .decide(SeedType.GITHUB_PKL, "v2", p, EngineStore.Condition.OPEN, Optional.empty())
                .seed());
        assertFalse(StoreSeeding
                .decide(SeedType.NONE, "v1", p, EngineStore.Condition.ABSENT, Optional.empty())
                .seed());
        assertFalse(StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", null,
                EngineStore.Condition.NOT_CONFIGURED, Optional.empty()).seed());
        assertFalse(StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.SEEDING,
                Optional.empty()).seed());
        // R-N19 N19-M1: the open store's errata register — another one (or none) re-seeds a store
        // seeded from the configured source; this build's leaves it; a store mounted by hand,
        // seeding off and a newer format stay alone whatever it records
        String current = StoreErrata.shippedDigest();
        assertTrue(StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                Optional.of(pkl), null, CodetableState.NOT_SEEDED,
                StoreSeeding.FolderFiles.NOT_COMPARED, OLD_ERRATA).seed());
        assertTrue(
                StoreSeeding
                        .decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                                Optional.of(pkl), null, CodetableState.NOT_SEEDED,
                                StoreSeeding.FolderFiles.NOT_COMPARED, StoreSeeding.NO_ERRATA)
                        .seed());
        assertFalse(StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                Optional.of(pkl), null, CodetableState.NOT_SEEDED,
                StoreSeeding.FolderFiles.NOT_COMPARED, current).seed());
        assertFalse(StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                Optional.empty(), null, CodetableState.NOT_SEEDED,
                StoreSeeding.FolderFiles.NOT_COMPARED, OLD_ERRATA).seed());
        assertFalse(StoreSeeding.decide(SeedType.NONE, "v1", p, EngineStore.Condition.OPEN,
                Optional.of(pkl), null, CodetableState.NOT_SEEDED,
                StoreSeeding.FolderFiles.NOT_COMPARED, OLD_ERRATA).seed());
        assertFalse(StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p,
                EngineStore.Condition.NEWER_FORMAT, Optional.of(pkl), null,
                CodetableState.NOT_SEEDED, StoreSeeding.FolderFiles.NOT_COMPARED, OLD_ERRATA)
                .seed());
    }


    /**
     * The drift guard of the editor's errata comparison: {@link StoreSeeding} compares a store's
     * recorded register with the metadata store's {@link StoreErrata#shippedDigest()}. A store
     * written by the REAL seeder (the store's own offline pickle fixtures) must record exactly that
     * digest and read as current — else every start would re-seed it, in a loop.
     */
    @Test
    void aStoreTheRealSeederWroteRecordsThisBuildsErrataRegister(@TempDir Path aDir)
        throws IOException
    {
        Path pickles = Files.createDirectories(aDir.resolve("pkl"));
        SeedFixtures.writePickleDir(pickles);
        Path target = aDir.resolve("metadata-store.zip");
        new PickleStoreSeeder(new LocalPickleSource(pickles)).seed(StoreSeedOptions.of(target));
        try (MetadataStore seeded = MetadataStore.open(target))
        {
            assertEquals(StoreErrata.shippedDigest(), StoreErrata.recordedDigest(seeded));
            assertTrue(StoreErrata.isCurrent(seeded));
        }
        assertTrue(StoreErrata.shippedDigest().matches("sha256:[0-9a-f]{64}"),
                StoreErrata.shippedDigest());
    }


    @Test
    void aFailedSeedIsAReasonAndTheServiceRunsOn(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        StoreSeedSource failing = (aRequest, aStaging) ->
        {
            Files.writeString(aStaging, "half");
            throw new IOException("download of " + file + " failed");
        };
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), failing).start());
            assertFalse(store.available());
            assertEquals(EngineStore.Condition.SEED_FAILED, store.condition());
            assertEquals(
                    "metadata store seeding failed (GITHUB_PKL v0.17.1): download of"
                            + " metadata-store.zip failed",
                    store.unavailableReason(),
                    "the reason names the file, never the server's path");
            assertFalse(store.seeding());
            assertEquals("seed failed (GITHUB_PKL v0.17.1): download of metadata-store.zip failed",
                    store.seedStatus());
        }
        assertEquals(List.of("metadata-store.zip.seed.lock"), names(aDir),
                "no half-written store, no staging file (the lock file stays)");
        // a staged file that is not a store replaces nothing
        Path present = aDir.resolve("older.zip");
        writeFormat(present, 4);
        byte[] before = Files.readAllBytes(present);
        FakeSource garbage = new FakeSource()
        {

            @Override
            void write(Request aRequest, Path aStaging) throws IOException
            {
                Files.writeString(aStaging, "not a zip");
            }
        };
        try (EngineStore store = new EngineStore(present))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), garbage).start());
            assertFalse(store.available());
            assertTrue(store.unavailableReason().startsWith("metadata store seeding failed"),
                    store.unavailableReason());
        }
        assertArrayEquals(before, Files.readAllBytes(present));
        assertEquals(List.of("metadata-store.zip.seed.lock", "older.zip", "older.zip.seed.lock"),
                names(aDir));
        // a source that yields nothing publishes nothing
        StoreSeedSource empty = (aRequest, aStaging) ->
        {
            TestStore.write(aStaging);
            return new StoreSeedSource.Outcome("nothing", 0, 0, List.of(), null);
        };
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), empty).start());
            assertTrue(store.unavailableReason().endsWith("the seed source yielded no metadata"),
                    store.unavailableReason());
        }
        assertFalse(Files.exists(file));
    }


    @Test
    void anUnusableTagNeverReachesTheSourceAndLeftoversAreSwept(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        Files.writeString(aDir.resolve("metadata-store.zip.seed-staging-123"), "killed");
        Path scratch = aDir.resolve("metadata-store.zip.seed-scratch-42");
        Files.createDirectories(scratch.resolve("cache"));
        Files.writeString(scratch.resolve("cache").resolve("x.pkl"), "x");
        Files.writeString(aDir.resolve("metadata-store.zip.seed.json7.tmp"), "{");
        Files.writeString(aDir.resolve("other.zip.seed-staging-1"), "not ours");
        Files.createDirectories(aDir.resolve(".seed-scratch-9"));
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "../../evil"), source)
                    .start());
            assertTrue(store.unavailableReason().contains("not a usable tag"),
                    store.unavailableReason());
        }
        assertEquals(0, source.calls.get());
        assertEquals(List.of(".seed-scratch-9", "metadata-store.zip.seed.lock",
                "other.zip.seed-staging-1"), names(aDir), "only this store's leftovers go");
    }


    @Test
    void theApiKeyNeverReachesAReasonOrALogLine(@TempDir Path aDir) throws Exception
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try
        {
            Path file = aDir.resolve("metadata-store.zip");
            StoreSeedSource leaky = (aRequest, aStaging) ->
            {
                throw new IOException("401 for api-key " + aRequest.apiKey());
            };
            EditorProperties p = props(SeedType.API, "v0.17.1", KEY);
            try (EngineStore store = new EngineStore(file))
            {
                StoreSeeding seeding = new StoreSeeding(store, p, leaky);
                await(seeding.start());
                assertEquals("metadata store seeding failed (API): 401 for api-key ***",
                        store.unavailableReason());
                assertEquals("API", seeding.label());
            }
            // the real source refuses a missing key before any network access
            try (EngineStore store = new EngineStore(file))
            {
                await(new StoreSeeding(store, props(SeedType.API, "v0.17.1", " "),
                        new EngineStoreSeedSource()).start());
                assertTrue(store.unavailableReason().contains("no CDISC Library API key"),
                        store.unavailableReason());
            }
            assertFalse(p.getStore().getSeed().toString().contains(KEY));
            assertTrue(p.getStore().getSeed().toString().contains("apiKey=<set>"));
            assertFalse(appender.list.isEmpty(), "the seeding logged");
            for (ILoggingEvent e : appender.list)
            {
                assertFalse(e.getFormattedMessage().contains(KEY), e.getFormattedMessage());
                assertTrue(e.getThrowableProxy() == null
                        || !String.valueOf(e.getThrowableProxy().getMessage()).contains(KEY));
            }
        }
        finally
        {
            root.detachAppender(appender);
        }
    }


    @Test
    void theProductionSourceFailsCleanlyWithoutANetwork(@TempDir Path aDir) throws Exception
    {
        Path staging = aDir.resolve("metadata-store.zip.1.seeding");
        EngineStoreSeedSource source = new EngineStoreSeedSource("http://localhost:1/cdisc",
                "http://localhost:1/api");
        assertThrows(IOException.class, () -> source
                .seed(new StoreSeedSource.Request(SeedType.GITHUB_PKL, "v0.17.1", null), staging));
        assertEquals(List.of(), names(aDir), "the scratch is removed, nothing is staged");
    }


    @Test
    void aSeedRequestPrintsWithoutItsKey()
    {
        assertEquals("Request[type=API, tag=null]",
                new StoreSeedSource.Request(SeedType.API, null, KEY).toString());
        assertEquals("Request[type=GITHUB_PKL, tag=v0.17.1]",
                new StoreSeedSource.Request(SeedType.GITHUB_PKL, "v0.17.1", null).toString());
    }


    @Test
    void theProductionApiSeedWithAKeyAsksTheLibrary(@TempDir Path aDir) throws IOException
    {
        // a key is configured: the seed goes to the (here unreachable, https) Library - it is
        // neither refused as keyless nor for its scheme, so the request was attempted
        Path staging = aDir.resolve("metadata-store.zip.seed-staging-1");
        EngineStoreSeedSource source = new EngineStoreSeedSource("http://localhost:1/cdisc",
                "https://localhost:1/api");
        IOException e = assertThrows(IOException.class,
                () -> source.seed(new StoreSeedSource.Request(SeedType.API, null, KEY), staging));
        assertFalse(String.valueOf(e.getMessage()).contains("no CDISC Library API key"),
                e.getMessage());
        assertFalse(String.valueOf(e.getMessage()).contains("is not https"), e.getMessage());
        assertFalse(String.valueOf(e.getMessage()).contains(KEY), e.getMessage());
        assertEquals(List.of(), names(aDir), "the scratch is removed, nothing is staged");
    }


    /**
     * PLAN-feature-seed-from-cdisc-api SD-17 / SD-21: the key is sent only over https - an http
     * base URL is refused before any request, naming the URL and never the key.
     */
    @Test
    void theProductionApiSeedRefusesAnHttpBaseUrl(@TempDir Path aDir) throws IOException
    {
        Path staging = aDir.resolve("metadata-store.zip.seed-staging-1");
        EngineStoreSeedSource source = new EngineStoreSeedSource("http://localhost:1/cdisc",
                "http://localhost:1/api");
        IOException e = assertThrows(IOException.class,
                () -> source.seed(new StoreSeedSource.Request(SeedType.API, null, KEY), staging));
        assertTrue(String.valueOf(e.getMessage()).contains("http://localhost:1/api is not https"),
                e.getMessage());
        assertFalse(String.valueOf(e.getMessage()).contains(KEY), e.getMessage());
        assertEquals(List.of(), names(aDir), "the scratch is removed, nothing is staged");
    }


    /** A source writing "seed N" each call, reporting {@code aFailures} fetch failures. */
    static StoreSeedSource partial(AtomicInteger aCalls, List<String> aFailures)
    {
        return (aRequest, aStaging) ->
        {
            TestStore.write(aStaging, "seed " + aCalls.incrementAndGet());
            return new StoreSeedSource.Outcome("partial", 2, 1, List.of("CT-MISSED"), aFailures,
                    List.of("a content warning"), List.of(), "fake");
        };
    }


    /**
     * MED-1: a seed whose fetches failed is published only when no store is open, recorded
     * incomplete and re-seeded at the next start; over an open store it is dropped.
     */
    @Test
    void aPartialSeedIsPublishedOnlyWithoutAStoreAndReseededAtTheNextStart(@TempDir Path aDir)
        throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        AtomicInteger calls = new AtomicInteger();
        List<String> failures = List.of(
                "CDASH 2.2: fetching /mdr/cdash/2-2 failed (timeout) -" + " skipped",
                "sdtmct-2024-03-29: source failed delivering the CT package (503)");
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.API, null, KEY), partial(calls, failures))
                    .start());
            assertTrue(store.available(), "better than nothing: published without a store");
            assertEquals("seed 1", provenance(store));
            assertFalse(store.seeding());
            assertEquals("incomplete (API): 2 fetches failed; re-seeded at the next start",
                    store.seedStatus());
            StoreSeeding.Sidecar sidecar = StoreSeeding.readSidecar(file).orElseThrow();
            assertTrue(sidecar.isIncomplete(), "recorded incomplete");
            assertTrue(
                    Files.readString(StoreSeeding.sidecarOf(file)).contains("\"complete\":false"));
        }
        // the next start re-seeds; still partial, so the open store is KEPT
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(
                    StoreSeeding.decide(SeedType.API, null, file, store.condition(),
                            StoreSeeding.readSidecar(file)).seed(),
                    "an incomplete seed is re-seeded");
            long generation = store.generation();
            await(new StoreSeeding(store, props(SeedType.API, null, KEY), partial(calls, failures))
                    .start());
            assertEquals(2, calls.get());
            assertEquals("seed 1", provenance(store), "a partial never replaces an open store");
            assertEquals(generation, store.generation());
            assertEquals("seed incomplete (API): 2 fetches failed; the open store was kept,"
                    + " retried at the next start", store.seedStatus());
            assertTrue(StoreSeeding.readSidecar(file).orElseThrow().isIncomplete(),
                    "recorded incomplete");
        }
        // a complete seed replaces it and the record says complete
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.API, null, KEY), partial(calls, List.of()))
                    .start());
            assertEquals("seed 3", provenance(store));
            assertEquals("", store.seedStatus());
            assertTrue(StoreSeeding.readSidecar(file).orElseThrow().complete(),
                    "recorded complete");
        }
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(
                    new StoreSeeding(store, props(SeedType.API, null, KEY),
                            partial(calls, List.of())).start().isEmpty(),
                    "complete: nothing to do");
        }
    }


    /**
     * PLAN-seed-sendig-dart-1-2 confirmation look L-c: a seed's detail lines — where a seed
     * supplement that REPLACED a copy is reported, never in the summary or as a warning — reach the
     * editor's log, as the CLI, the REST service and the desktop print them.
     */
    @Test
    void theSeedsDetailLinesAreLogged(@TempDir Path aDir) throws Exception
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try
        {
            StoreSeedSource detailed = (aRequest, aStaging) ->
            {
                TestStore.write(aStaging, "seeded with a detail");
                return new StoreSeedSource.Outcome("2 products", 2, 1, List.of(), List.of(),
                        List.of(), List.of(DETAIL), "fake");
            };
            try (EngineStore store = new EngineStore(aDir.resolve("metadata-store.zip")))
            {
                await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), detailed)
                        .start());
                assertEquals("seeded with a detail", provenance(store));
            }
            assertTrue(
                    appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                            .anyMatch(("metadata store seed detail: " + DETAIL)::equals),
                    "the REPLACED line is logged");
        }
        finally
        {
            root.detachAppender(appender);
        }
    }

    /** The errata register digest every store seeded before {@code ct.1} records. */
    static final String OLD_ERRATA = "sha256:c675b7b64111dedf89bf6d47e3fc276a0dd083a7f16f95e895dd47ec20ba6ab1";

    /** The formatted messages a start logs at {@code aLevel} or above. */
    static List<String> logged(ListAppender<ILoggingEvent> aAppender,
            ch.qos.logback.classic.Level aLevel)
    {
        return aAppender.list.stream().filter(e -> e.getLevel().isGreaterOrEqual(aLevel))
                .map(ILoggingEvent::getFormattedMessage).toList();
    }


    /**
     * R-N19 N19-M1 (ruling (b)): a store this instance seeded from the configured source, but
     * corrected under another errata register than this build's — or under none — is re-seeded at
     * start-up (one INFO line says why), so the build's corrections (ct.1 unquotes
     * sendct-2018-12-21) reach it; the next start leaves the re-seeded store alone. Before the fix
     * the editor skipped it for good ("seeded from the configured source").
     */
    @Test
    void aStoreCorrectedUnderAnotherErrataRegisterIsReseededOnce(@TempDir Path aDir)
        throws Exception
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try
        {
            for (String errata : java.util.Arrays.asList(OLD_ERRATA, null))
            {
                Path file = aDir.resolve(errata == null ? "none.zip" : "old.zip");
                TestStore.writeUnderErrata(file, "old", errata);
                StoreSeeding.writeSidecar(file, new StoreSeeding.Sidecar("GITHUB_PKL", "v0.17.1",
                        "2026-01-01T00:00:00Z", null));
                FakeSource source = new FakeSource();
                try (EngineStore store = new EngineStore(file))
                {
                    assertEquals("old", provenance(store));
                    await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                            .start());
                    assertEquals("seeded GITHUB_PKL v0.17.1", provenance(store));
                    assertEquals(StoreErrata.shippedDigest(),
                            StoreErrata.recordedDigest(store.store().orElseThrow()));
                }
                String recorded = errata == null ? "none" : errata;
                assertTrue(logged(appender, ch.qos.logback.classic.Level.INFO).stream()
                        .anyMatch(m -> m.contains("the store was corrected under errata register "
                                + recorded + ", this build's is " + StoreErrata.shippedDigest()
                                + ": re-seeded")),
                        () -> logged(appender, ch.qos.logback.classic.Level.INFO).toString());
                try (EngineStore store = new EngineStore(file))
                {
                    assertTrue(
                            new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                                    .start().isEmpty(),
                            "re-seeded once, never in a loop");
                }
                assertEquals(1, source.calls.get());
            }
        }
        finally
        {
            root.detachAppender(appender);
        }
    }


    /**
     * PLAN-feature-store-iso3166-countries LOW-3: a store this instance seeded from the configured
     * source, under this build's errata register, whose reference lists are not this build's — or
     * which has none — is re-seeded at start-up (one INFO line names both digests); the next start
     * leaves it alone.
     */
    @Test
    void aStoreWithOtherReferenceListsIsReseededOnce(@TempDir Path aDir) throws Exception
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        String other = "sha256:" + "0".repeat(64);
        try
        {
            for (String recorded : java.util.Arrays.asList(other, null))
            {
                Path file = aDir.resolve(recorded == null ? "none.zip" : "other.zip");
                TestStore.writeUnderReferenceLists(file, "old",
                        recorded == null
                                ? net.cumba.cdisc.metadata.store.StoredReferenceLists.notSeeded()
                                : TestStore.CURRENT_LISTS,
                        recorded == null ? null
                                : new net.cumba.cdisc.metadata.store.StoreProvenance(
                                        StoreReferenceLists.PROVENANCE_SOURCE,
                                        recorded + " lists:ISO3166-1-ALPHA3@test-1", ""));
                StoreSeeding.writeSidecar(file, new StoreSeeding.Sidecar("GITHUB_PKL", "v0.17.1",
                        "2026-01-01T00:00:00Z", null));
                FakeSource source = new FakeSource();
                try (EngineStore store = new EngineStore(file))
                {
                    await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                            .start());
                    assertEquals("seeded GITHUB_PKL v0.17.1", provenance(store));
                }
                String named = recorded == null ? "none" : recorded;
                assertTrue(logged(appender, ch.qos.logback.classic.Level.INFO).stream()
                        .anyMatch(m -> m.contains("the store holds reference lists " + named
                                + ", this build's are " + StoreReferenceLists.shippedDigest()
                                + ": re-seeded so the build's reference lists apply")),
                        () -> logged(appender, ch.qos.logback.classic.Level.INFO).toString());
                try (EngineStore store = new EngineStore(file))
                {
                    assertTrue(
                            new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                                    .start().isEmpty(),
                            "re-seeded once, never in a loop");
                }
                assertEquals(1, source.calls.get());
            }
        }
        finally
        {
            root.detachAppender(appender);
        }
    }


    /**
     * CL-P56 MED-B: a store whose reference-lists part a NEWER build wrote is never re-seeded by
     * this older editor (two builds sharing it would alternate); a WARN names the revision.
     */
    @Test
    void aNewerBuildsReferenceListsAreNotReseeded(@TempDir Path aDir) throws Exception
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try
        {
            Path file = aDir.resolve("newer.zip");
            TestStore.write(file, "old");
            net.cumba.cdisc.metadata.store.ReferenceListFixtures.replacePart(file,
                    "{\"revision\":2,\"lists\":[]}".getBytes(StandardCharsets.UTF_8));
            StoreSeeding.writeSidecar(file, new StoreSeeding.Sidecar("GITHUB_PKL", "v0.17.1",
                    "2026-01-01T00:00:00Z", null));
            byte[] before = Files.readAllBytes(file);
            FakeSource source = new FakeSource();
            try (EngineStore store = new EngineStore(file))
            {
                assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                        .start().isEmpty(), "not re-seeded");
            }
            assertEquals(0, source.calls.get());
            assertTrue(logged(appender, ch.qos.logback.classic.Level.WARN).contains("the metadata"
                    + " store's reference lists were written by a newer build (revision 2); not"
                    + " re-seeding them"),
                    () -> logged(appender, ch.qos.logback.classic.Level.WARN).toString());
            assertEquals(-1, java.util.Arrays.mismatch(before, Files.readAllBytes(file)),
                    "the store is left alone");
        }
        finally
        {
            root.detachAppender(appender);
        }
    }


    /**
     * RV-P56T2 LOW-2: a stale errata register re-seeds the store anyway, and that re-seed replaces
     * a newer build's reference lists with this build's, so the WARN must not say "not re-seeding
     * them".
     */
    @Test
    void aNewerBuildsReferenceListsUnderStaleErrataAreReplacedAndTheWarnSaysSo(@TempDir Path aDir)
        throws Exception
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try
        {
            Path file = aDir.resolve("newer-stale.zip");
            TestStore.writeUnderErrata(file, "old", OLD_ERRATA);
            net.cumba.cdisc.metadata.store.ReferenceListFixtures.replacePart(file,
                    "{\"revision\":2,\"lists\":[]}".getBytes(StandardCharsets.UTF_8));
            StoreSeeding.writeSidecar(file, new StoreSeeding.Sidecar("GITHUB_PKL", "v0.17.1",
                    "2026-01-01T00:00:00Z", null));
            FakeSource source = new FakeSource();
            try (EngineStore store = new EngineStore(file))
            {
                await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                        .start());
            }
            assertEquals(1, source.calls.get(), "the stale errata register re-seeds the store");
            assertTrue(logged(appender, ch.qos.logback.classic.Level.WARN).contains("the metadata"
                    + " store's reference lists were written by a newer build (revision 2); the"
                    + " re-seed below replaces them with this build's once it is published"),
                    () -> logged(appender, ch.qos.logback.classic.Level.WARN).toString());
        }
        finally
        {
            root.detachAppender(appender);
        }
    }


    /**
     * R-N19 N19-M1: a re-seed for this build's register that fails (an unreachable source, no API
     * key) keeps the existing store serving and warns that it stays on the old register; a store
     * mounted by hand is left alone with the same warning. Never a failed start.
     */
    @Test
    void aStoreKeptOnAnotherErrataRegisterServesAndIsWarnedAbout(@TempDir Path aDir)
        throws Exception
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try
        {
            Path file = aDir.resolve("metadata-store.zip");
            TestStore.writeUnderErrata(file, "old", OLD_ERRATA);
            StoreSeeding.writeSidecar(file, new StoreSeeding.Sidecar("GITHUB_PKL", "v0.17.1",
                    "2026-01-01T00:00:00Z", null));
            StoreSeedSource offline = (aRequest, aStaging) ->
            {
                throw new IOException("github.com: network is unreachable");
            };
            try (EngineStore store = new EngineStore(file))
            {
                await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), offline)
                        .start());
                assertTrue(store.available(), "the existing store keeps serving");
                assertEquals("old", provenance(store));
            }
            String warning = "the metadata store keeps errata register " + OLD_ERRATA
                    + ": this build's register " + StoreErrata.shippedDigest()
                    + " is not applied to it";
            assertEquals(1,
                    logged(appender, ch.qos.logback.classic.Level.WARN).stream()
                            .filter(m -> m.startsWith(warning)).count(),
                    () -> logged(appender, ch.qos.logback.classic.Level.WARN).toString());
            appender.list.clear();
            Path byHand = aDir.resolve("mounted.zip");
            TestStore.writeUnderErrata(byHand, "by hand", OLD_ERRATA);
            try (EngineStore store = new EngineStore(byHand))
            {
                assertTrue(
                        new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"),
                                new FakeSource()).start().isEmpty(),
                        "a store mounted by hand is left alone");
                assertEquals("by hand", provenance(store));
            }
            assertEquals(1,
                    logged(appender, ch.qos.logback.classic.Level.WARN).stream()
                            .filter(m -> m.startsWith(warning)).count(),
                    () -> logged(appender, ch.qos.logback.classic.Level.WARN).toString());
        }
        finally
        {
            root.detachAppender(appender);
        }
    }


    /** The engine reports fetch failures as text: the two wordings, and content warnings apart. */
    @Test
    void fetchFailuresAreToldApartFromContentWarnings()
    {
        StoreSeedSource.Outcome o = EngineStoreSeedSource.outcome("s", 1, 1, List.of("CT-1"),
                List.of("SDTMIG 3.4: fetching /mdr/sdtmig/3-4 failed (connect timed out) - skipped",
                        "CT-1: source failed delivering the CT package (HTTP 503) - the store"
                                + " will answer ABSENT for it",
                        "CT-2: published but not obtainable from this source - the store will"
                                + " answer ABSENT for it",
                        "label or prompt ends in a footnote marker (owner rule 2026-10-03): X",
                        "SDTMIG 3.4: /mdr/sdtmig/3-4 projected with no classes, datasets or data"
                                + " structures - the source may not have served the expanded"
                                + " document"),
                List.of(DETAIL), null);
        assertEquals(2, o.fetchFailures().size(), o.fetchFailures().toString());
        assertEquals(3, o.warnings().size());
        assertEquals(List.of("CT-1"), o.ctPackagesMissed());
        assertEquals(List.of(DETAIL), o.details(),
                "L-c: the detail lines pass through, apart from the warnings");
        assertFalse(o.complete());
        assertTrue(new StoreSeedSource.Outcome("s", 1, 1, List.of("w"), null).complete());
    }


    /**
     * MED-2: a PENDING record (the process died between the move and the record) never matches the
     * configured source, so the next start re-seeds.
     */
    @Test
    void aPendingSeedRecordIsReseeded(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.write(file, "moved, never recorded");
        StoreSeeding.writeSidecar(file,
                StoreSeeding.Sidecar.pending("GITHUB_PKL", "v0.17.1", "2026-10-08T00:00:00Z"));
        StoreSeeding.Sidecar pending = StoreSeeding.readSidecar(file).orElseThrow();
        assertFalse(StoreSeeding.sameSource(pending, SeedType.GITHUB_PKL, "v0.17.1"));
        assertTrue(StoreSeeding.decide(SeedType.GITHUB_PKL, "v0.17.1", file,
                EngineStore.Condition.OPEN, Optional.of(pending)).seed());
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source).start());
            assertEquals("seeded GITHUB_PKL v0.17.1", provenance(store));
        }
        StoreSeeding.Sidecar done = StoreSeeding.readSidecar(file).orElseThrow();
        assertNull(done.pending(), "the real record replaced the PENDING one");
        assertTrue(StoreSeeding.sameSource(done, SeedType.GITHUB_PKL, "v0.17.1"));
    }


    /** MED-3: an Error (not OOM) ends in SEED_FAILED, never a seed stuck in SEEDING. */
    @Test
    void anErrorEndsInSeedFailedNeverStuckSeeding(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        StoreSeedSource broken = (aRequest, aStaging) ->
        {
            throw new LinkageError("class missing in " + aStaging);
        };
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), broken).start());
            assertEquals(EngineStore.Condition.SEED_FAILED, store.condition());
            assertFalse(store.seeding());
            assertTrue(
                    store.seedStatus().startsWith(
                            "seed failed (GITHUB_PKL v0.17.1): LinkageError: class missing in"),
                    store.seedStatus());
            assertFalse(store.seedStatus().contains(aDir.toString()), store.seedStatus());
            assertTrue(store.unavailableReason().startsWith("metadata store seeding failed"));
        }
    }


    /** LOW-4: a failed re-seed shows while the old store serves — without the key or a path. */
    @Test
    void aFailedReseedIsVisibleWithAnOpenStoreWithoutKeyOrPath(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.write(file, "old");
        StoreSeeding.writeSidecar(file,
                new StoreSeeding.Sidecar("GITHUB_PKL", "v0.16.0", "2026-01-01T00:00:00Z", null));
        StoreSeedSource leaky = (aRequest, aStaging) ->
        {
            throw new IOException("401 for " + aRequest.apiKey() + " writing " + aStaging);
        };
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.API, null, KEY), leaky).start());
            assertTrue(store.available(), "the old store keeps serving");
            assertEquals("old", provenance(store));
            assertEquals("", store.unavailableReason(), "storeReason keeps its meaning");
            assertEquals(EngineStore.Condition.OPEN, store.condition());
            String status = store.status().seedStatus();
            assertTrue(status.startsWith("seed failed (API): 401 for *** writing "), status);
            assertFalse(status.contains(KEY), status);
            assertFalse(status.contains(aDir.toString()), status);
            assertFalse(store.status().seeding());
        }
    }


    /** LOW-5: a held seed lock means no seed (and no sweep); the status says why. */
    @Test
    void aHeldSeedLockMeansNoSeed(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        Path leftover = aDir.resolve("metadata-store.zip.seed-staging-1");
        Files.writeString(leftover, "another process's staging");
        FakeSource source = new FakeSource();
        try (StoreSeeding.SeedLock other = StoreSeeding.SeedLock.tryAcquire(file).orElseThrow();
                EngineStore store = new EngineStore(file))
        {
            assertNotNull(other, "another holder");
            assertTrue(StoreSeeding.SeedLock.tryAcquire(file).isEmpty(), "the lock is exclusive");
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty());
            assertEquals(EngineStore.Condition.SEED_FAILED, store.condition());
            assertEquals("seed failed (GITHUB_PKL v0.17.1): another process is seeding this store",
                    store.seedStatus());
            assertFalse(store.seeding());
            assertTrue(Files.exists(leftover), "never swept under someone else's lock");
        }
        assertEquals(0, source.calls.get());
        // released: the next start sweeps and seeds
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source).start());
            assertTrue(store.available());
        }
        assertFalse(Files.exists(leftover));
        assertTrue(StoreSeeding.SeedLock.tryAcquire(file).map(l ->
        {
            l.close();
            return true;
        }).orElse(false), "the seed released its lock");
    }


    /** LOW-5: leftovers are swept on every start, NONE included; NONE without any adds no file. */
    @Test
    void noneSweepsLeftoversAndOtherwiseLeavesTheDirectoryAlone(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.write(file, "by hand");
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(
                    new StoreSeeding(store, props(SeedType.NONE, null), source).start().isEmpty());
        }
        assertEquals(List.of("metadata-store.zip"), names(aDir), "nothing to sweep: no lock file");
        Files.writeString(aDir.resolve("metadata-store.zip.seed-staging-5"), "killed");
        Files.createDirectories(aDir.resolve("metadata-store.zip.seed-scratch-5").resolve("x"));
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(
                    new StoreSeeding(store, props(SeedType.NONE, null), source).start().isEmpty());
            assertEquals("by hand", provenance(store));
            assertEquals("", store.seedStatus());
        }
        assertEquals(List.of("metadata-store.zip", "metadata-store.zip.seed.lock"), names(aDir));
        assertEquals(0, source.calls.get());
    }


    /** LOW-6: a directory at the store path is never seeded (no download that cannot land). */
    @Test
    void aDirectoryAtTheStorePathIsNeverSeeded(@TempDir Path aDir) throws Exception
    {
        Path file = Files.createDirectories(aDir.resolve("metadata-store.zip"));
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            assertEquals(EngineStore.Condition.UNREADABLE, store.condition());
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty());
            assertEquals("the configured store path is a directory, not a file",
                    store.unavailableReason());
        }
        assertEquals(0, source.calls.get());
    }


    /** LOW-8: a seed record with a field this build does not know is still a seed record. */
    @Test
    void anUnknownSidecarFieldIsTolerated(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.write(file, "seeded");
        Files.writeString(StoreSeeding.sidecarOf(file),
                "{\"type\":\"GITHUB_PKL\",\"tag\":\"v0.17.1\",\"seededAt\":\"t\","
                        + "\"source\":null,\"complete\":true,\"futureField\":{\"a\":1}}",
                StandardCharsets.UTF_8);
        StoreSeeding.Sidecar sidecar = StoreSeeding.readSidecar(file).orElseThrow();
        assertEquals("v0.17.1", sidecar.tag());
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty(), "the configured source: nothing to do");
        }
        assertEquals(0, source.calls.get());
    }


    @Test
    void theDecisionSaysWhichSourceSeededTheStore()
    {
        Path p = Path.of("store.zip");
        StoreSeeding.Sidecar pkl = new StoreSeeding.Sidecar("GITHUB_PKL", "v1", "t", null);
        StoreSeeding.Sidecar api = new StoreSeeding.Sidecar("API", null, "t", null);
        assertEquals(
                new StoreSeeding.Plan(false, "the store was seeded from the configured source"),
                StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                        Optional.of(pkl)));
        assertEquals(
                new StoreSeeding.Plan(true,
                        "the store was seeded from GITHUB_PKL v1, the configured source differs"),
                StoreSeeding.decide(SeedType.API, null, p, EngineStore.Condition.OPEN,
                        Optional.of(pkl)));
        assertEquals(
                new StoreSeeding.Plan(true,
                        "the store was seeded from API, the configured source differs"),
                StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                        Optional.of(api)));
    }


    /**
     * G-350: the codetables folder is part of the seed's source. Another folder (or none, either
     * way) re-seeds; so does a configured folder whose part an OLDER reader wrote. A part still
     * NOT_SEEDED after a seed of the same folder is left alone (re-reading it would yield the
     * same).
     */
    @Test
    void theCodetablesFolderIsPartOfTheSeedSource()
    {
        Path p = Path.of("store.zip");
        Path folder = Path.of("codetables").toAbsolutePath();
        StoreSeeding.Sidecar without = new StoreSeeding.Sidecar("GITHUB_PKL", "v1", "t", null);
        StoreSeeding.Sidecar with = new StoreSeeding.Sidecar("GITHUB_PKL", "v1", "t", null, true,
                null, folder.toString());
        StoreSeeding.Sidecar other = new StoreSeeding.Sidecar("GITHUB_PKL", "v1", "t", null, true,
                null, folder.resolveSibling("older-codetables").toString());
        assertEquals(
                new StoreSeeding.Plan(true,
                        "a codetables folder is configured, the store was seeded without one"),
                StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                        Optional.of(without), folder, CodetableState.NOT_SEEDED));
        assertEquals(
                new StoreSeeding.Plan(true,
                        "the store was seeded with a codetables folder, none is configured now"),
                StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                        Optional.of(with), null, CodetableState.SEEDED));
        assertEquals(
                new StoreSeeding.Plan(true, "the store was seeded from another codetables folder"),
                StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                        Optional.of(other), folder, CodetableState.SEEDED));
        assertEquals(
                new StoreSeeding.Plan(true,
                        "the store's codetables were read by an older reader revision"),
                StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                        Optional.of(with), folder, CodetableState.OUTDATED));
        StoreSeeding.Plan same = new StoreSeeding.Plan(false,
                "the store was seeded from the configured source");
        assertEquals(same, StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p,
                EngineStore.Condition.OPEN, Optional.of(with), folder, CodetableState.SEEDED));
        assertEquals(same, StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p,
                EngineStore.Condition.OPEN, Optional.of(with), folder, CodetableState.NOT_SEEDED));
        assertEquals(same,
                StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", p, EngineStore.Condition.OPEN,
                        Optional.of(without), null, CodetableState.OUTDATED),
                "without a folder an outdated part is not re-read: there is nothing to read");
    }


    /**
     * G-350 end to end: the configured folder reaches the seed source, the seed record carries it,
     * and the next start with the same folder does not seed again; a failure naming the folder is
     * served without the server path.
     */
    @Test
    void theConfiguredCodetablesFolderReachesTheSeedAndItsRecord(@TempDir Path aDir)
        throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        Path folder = aDir.resolve("codetables");
        EditorProperties p = props(SeedType.GITHUB_PKL, "v0.17.1");
        p.getStore().getSeed().setCodetablesDir(" " + folder + " ");
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, p, source).start());
            assertTrue(store.available(), store.unavailableReason());
            assertEquals(folder.toAbsolutePath().normalize(), source.last.codetablesDir());
        }
        assertEquals(folder.toAbsolutePath().normalize().toString(),
                StoreSeeding.readSidecar(file).orElseThrow().codetablesDir());
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(new StoreSeeding(store, p, source).start().isEmpty(),
                    "the same folder: no second seed");
        }
        assertEquals(1, source.calls.get());

        StoreSeeding seeding = new StoreSeeding(new EngineStore(file), p, source);
        assertEquals("the codetables folder <editor.store.seed.codetables-dir> is not a directory",
                seeding.scrub("the codetables folder " + folder.toAbsolutePath().normalize()
                        + " is not a directory", file));
    }


    /**
     * Review REV-B M2: the SAME folder path is compared by its files. Recognised files that differ
     * from the part's recorded sources re-seed — added, removed, replaced, and a folder that held
     * none at the last seed and holds some now — while a folder in step stays (no loop), an empty
     * folder over a part that is not seeded stays, and an unreadable folder stays.
     */
    @Test
    void theSameFolderWithOtherFilesReseeds()
    {
        Path p = Path.of("store.zip");
        Path folder = Path.of("codetables").toAbsolutePath();
        StoreSeeding.Sidecar with = new StoreSeeding.Sidecar("GITHUB_PKL", "v1", "t", null, true,
                null, folder.toString());
        java.util.Map<String, String> dd = java.util.Map.of("DD_Codetable_Mapping_2023-06-30.xlsx",
                "aa");
        java.util.Map<String, String> ddAndNewer = java.util.Map.of(
                "DD_Codetable_Mapping_2023-06-30.xlsx", "aa",
                "DD_Codetable_Mapping_2024-01-01.xlsx", "bb");
        java.util.Map<String, String> ddReplaced = java.util.Map
                .of("DD_Codetable_Mapping_2023-06-30.xlsx", "cc");
        StoreSeeding.Plan differ = new StoreSeeding.Plan(true,
                "the codetables folder's files differ from the ones the store was seeded from");
        StoreSeeding.Plan same = new StoreSeeding.Plan(false,
                "the store was seeded from the configured source");
        assertEquals(differ, decideOver(p, with, folder, CodetableState.SEEDED,
                new StoreSeeding.FolderFiles.Read(ddAndNewer, dd)), "a file added");
        assertEquals(differ, decideOver(p, with, folder, CodetableState.SEEDED,
                new StoreSeeding.FolderFiles.Read(dd, ddAndNewer)), "a file removed");
        assertEquals(differ, decideOver(p, with, folder, CodetableState.SEEDED,
                new StoreSeeding.FolderFiles.Read(ddReplaced, dd)), "a file replaced");
        assertEquals(differ,
                decideOver(p, with, folder, CodetableState.NOT_SEEDED,
                        new StoreSeeding.FolderFiles.Read(dd, java.util.Map.of())),
                "files in a folder that held none at the last seed");
        assertEquals(same, decideOver(p, with, folder, CodetableState.SEEDED,
                new StoreSeeding.FolderFiles.Read(dd, dd)), "in step: no loop");
        assertEquals(same,
                decideOver(p, with, folder, CodetableState.NOT_SEEDED,
                        new StoreSeeding.FolderFiles.Read(java.util.Map.of(), java.util.Map.of())),
                "still no recognised file: no loop");
        assertEquals(same,
                decideOver(p, with, folder, CodetableState.SEEDED,
                        new StoreSeeding.FolderFiles.Unreadable("two files of DD@2023-06-30")),
                "an unreadable folder would fail the seed the same way");
    }


    private static StoreSeeding.Plan decideOver(Path aStore, StoreSeeding.Sidecar aSidecar,
            Path aFolder, CodetableState aState, StoreSeeding.FolderFiles aFiles)
    {
        return StoreSeeding.decide(SeedType.GITHUB_PKL, "v1", aStore, EngineStore.Condition.OPEN,
                Optional.of(aSidecar), aFolder, aState, aFiles);
    }


    /**
     * Review REV-B M2 end to end: a seed source that reads the folder like the real seed records
     * its files; the next start over the same folder does not seed, an added file re-seeds once,
     * and a removed one re-seeds once more.
     */
    @Test
    void anAddedOrRemovedFileInTheSameFolderReseedsOnce(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        Path folder = Files.createDirectories(aDir.resolve("codetables"));
        net.cumba.cdisc.metadata.store.seed.codetable.CodetableWorkbooks.ddShaped()
                .write(folder.resolve("DD_Codetable_Mapping_2023-06-30.xlsx"));
        EditorProperties p = props(SeedType.GITHUB_PKL, "v0.17.1");
        p.getStore().getSeed().setCodetablesDir(folder.toString());
        FakeSource source = new FakeSource()
        {

            @Override
            void write(Request aRequest, Path aStaging) throws IOException
            {
                TestStore.writeWithCodetables(aStaging,
                        net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader
                                .read(aRequest.codetablesDir()).codetables());
            }
        };
        startOnce(file, p, source);
        assertEquals(1, source.calls.get());
        startOnce(file, p, source);
        assertEquals(1, source.calls.get(), "the same files: no second seed");

        Path added = folder.resolve("DD_Codetable_Mapping_2024-01-01.xlsx");
        net.cumba.cdisc.metadata.store.seed.codetable.CodetableWorkbooks.ddShaped().write(added);
        startOnce(file, p, source);
        assertEquals(2, source.calls.get(), "an added file re-seeds");
        startOnce(file, p, source);
        assertEquals(2, source.calls.get(), "and only once");

        Files.delete(added);
        startOnce(file, p, source);
        assertEquals(3, source.calls.get(), "a removed file re-seeds");
        startOnce(file, p, source);
        assertEquals(3, source.calls.get());
    }


    /**
     * Review REV-C L-1: a codetables part a NEWER reader wrote reads as not seeded on this older
     * editor; the folder is not compared with it, so it is not re-seeded on every start (two builds
     * sharing the store would alternate). A part of this build's revision still re-seeds when the
     * folder's files differ.
     */
    @Test
    void aNewerReadersPartIsNotReseededFromTheSameFolder(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        Path folder = Files.createDirectories(aDir.resolve("codetables"));
        net.cumba.cdisc.metadata.store.seed.codetable.CodetableWorkbooks.ddShaped()
                .write(folder.resolve("DD_Codetable_Mapping_2023-06-30.xlsx"));
        EditorProperties p = props(SeedType.GITHUB_PKL, "v0.17.1");
        p.getStore().getSeed().setCodetablesDir(folder.toString());
        FakeSource source = new FakeSource()
        {

            @Override
            void write(Request aRequest, Path aStaging) throws IOException
            {
                TestStore.writeWithCodetables(aStaging,
                        net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader
                                .read(aRequest.codetablesDir()).codetables());
            }
        };
        startOnce(file, p, source);
        assertEquals(1, source.calls.get());

        // A newer build re-seeded the shared store from the same folder.
        TestStore.writeWithCodetables(file, net.cumba.cdisc.metadata.store.CodetableFixtures.seeded(
                net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader.REVISION + 1));
        startOnce(file, p, source);
        assertEquals(1, source.calls.get(), "a newer reader's part is left alone");

        // Premise: this build's own part with other files does re-seed.
        TestStore.writeWithCodetables(file, net.cumba.cdisc.metadata.store.CodetableFixtures.seeded(
                net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader.REVISION));
        startOnce(file, p, source);
        assertEquals(2, source.calls.get(), "this build's part with other files re-seeds");
    }


    private static void startOnce(Path aFile, EditorProperties aProps, StoreSeedSource aSource)
        throws Exception
    {
        try (EngineStore store = new EngineStore(aFile))
        {
            Optional<CompletableFuture<Void>> run = new StoreSeeding(store, aProps, aSource)
                    .start();
            if (run.isPresent())
            {
                await(run);
                assertTrue(store.available(), store.unavailableReason());
            }
        }
    }


    @Test
    void theScratchPrefixIsTheStoresName()
    {
        assertEquals("metadata-store.zip.seed-scratch-",
                StoreSeeding.scratchPrefix(Path.of("vol", "metadata-store.zip.seed-staging-123")));
        assertEquals("other.zip.seed-scratch-",
                StoreSeeding.scratchPrefix(Path.of("vol", "other.zip")));
    }


    /** MED-3: running out of memory ends in SEED_FAILED with the remedy, never stuck SEEDING. */
    @Test
    void runningOutOfMemoryEndsInSeedFailed(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        StoreSeedSource starved = (aRequest, aStaging) ->
        {
            throw new OutOfMemoryError("Java heap space");
        };
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), starved).start());
            assertEquals(EngineStore.Condition.SEED_FAILED, store.condition());
            assertFalse(store.seeding());
            assertEquals("seed failed (GITHUB_PKL v0.17.1): out of memory — give the service more"
                    + " heap (JAVA_OPTS -Xmx)", store.seedStatus());
        }
        assertEquals(List.of("metadata-store.zip.seed.lock"), names(aDir), "no staging file left");
    }


    /** LOW-5: a lock that cannot be taken at all is told apart from one held elsewhere. */
    @Test
    void aSeedLockThatCannotBeTakenSaysWhy(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        // a directory where the lock file belongs: opening it fails
        Files.createDirectories(StoreSeeding.lockOf(file));
        FakeSource source = new FakeSource();
        try (EngineStore store = new EngineStore(file))
        {
            assertTrue(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), source)
                    .start().isEmpty());
            assertEquals(EngineStore.Condition.SEED_FAILED, store.condition());
            String status = store.seedStatus();
            assertTrue(
                    status.startsWith(
                            "seed failed (GITHUB_PKL v0.17.1): the seed lock was not taken: "),
                    status);
            assertFalse(status.contains(aDir.toString()), status);
        }
        assertEquals(0, source.calls.get());
    }


    /**
     * MED-2: the seed record failing after the store moved in is a status note, the store serves.
     * The record is made unwritable at the "seeded" log line, which comes between the move and the
     * record: a directory takes the record's place.
     */
    @Test
    void aSeedRecordNotWrittenIsANoteAndTheStoreServes(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        Logger log = (Logger) LoggerFactory.getLogger(StoreSeeding.class);
        AppenderBase<ILoggingEvent> blocker = new AppenderBase<>()
        {

            @Override
            protected void append(ILoggingEvent aEvent)
            {
                if (aEvent.getFormattedMessage().startsWith("metadata store seeded ("))
                {
                    try
                    {
                        Path sidecar = StoreSeeding.sidecarOf(file);
                        Files.delete(sidecar);
                        Files.createDirectories(sidecar.resolve("blocked"));
                    }
                    catch (IOException e)
                    {
                        throw new UncheckedIOException(e);
                    }
                }
            }
        };
        blocker.start();
        log.addAppender(blocker);
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), new FakeSource())
                    .start());
            assertTrue(store.available(), store.unavailableReason());
            assertEquals("seeded GITHUB_PKL v0.17.1", provenance(store));
            String status = store.seedStatus();
            assertTrue(
                    status.startsWith(
                            "seeded (GITHUB_PKL v0.17.1) but the seed record was not written ("),
                    status);
            assertTrue(status.endsWith("); re-seeded at the next start"), status);
            assertFalse(status.contains(aDir.toString()), status);
        }
        finally
        {
            log.detachAppender(blocker);
        }
    }


    /**
     * SL-C13 (owner 2026-11-13): a COMPLETE seed over an open store that no longer holds some of
     * its products (the configured source offers fewer) is published as before, with a WARN naming
     * them; the same note is the seed status {@code /api/info} shows after {@code reopen}, which
     * would have replaced a note set before the move. A seed that keeps every product leaves the
     * status empty.
     */
    @Test
    void aCompleteSeedDroppingProductsIsPublishedWithAWarningAndAStatusNote(@TempDir Path aDir)
        throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.write(file, "old");
        StoreSeeding.writeSidecar(file,
                new StoreSeeding.Sidecar("GITHUB_PKL", "v0.16.0", "2026-01-01T00:00:00Z", null));
        StoreSeedSource igOnly = (aRequest, aStaging) ->
        {
            TestStore.writeIgOnly(aStaging, "seeded " + aRequest.tag());
            return new StoreSeedSource.Outcome("1 product, 1 CT package", 1, 1, List.of(),
                    "fake@" + aRequest.tag());
        };
        Logger log = (Logger) LoggerFactory.getLogger(StoreSeeding.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        log.addAppender(events);
        String note = "published (GITHUB_PKL v0.17.1) without 2 of the 3 products the previous"
                + " store held: [" + TestStore.MODEL_KEY + ", " + TestStore.ADAM_KEY + "]";
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), igOnly).start());
            assertTrue(store.available(), store.unavailableReason());
            assertEquals("seeded v0.17.1", provenance(store), "published");
            assertEquals(note, store.seedStatus());
            assertTrue(
                    events.list.stream()
                            .anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                                    && e.getFormattedMessage().equals("metadata store " + note)),
                    events.list::toString);
            assertTrue(StoreSeeding.readSidecar(file).orElseThrow().complete(),
                    "recorded complete: not re-seeded for the loss");
        }
        finally
        {
            log.detachAppender(events);
        }
        // the same products again (another tag): no note
        StoreSeeding.writeSidecar(file,
                new StoreSeeding.Sidecar("GITHUB_PKL", "v0.16.0", "2026-01-01T00:00:00Z", null));
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), igOnly).start());
            assertEquals("", store.seedStatus());
        }
    }


    /**
     * The loss note at a count of 1 (O21 L7): a store holding one product, replaced by a seed
     * without it, names "the 1 product", never "1 of the 1 products".
     */
    @Test
    void aSeedDroppingTheOnlyProductNamesItInTheSingular(@TempDir Path aDir) throws Exception
    {
        Path file = aDir.resolve("metadata-store.zip");
        TestStore.writeIgOnly(file, "old");
        StoreSeeding.writeSidecar(file,
                new StoreSeeding.Sidecar("GITHUB_PKL", "v0.16.0", "2026-01-01T00:00:00Z", null));
        StoreSeedSource modelOnly = (aRequest, aStaging) ->
        {
            TestStore.writeModelOnly(aStaging, "seeded " + aRequest.tag());
            return new StoreSeedSource.Outcome("1 product, 1 CT package", 1, 1, List.of(),
                    "fake@" + aRequest.tag());
        };
        try (EngineStore store = new EngineStore(file))
        {
            await(new StoreSeeding(store, props(SeedType.GITHUB_PKL, "v0.17.1"), modelOnly)
                    .start());
            assertTrue(store.available(), store.unavailableReason());
            assertEquals("published (GITHUB_PKL v0.17.1) without the 1 product the previous store"
                    + " held: [" + TestStore.IG_KEY + "]", store.seedStatus());
        }
    }


    /** A lock refused in this JVM closes the channel it opened (no descriptor per attempt). */
    @Test
    void aRefusedSeedLockLeavesNoChannelOpen(@TempDir Path aDir) throws Exception
    {
        assumeTrue(
                ManagementFactory.getOperatingSystemMXBean() instanceof UnixOperatingSystemMXBean,
                "counts open descriptors");
        UnixOperatingSystemMXBean os = (UnixOperatingSystemMXBean) ManagementFactory
                .getOperatingSystemMXBean();
        Path file = aDir.resolve("metadata-store.zip");
        int attempts = 64;
        try (StoreSeeding.SeedLock held = StoreSeeding.SeedLock.tryAcquire(file).orElseThrow())
        {
            assertNotNull(held);
            long before = os.getOpenFileDescriptorCount();
            for (int i = 0; i < attempts; i++)
            {
                assertTrue(StoreSeeding.SeedLock.tryAcquire(file).isEmpty(), "held");
            }
            long opened = os.getOpenFileDescriptorCount() - before;
            assertTrue(opened < attempts / 2,
                    opened + " descriptors left open by " + attempts + " refused attempts");
        }
    }


    /**
     * TS-12c: whatever the lock attempt answers short of a lock — none (another PROCESS holds it),
     * an I/O failure or a runtime failure — the channel it was taken on is closed, and a failure
     * reaches the caller unchanged.
     */
    @Test
    void aSeedLockNotTakenClosesItsChannelOnEveryPath(@TempDir Path aDir) throws IOException
    {
        Path file = aDir.resolve("metadata-store.zip");
        AtomicReference<FileChannel> seen = new AtomicReference<>();

        assertTrue(StoreSeeding.SeedLock.tryAcquire(file, ch ->
        {
            seen.set(ch);
            return null;
        }).isEmpty(), "held by another process");
        assertFalse(seen.getAndSet(null).isOpen(), "closed when another process holds the lock");

        IOException io = new IOException("lock refused by the file system");
        assertEquals(io,
                assertThrows(IOException.class, () -> StoreSeeding.SeedLock.tryAcquire(file, ch ->
                {
                    seen.set(ch);
                    throw io;
                })));
        assertFalse(seen.getAndSet(null).isOpen(), "closed when the attempt fails");

        IllegalStateException rt = new IllegalStateException("a broken channel");
        assertEquals(rt, assertThrows(IllegalStateException.class,
                () -> StoreSeeding.SeedLock.tryAcquire(file, ch ->
                {
                    seen.set(ch);
                    throw rt;
                })));
        assertFalse(seen.get().isOpen(), "closed when the attempt throws at run time");
    }
}
