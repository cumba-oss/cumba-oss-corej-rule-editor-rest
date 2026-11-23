package net.cumba.corej.editor.engine;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import net.cumba.cdisc.metadata.store.CodetableState;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.StoredCodetables;
import net.cumba.cdisc.metadata.store.seed.StoreErrata;
import net.cumba.cdisc.metadata.store.seed.StoreReferenceLists;
import net.cumba.cdisc.metadata.store.seed.StoreSupplements;
import net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader;
import net.cumba.cdisc.metadata.store.standards.StoreCatalogue;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.config.EditorProperties.SeedType;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The container seeds its own metadata store at START-UP (owner, 2026-10-08): {@code
 * editor.store.seed.type} = {@code GITHUB_PKL} (default; the pickles of cdisc-rules-engine at
 * {@code pkl-tag}), {@code API} (the CDISC Library with {@code api-key}) or {@code NONE} (mounted
 * by hand).
 *
 * <p>
 * <b>When</b> ({@link #decide}): the store file is absent, or refused for an OLDER format (with or
 * without a seed record); or this instance seeded it (the {@linkplain Sidecar sidecar} beside it
 * says so) from another type or tag than the configured one, or its last seed was INCOMPLETE (a
 * fetch failed) or never recorded (PENDING: the process died between the move and the record), or
 * the configured codetables folder is another one, or the same one whose recognised files (name and
 * SHA-256) differ from the ones the store's codetables part was read from (review REV-B M2), or the
 * store was corrected under another errata register than this build's ({@link StoreErrata}, R-N19
 * N19-M1: a register change reaches a store only through a seed; a failed re-seed keeps the store
 * and warns that it stays on the old register). A store written by a NEWER build is never replaced;
 * a store of the current format without a sidecar (mounted by hand) or one that is unreadable (a
 * directory included) is left alone.
 * </p>
 *
 * <p>
 * <b>How</b>: in the background — the service starts and serves at once. Without an open store the
 * engine info says {@code "metadata store is being seeded (GITHUB_PKL v0.17.1)…"}, a failure says
 * why, and the service keeps running without a store; an open store (a re-seed) keeps serving until
 * the new one replaces it. Whatever the store's availability, {@code seeding} and
 * {@code seedStatus} on {@code /api/info} tell the last or ongoing seed's state. The whole seed
 * holds a file lock ({@code <store>.seed.lock}): a second process on the same volume does not seed.
 * The store is written to a staging file in the SAME directory, opened to prove it is a store; a
 * PENDING sidecar is written; the staging file is moved over the final path atomically,
 * {@link EngineStore#reopen} publishes it at once (analysis and completion use it without a
 * restart), and only then the real sidecar replaces the PENDING one.
 * </p>
 *
 * <p>
 * An INCOMPLETE seed (the source failed delivering a product or CT package, MED-1) is published
 * only when no store is open (better than nothing), recorded {@code "complete": false} so the next
 * start re-seeds; over an open store it is dropped and the old store kept. A COMPLETE seed is
 * published whatever it drops; when it no longer holds some of the open store's products (the
 * configured source offers fewer), a WARN names them and the seed status on {@code /api/info}
 * carries the same note (SL-C13).
 * </p>
 *
 * <p>
 * ⛔ The API key never reaches a log line, a reason or {@code /api/info}: a failure's message is
 * scrubbed of it, and of the store's directory (security review L8).
 * </p>
 */
@Component
public class StoreSeeding
{

    static final Logger LOG = LoggerFactory.getLogger(StoreSeeding.class);

    /** The sidecar's suffix: {@code metadata-store.zip.seed.json}. */
    static final String SIDECAR_SUFFIX = ".seed.json";

    /** The lock's suffix: {@code metadata-store.zip.seed.lock} (left in place, never deleted). */
    static final String LOCK_SUFFIX = ".seed.lock";

    /** The staging file's infix: {@code metadata-store.zip.seed-staging-<random>}. */
    static final String STAGING_INFIX = ".seed-staging-";

    /** The scratch directory's infix: {@code metadata-store.zip.seed-scratch-<random>}. */
    static final String SCRATCH_INFIX = ".seed-scratch-";

    /** What a held lock reports. */
    static final String LOCK_HELD = "another process is seeding this store";

    /** A cdisc-rules-engine tag as it may appear in the archive URL. */
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

    /** Reads a sidecar written by any build: an unknown field is ignored (LOW-8). */
    private static final JsonMapper SIDECAR_READER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    /**
     * What {@link StoreSeeding} records beside a store it seeded.
     *
     * @param type
     *            the seed type
     * @param tag
     *            the cdisc-rules-engine tag ({@code GITHUB_PKL}), else null
     * @param seededAt
     *            when (ISO-8601)
     * @param source
     *            the seeder's source reference (repository at tag and commit), or null
     * @param complete
     *            false when a fetch failed (the next start re-seeds); null (an older record) counts
     *            as complete
     * @param pending
     *            true while the store is being moved into place: a record left PENDING never
     *            matches the configured source, so the next start re-seeds
     * @param codetablesDir
     *            the absolute codetables folder the seed read (G-350), null when none was
     *            configured (an older record counts as none): part of the source, so another
     *            configured folder re-seeds
     */
    public record Sidecar(String type, @Nullable String tag, String seededAt,
            @Nullable String source, @Nullable Boolean complete, @Nullable Boolean pending,
            @Nullable String codetablesDir)
    {

        /** A record without a codetables folder. */
        public Sidecar(String aType, @Nullable String aTag, String aSeededAt,
                @Nullable String aSource, @Nullable Boolean aComplete, @Nullable Boolean aPending)
        {
            this(aType, aTag, aSeededAt, aSource, aComplete, aPending, null);
        }


        /** A complete, recorded seed. */
        public Sidecar(String aType, @Nullable String aTag, String aSeededAt,
                @Nullable String aSource)
        {
            this(aType, aTag, aSeededAt, aSource, Boolean.TRUE, null);
        }


        /** The record written before the move. */
        static Sidecar pending(String aType, @Nullable String aTag, String aSeededAt)
        {
            return new Sidecar(aType, aTag, aSeededAt, null, null, Boolean.TRUE);
        }


        boolean isPending()
        {
            return Boolean.TRUE.equals(pending);
        }


        boolean isIncomplete()
        {
            return Boolean.FALSE.equals(complete);
        }
    }


    /** What the start-up decides. */
    public record Plan(boolean seed, String why)
    {

        static Plan skip(String aWhy)
        {
            return new Plan(false, aWhy);
        }


        static Plan seed(String aWhy)
        {
            return new Plan(true, aWhy);
        }
    }

    /** The errata register of a store whose provenance records none (seeded before it existed). */
    static final String NO_ERRATA = "none";

    /**
     * The configured codetables folder against the open store's part (review REV-B M2): the
     * folder's recognised files and the files the part was seeded from, each file name to
     * lower-case SHA-256 hex — or why the folder could not be read, or {@link NotCompared} when
     * there is nothing to compare (no folder, no open store).
     */
    sealed interface FolderFiles
    {

        /** Nothing compared. */
        record NotCompared() implements FolderFiles
        {
        }


        /**
         * The folder was read.
         *
         * @param folder
         *            the folder's recognised files
         * @param seededFrom
         *            the files the store's part was seeded from (empty without a part)
         */
        record Read(Map<String, String> folder,
                Map<String, String> seededFrom) implements FolderFiles
        {

            /** Immutable copies. */
            public Read
            {
                folder = Map.copyOf(folder);
                seededFrom = Map.copyOf(seededFrom);
            }


            boolean differ()
            {
                return !folder.equals(seededFrom);
            }
        }


        /**
         * The folder could not be read (a seed from it would fail the same way).
         *
         * @param why
         *            the reader's message
         */
        record Unreadable(String why) implements FolderFiles
        {
        }

        /** Nothing compared. */
        FolderFiles NOT_COMPARED = new NotCompared();

        /**
         * Reads {@code aFolder} with the store's own {@link CodetableFolderReader} (the same
         * recognition a seed records: name pattern, known ids, one file per edition) and pairs it
         * with the part's recorded sources.
         */
        static FolderFiles of(Path aFolder, StoredCodetables aPart)
        {
            try
            {
                return new Read(sourcesOf(CodetableFolderReader.read(aFolder).codetables()),
                        sourcesOf(aPart));
            }
            catch (IOException | RuntimeException e)
            {
                return new Unreadable(String.valueOf(e.getMessage()));
            }
        }


        /** The files a part was seeded from (file name to SHA-256); empty without a part. */
        static Map<String, String> sourcesOf(StoredCodetables aPart)
        {
            Map<String, String> files = new TreeMap<>();
            if (aPart instanceof StoredCodetables.Seeded seeded)
            {
                seeded.sources().forEach(src -> files.put(src.file(), src.sha256()));
            }
            return files;
        }
    }


    /** The seed lock on {@code <store>.seed.lock}, held for the whole seed (LOW-5). */
    static final class SeedLock implements AutoCloseable
    {

        private final FileChannel channel;

        private final FileLock lock;

        private SeedLock(FileChannel aChannel, FileLock aLock)
        {
            channel = aChannel;
            lock = aLock;
        }

        /**
         * How the lock is taken on the opened channel (visible for tests, PLAN-test-seams-flb
         * TS-12c): {@link FileChannel#tryLock()} in production. A test makes it answer null, as
         * when another PROCESS holds the lock, or throw, so that the channel's close on each
         * failure is observable.
         */
        @FunctionalInterface
        interface Locker
        {

            @Nullable
            FileLock tryLock(FileChannel aChannel) throws IOException;
        }

        /**
         * Takes the lock without waiting.
         *
         * @return the lock, or empty when another process (or another seed in this JVM) holds it
         */
        static Optional<SeedLock> tryAcquire(Path aStore) throws IOException
        {
            return tryAcquire(aStore, FileChannel::tryLock);
        }


        /**
         * {@link #tryAcquire(Path)} with the lock taken by {@code aLocker} (visible for tests,
         * TS-12c).
         */
        static Optional<SeedLock> tryAcquire(Path aStore, Locker aLocker) throws IOException
        {
            FileChannel ch = FileChannel.open(lockOf(aStore), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE);
            try
            {
                FileLock l = aLocker.tryLock(ch);
                if (l == null)
                {
                    ch.close();
                    return Optional.empty();
                }
                return Optional.of(new SeedLock(ch, l));
            }
            catch (OverlappingFileLockException _)
            {
                ch.close();
                return Optional.empty();
            }
            catch (IOException | RuntimeException e)
            {
                ch.close();
                throw e;
            }
        }


        @Override
        public void close()
        {
            try
            {
                lock.release();
                channel.close();
            }
            catch (IOException e)
            {
                LOG.warn("seed lock not released cleanly: {}", e.getMessage());
            }
        }
    }

    private final EngineStore store;

    private final EditorProperties.Seed config;

    private final StoreSeedSource source;

    private final AtomicBoolean started = new AtomicBoolean();

    private volatile @Nullable CompletableFuture<Void> running;

    /** The open store's errata register when it is not this build's, else {@code null}. */
    private volatile @Nullable String staleErrata;

    /**
     * Creates the seeding over the injected store it fills, the {@code editor.store.seed} settings
     * and the seed source; nothing starts before {@link #onReady()}.
     */
    public StoreSeeding(EngineStore aStore, EditorProperties aProperties, StoreSeedSource aSource)
    {
        store = aStore;
        config = aProperties.getStore().getSeed();
        source = aSource;
    }


    /** Starts the start-up seed once the service is up (it serves while the seed runs). */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady()
    {
        start();
    }


    /**
     * Sweeps an interrupted seed's leftovers (under the lock), decides and, when a seed is due,
     * starts it on a background thread holding the lock.
     *
     * @return the running seed, completing when it is over (successfully or not — a failure is
     *         reported through {@link EngineStore#status()}, never thrown); empty when nothing was
     *         due or a seed already ran
     */
    public Optional<CompletableFuture<Void>> start()
    {
        if (!started.compareAndSet(false, true))
        {
            return Optional.empty();
        }
        Path target = store.path().orElse(null);
        Optional<SeedLock> lock = Optional.empty();
        String lockProblem = null;
        if (target != null)
        {
            try
            {
                // an empty lock is LOCK_HELD below, where a seed would start
                lock = lockAndSweep(target);
            }
            catch (IOException | RuntimeException e)
            {
                LOG.warn("metadata store seed lock not taken: {}", e.getMessage());
                lockProblem = "the seed lock was not taken: "
                        + scrub(String.valueOf(e.getMessage()), target);
            }
        }
        Path folder = codetablesDir();
        EngineStore.Condition condition = store.condition();
        StoredCodetables part = store.codetables();
        // Review REV-C L-1: a part a NEWER reader wrote reads as not seeded here; comparing the
        // folder with it would re-seed it on every start of this older editor, so two builds
        // sharing the store would alternate. It is left alone, and the log says why.
        OptionalInt newerPart = folder != null && target != null
                && condition == EngineStore.Condition.OPEN
                && part.state() == CodetableState.NOT_SEEDED
                        ? CodetableFolderReader.newerReaderRevision(target)
                        : OptionalInt.empty();
        FolderFiles folderFiles = folder != null && condition == EngineStore.Condition.OPEN
                && newerPart.isEmpty() ? FolderFiles.of(folder, part) : FolderFiles.NOT_COMPARED;
        if (newerPart.isPresent())
        {
            LOG.warn(
                    "the metadata store's codetables were written by a newer build (reader"
                            + " revision {} > {}), which this build cannot read; editor.store.seed"
                            + ".codetables-dir is not compared with them, so they are not re-seeded"
                            + " automatically",
                    newerPart.getAsInt(), CodetableFolderReader.REVISION);
        }
        if (folderFiles instanceof FolderFiles.Unreadable unreadable)
        {
            LOG.warn("editor.store.seed.codetables-dir cannot be read ({}); its files are not"
                    + " compared with the store's codetables", unreadable.why());
        }
        String errata = storeErrata();
        staleErrata = StoreErrata.shippedDigest().equals(errata) ? null : errata;
        Plan plan = decide(config.getType(), config.getPklTag(), target, condition,
                target == null ? Optional.empty() : readSidecar(target), folder, part.state(),
                folderFiles, errata, staleReferenceLists());
        LOG.info("metadata store seeding ({}, {}): {}", config.getType(), label(), plan.why());
        warnIfNewerReferenceLists(plan.seed() && target != null);
        if (!plan.seed() || target == null)
        {
            lock.ifPresent(SeedLock::close);
            warnIfStaleErrataKept();
            return Optional.empty();
        }
        String label = label();
        if (lockProblem != null || lock.isEmpty())
        {
            String why = lockProblem == null ? LOCK_HELD : lockProblem;
            LOG.warn("metadata store seeding ({}) not started: {}", label, why);
            failed(label, why);
            warnIfStaleErrataKept();
            return Optional.empty();
        }
        SeedLock held = lock.get();
        store.seeding("metadata store is being seeded (" + label + ")…",
                "seeding (" + label + ")…");
        CompletableFuture<Void> done = new CompletableFuture<>();
        running = done;
        Thread.ofPlatform().daemon().name("metadata-store-seed").start(() ->
        {
            try (held)
            {
                run(target, label);
            }
            finally
            {
                done.complete(null);
            }
        });
        return Optional.of(done);
    }


    /**
     * Takes the seed lock and sweeps leftovers under it. With {@code NONE} the lock (and its file)
     * is taken only when there is something to sweep, so a hand-mounted directory gets no file.
     *
     * @return the lock, or empty when it is held elsewhere (nothing swept) or not needed
     */
    private Optional<SeedLock> lockAndSweep(Path aTarget) throws IOException
    {
        Path dir = aTarget.toAbsolutePath().getParent();
        if (dir == null)
        {
            return Optional.empty();
        }
        String name = String.valueOf(aTarget.getFileName());
        if (config.getType() == SeedType.NONE)
        {
            if (!Files.isDirectory(dir) || !hasLeftovers(dir, name))
            {
                return Optional.empty();
            }
        }
        else
        {
            Files.createDirectories(dir);
        }
        Optional<SeedLock> lock = SeedLock.tryAcquire(aTarget);
        if (lock.isPresent())
        {
            sweep(dir, name);
        }
        else
        {
            LOG.info("metadata store seed lock {} is held by another process; not swept",
                    lockOf(aTarget));
        }
        return lock;
    }


    /**
     * The errata register the open store records ({@value #NO_ERRATA} for none); this build's when
     * no store is open (nothing to compare).
     */
    private String storeErrata()
    {
        return store.store()
                .map(s -> Objects.requireNonNullElse(StoreErrata.recordedDigest(s), NO_ERRATA))
                .orElseGet(StoreErrata::shippedDigest);
    }


    /**
     * PLAN-feature-store-iso3166-countries LOW-3 / CL-P56 MED-B: the reference-lists digest the
     * open store records when its lists are not this build's ({@code "none"} when it records none
     * or an older build dropped the part), else {@code null} — also without an open store, and for
     * a part a NEWER build wrote, which never re-seeds the store on its own (a WARN names its
     * revision, {@link #warnIfNewerReferenceLists}), so two builds sharing the store do not
     * alternate.
     */
    private @Nullable String staleReferenceLists()
    {
        MetadataStore open = store.store().orElse(null);
        if (open == null)
        {
            return null;
        }
        if (StoreReferenceLists.writtenByNewerBuild(open))
        {
            return null;
        }
        if (StoreReferenceLists.isCurrent(open))
        {
            return null;
        }
        return Objects.requireNonNullElse(StoreReferenceLists.recordedDigest(open), NO_ERRATA);
    }


    /**
     * CL-P56 MED-B / RV-P56T2 LOW-2: the WARN for a reference-lists part a NEWER build wrote. Such
     * a part never re-seeds the store on its own; but a re-seed decided for another reason (a stale
     * errata register, a changed source) replaces it with this build's lists, and then the WARN
     * says so instead of "not re-seeding them".
     */
    private void warnIfNewerReferenceLists(boolean aReseeds)
    {
        int newer = store.store().filter(StoreReferenceLists::writtenByNewerBuild)
                .map(s -> s.referenceLists().revision()).orElse(0);
        if (newer > 0)
        {
            LOG.warn(
                    "the metadata store's reference lists were written by a newer build (revision"
                            + " {}); {}",
                    newer, aReseeds
                            ? "the re-seed below replaces them with this build's once it is"
                                    + " published"
                            : "not re-seeding them");
        }
    }


    /**
     * R-N19 N19-M1: a store kept on another errata register than this build's — no seed decided (a
     * store mounted by hand, seeding off), not started, failed (the source unreachable, no API key)
     * or not published over it — still serves, and the log names the register it stays on. Never
     * fails the start.
     */
    private void warnIfStaleErrataKept()
    {
        String stale = staleErrata;
        if (stale != null)
        {
            LOG.warn("the metadata store keeps errata register {}: this build's register {} is not"
                    + " applied to it until a seed replaces it (its corrections are missing until"
                    + " then); the store serves as it is", stale, StoreErrata.shippedDigest());
        }
    }


    /** The seed this instance started, if any (done or not). */
    public Optional<CompletableFuture<Void>> current()
    {
        return Optional.ofNullable(running);
    }


    /**
     * The start-up decision, from the configuration, the configured file's condition and its
     * sidecar.
     */
    static Plan decide(SeedType aType, @Nullable String aTag, @Nullable Path aTarget,
            EngineStore.Condition aCondition, Optional<Sidecar> aSidecar)
    {
        return decide(aType, aTag, aTarget, aCondition, aSidecar, null, CodetableState.NOT_SEEDED);
    }


    /**
     * The start-up decision, the configured codetables folder (G-350) and the open store's
     * codetables state included: a folder other than the one the sidecar records (none counts as
     * one) re-seeds, and so does a configured folder whose part an older reader wrote
     * ({@link CodetableState#OUTDATED}). A part that is {@code NOT_SEEDED} after a seed of the same
     * folder is left alone: the folder held no codetable the reader recognises, and a re-seed would
     * read the same folder again at every start ({@code /api/info} reports the state).
     *
     * @param aCodetablesDir
     *            the configured codetables folder (absolute, normalised), null when none
     * @param aCodetables
     *            the open store's codetables state (read only when the store is OPEN)
     */
    static Plan decide(SeedType aType, @Nullable String aTag, @Nullable Path aTarget,
            EngineStore.Condition aCondition, Optional<Sidecar> aSidecar,
            @Nullable Path aCodetablesDir, CodetableState aCodetables)
    {
        return decide(aType, aTag, aTarget, aCondition, aSidecar, aCodetablesDir, aCodetables,
                FolderFiles.NOT_COMPARED);
    }


    /**
     * The start-up decision with the configured folder's files compared against the part's recorded
     * sources (review REV-B M2): the SAME folder path whose recognised files (name and SHA-256)
     * differ from the ones the store was seeded from re-seeds — added, removed or replaced files,
     * and a folder that held none at the last seed and holds some now. A folder in step with the
     * part stays (a seed records exactly what it read, so the next start compares equal: no loop),
     * and so does a folder that cannot be read (a seed from it would fail the same way).
     *
     * @param aFolderFiles
     *            the folder against the part ({@link FolderFiles#of});
     *            {@link FolderFiles#NOT_COMPARED} when not read
     */
    static Plan decide(SeedType aType, @Nullable String aTag, @Nullable Path aTarget,
            EngineStore.Condition aCondition, Optional<Sidecar> aSidecar,
            @Nullable Path aCodetablesDir, CodetableState aCodetables, FolderFiles aFolderFiles)
    {
        return decide(aType, aTag, aTarget, aCondition, aSidecar, aCodetablesDir, aCodetables,
                aFolderFiles, StoreErrata.shippedDigest());
    }


    /**
     * The start-up decision with the open store's errata register (R-N19 N19-M1, ruling (b)): a
     * store seeded from the configured source but corrected under another register than this
     * build's — or under none — is re-seeded, so the build's corrections reach it (the editor has
     * no refresh switch; without this a register change never reached an existing store). A store
     * mounted by hand, or with seeding off, is still left alone ({@link #start} names its stale
     * register).
     *
     * @param aStoreErrata
     *            the register the open store records ({@link StoreErrata#recordedDigest}),
     *            {@value #NO_ERRATA} when it records none; this build's
     *            ({@link StoreErrata#shippedDigest}) when there is no open store to read
     */
    static Plan decide(SeedType aType, @Nullable String aTag, @Nullable Path aTarget,
            EngineStore.Condition aCondition, Optional<Sidecar> aSidecar,
            @Nullable Path aCodetablesDir, CodetableState aCodetables, FolderFiles aFolderFiles,
            String aStoreErrata)
    {
        return decide(aType, aTag, aTarget, aCondition, aSidecar, aCodetablesDir, aCodetables,
                aFolderFiles, aStoreErrata, null);
    }


    /**
     * The start-up decision with the open store's reference lists too
     * (PLAN-feature-store-iso3166-countries LOW-3): a store seeded from the configured source whose
     * reference lists are not this build's is re-seeded, as for the errata register.
     *
     * @param aStaleReferenceLists
     *            the reference-lists digest the open store records when it is not this build's
     *            ({@code "none"} for none), {@code null} when current, from a newer build (never
     *            re-seeded, CL-P56 MED-B) or not read
     */
    static Plan decide(SeedType aType, @Nullable String aTag, @Nullable Path aTarget,
            EngineStore.Condition aCondition, Optional<Sidecar> aSidecar,
            @Nullable Path aCodetablesDir, CodetableState aCodetables, FolderFiles aFolderFiles,
            String aStoreErrata, @Nullable String aStaleReferenceLists)
    {
        if (aType == SeedType.NONE)
        {
            return Plan.skip("seeding is off (NONE)");
        }
        if (aTarget == null)
        {
            return Plan.skip("no metadata store file is configured, nothing to seed into");
        }
        return switch (aCondition)
        {
        case ABSENT -> Plan.seed("the store file does not exist");
        case OLDER_FORMAT -> Plan.seed("the store is of an older format");
        case NEWER_FORMAT -> Plan
                .skip("the store was written by a newer build and is never replaced automatically");
        case UNREADABLE -> Plan.skip("the store is unreadable; left alone (replace it by hand"
                + " or delete it to have it seeded)");
        case OPEN -> aSidecar
                .map(s -> decideOpen(s, aType, aTag, aCodetablesDir, aCodetables, aFolderFiles,
                        aStoreErrata, aStaleReferenceLists))
                .orElseGet(() -> Plan
                        .skip("the store has no seed record (mounted by hand); left alone"));
        case NOT_CONFIGURED, SEEDING, SEED_FAILED -> Plan
                .skip("nothing to do (" + aCondition + ")");
        };
    }


    private static Plan decideOpen(Sidecar aSidecar, SeedType aType, @Nullable String aTag,
            @Nullable Path aCodetablesDir, CodetableState aCodetables, FolderFiles aFolderFiles,
            String aStoreErrata, @Nullable String aStaleReferenceLists)
    {
        if (aSidecar.isPending())
        {
            return Plan.seed("the last seed was interrupted before it was recorded");
        }
        if (!sameSource(aSidecar, aType, aTag))
        {
            return Plan.seed("the store was seeded from " + aSidecar.type()
                    + (aSidecar.tag() == null ? "" : " " + aSidecar.tag())
                    + ", the configured source differs");
        }
        if (aSidecar.isIncomplete())
        {
            return Plan.seed("the last seed from the configured source was incomplete");
        }
        String folder = aCodetablesDir == null ? null : aCodetablesDir.toString();
        if (!Objects.equals(folder, aSidecar.codetablesDir()))
        {
            return Plan.seed(folder == null
                    ? "the store was seeded with a codetables folder, none is configured now"
                    : aSidecar.codetablesDir() == null
                            ? "a codetables folder is configured, the store was seeded without one"
                            : "the store was seeded from another codetables folder");
        }
        if (folder != null && aCodetables == CodetableState.OUTDATED)
        {
            return Plan.seed("the store's codetables were read by an older reader revision");
        }
        if (folder != null && aFolderFiles instanceof FolderFiles.Read read && read.differ())
        {
            return Plan.seed("the codetables folder's files differ from the ones the store was"
                    + " seeded from");
        }
        if (!StoreErrata.shippedDigest().equals(aStoreErrata))
        {
            return Plan.seed("the store was corrected under errata register " + aStoreErrata
                    + ", this build's is " + StoreErrata.shippedDigest()
                    + ": re-seeded so the build's corrections apply");
        }
        if (aStaleReferenceLists != null)
        {
            return Plan.seed("the store holds reference lists " + aStaleReferenceLists
                    + ", this build's are " + StoreReferenceLists.shippedDigest()
                    + ": re-seeded so the build's reference lists apply");
        }
        return Plan.skip("the store was seeded from the configured source");
    }


    /** Whether the sidecar records the configured source; a PENDING record never does. */
    static boolean sameSource(Sidecar aSidecar, SeedType aType, @Nullable String aTag)
    {
        if (aSidecar.isPending() || !aType.name().equals(aSidecar.type()))
        {
            return false;
        }
        return aType != SeedType.GITHUB_PKL || Objects.equals(strip(aTag), aSidecar.tag());
    }


    private static @Nullable String strip(@Nullable String aValue)
    {
        return aValue == null ? null : aValue.strip();
    }


    /**
     * {@code editor.store.seed.codetables-dir} as an absolute, normalised path (the form the
     * sidecar records), null when blank.
     */
    @Nullable
    Path codetablesDir()
    {
        String dir = strip(config.getCodetablesDir());
        return dir == null || dir.isEmpty() ? null : Path.of(dir).toAbsolutePath().normalize();
    }


    /** {@code GITHUB_PKL v0.17.1} or {@code API} — never the key. */
    String label()
    {
        SeedType type = config.getType();
        return type == SeedType.GITHUB_PKL ? type + " " + strip(config.getPklTag()) : type.name();
    }


    /** The sidecar beside {@code aStore}. */
    static Path sidecarOf(Path aStore)
    {
        return aStore.resolveSibling(aStore.getFileName() + SIDECAR_SUFFIX);
    }


    /** The lock file beside {@code aStore}. */
    static Path lockOf(Path aStore)
    {
        return aStore.resolveSibling(aStore.getFileName() + LOCK_SUFFIX);
    }


    /**
     * The scratch prefix for a staging file {@code <store>.seed-staging-…}:
     * {@code <store>.seed-scratch-}, so the sweep finds a killed run's scratch.
     */
    static String scratchPrefix(Path aStaging)
    {
        String n = String.valueOf(aStaging.getFileName());
        int at = n.indexOf(STAGING_INFIX);
        return (at > 0 ? n.substring(0, at) : n) + SCRATCH_INFIX;
    }


    /** The sidecar, when there is a readable one; an unreadable one counts as none (warned). */
    static Optional<Sidecar> readSidecar(Path aStore)
    {
        Path file = sidecarOf(aStore);
        if (!Files.isRegularFile(file))
        {
            return Optional.empty();
        }
        try
        {
            Sidecar s = SIDECAR_READER.readValue(Files.readString(file, StandardCharsets.UTF_8),
                    Sidecar.class);
            return s == null || s.type() == null ? Optional.empty() : Optional.of(s);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("seed record {} unreadable, the store counts as mounted by hand: {}", file,
                    e.getMessage());
            return Optional.empty();
        }
    }


    /** Reports a failed (or not started) seed: the seed status always, the reason without store. */
    private void failed(String aLabel, String aWhy)
    {
        store.seedFailed("metadata store seeding failed (" + aLabel + "): " + aWhy,
                "seed failed (" + aLabel + "): " + aWhy);
    }


    /**
     * The seed itself, on the background thread holding the lock; every outcome ends in the
     * engine's state — an {@link Error} included, never a seed stuck in SEEDING (MED-3).
     */
    void run(Path aTarget, String aLabel)
    {
        long t0 = System.nanoTime();
        Path dir = aTarget.toAbsolutePath().getParent();
        Path staging = null;
        boolean published = false;
        try
        {
            if (dir == null)
            {
                throw new IOException("the store file has no directory");
            }
            Files.createDirectories(dir);
            String tag = config.getType() == SeedType.GITHUB_PKL ? strip(config.getPklTag()) : null;
            if (tag != null && !TAG.matcher(tag).matches())
            {
                throw new IOException(
                        "editor.store.seed.pkl-tag is not a usable tag: '" + tag + "'");
            }
            staging = Files.createTempFile(dir, aTarget.getFileName() + STAGING_INFIX, "");
            Files.delete(staging); // the seeder writes it; it must not find an empty baseline
            StoreSeedSource.Outcome outcome = source.seed(new StoreSeedSource.Request(
                    config.getType(), tag, config.getApiKey(), codetablesDir()), staging);
            if (outcome.products() + outcome.ctPackages() == 0)
            {
                throw new IOException("the seed source yielded no metadata");
            }
            Set<String> stagedProducts = verify(staging);
            logOutcome(outcome, aTarget);
            published = publish(aTarget, aLabel, tag, staging, outcome, stagedProducts, t0);
        }
        catch (OutOfMemoryError e)
        {
            LOG.error("metadata store seeding ({}) ran out of memory: {}", aLabel, e.getMessage());
            failed(aLabel, "out of memory — give the service more heap (JAVA_OPTS -Xmx)");
        }
        catch (IOException | RuntimeException e)
        {
            String why = scrub(String.valueOf(e.getMessage()), aTarget);
            LOG.warn("metadata store seeding ({}) failed after {} s: {} ({})", aLabel,
                    (System.nanoTime() - t0) / 1_000_000_000L, why, e.getClass().getName());
            failed(aLabel, why);
        }
        catch (Error e)
        {
            String message = e.getMessage();
            String why = e.getClass().getSimpleName()
                    + (message == null ? "" : ": " + scrub(message, aTarget));
            LOG.error("metadata store seeding ({}) failed: {} ({})", aLabel, why,
                    e.getClass().getName());
            failed(aLabel, why);
        }
        finally
        {
            if (staging != null)
            {
                deleteQuietly(staging);
            }
            if (!published)
            {
                warnIfStaleErrataKept();
            }
        }
    }


    private void logOutcome(StoreSeedSource.Outcome aOutcome, Path aTarget)
    {
        for (String warning : aOutcome.warnings())
        {
            LOG.warn("metadata store seed warning: {}", scrub(warning, aTarget));
        }
        for (String missed : aOutcome.ctPackagesMissed())
        {
            LOG.warn("metadata store seed: CT package {} missing, the store answers ABSENT for it",
                    missed);
        }
        for (String failure : aOutcome.fetchFailures())
        {
            LOG.warn("metadata store seed FETCH failed: {}", scrub(failure, aTarget));
        }
        for (String detail : aOutcome.details())
        {
            LOG.info("metadata store seed detail: {}", scrub(detail, aTarget));
        }
    }


    /**
     * Publishes a verified staging file (MED-1, MED-2): an incomplete one only when no store is
     * open; a PENDING record before the move, {@link EngineStore#reopen} right after it, the real
     * record last — its failure is a warning and a status note, never a storeless instance. A
     * complete seed that no longer holds some of the open store's products is published as before,
     * with a WARN naming them and a note in the seed status {@code /api/info} shows (SL-C13, owner
     * 2026-11-13: the service does what its configuration says, and says what it dropped). The note
     * travels in the status {@link EngineStore#reopen} sets, because {@code reopen} replaces any
     * earlier seed note.
     *
     * @param aStagedProducts
     *            the staged store's products ({@link #verify})
     * @return whether the staged store replaced the configured file
     */
    private boolean publish(Path aTarget, String aLabel, @Nullable String aTag, Path aStaging,
            StoreSeedSource.Outcome aOutcome, Set<String> aStagedProducts, long aT0)
        throws IOException
    {
        int failures = aOutcome.fetchFailures().size();
        if (!aOutcome.complete() && store.available())
        {
            String note = "seed incomplete (" + aLabel + "): " + failures
                    + " fetches failed; the open store was kept, retried at the next start";
            LOG.warn("metadata store {}", note);
            store.seedNote(note);
            return false;
        }
        // Read before the move: the open store is the one the staged store replaces.
        Optional<MetadataStore> open = store.store();
        int held = open.map(StoreSeeding::heldProducts).map(Set::size).orElse(0);
        List<String> dropped = open.map(o -> noLongerHeld(heldProducts(o), aStagedProducts))
                .orElse(List.of());
        String type = config.getType().name();
        String now = Instant.now().toString();
        writeSidecar(aTarget, Sidecar.pending(type, aTag, now));
        moveAtomically(aStaging, aTarget);
        String status = aOutcome.complete() ? ""
                : "incomplete (" + aLabel + "): " + failures
                        + " fetches failed; re-seeded at the next start";
        if (!dropped.isEmpty())
        {
            String loss = "published (" + aLabel + ") without "
                    + (held == 1 ? "the 1 product"
                            : dropped.size() + " of the " + held + " products")
                    + " the previous store held: " + dropped;
            LOG.warn("metadata store {}", scrub(loss, aTarget));
            status = (status.isEmpty() ? "" : status + "; ") + loss;
        }
        store.reopen(status);
        LOG.info("metadata store seeded ({}) in {} s: {}", aLabel,
                (System.nanoTime() - aT0) / 1_000_000_000L, scrub(aOutcome.summary(), aTarget));
        try
        {
            Path folder = codetablesDir();
            writeSidecar(aTarget, new Sidecar(type, aTag, now, aOutcome.sourceRef(),
                    aOutcome.complete(), null, folder == null ? null : folder.toString()));
        }
        catch (IOException | RuntimeException e)
        {
            String why = scrub(String.valueOf(e.getMessage()), aTarget);
            LOG.warn("metadata store seeded ({}) but its seed record was not written: {}", aLabel,
                    why);
            store.seedNote((status.isEmpty() ? "" : status + "; ") + "seeded (" + aLabel
                    + ") but the seed record was not written (" + why
                    + "); re-seeded at the next start");
        }
        return true;
    }


    /**
     * Opens the staged file: only a store the engine reads replaces anything. Returns the products
     * it holds ({@link #heldProducts}) while it is open, so the publish needs no third load of a
     * store (SL-C13; the seed has an out-of-memory branch).
     */
    static Set<String> verify(Path aStaging) throws IOException
    {
        try (MetadataStore staged = MetadataStore.open(aStaging))
        {
            return heldProducts(staged);
        }
    }


    /**
     * The products a store holds, as the other seed surfaces count them: its catalogue's products,
     * the seed supplements aside (they complete a store, they are not one).
     */
    static Set<String> heldProducts(MetadataStore aStore)
    {
        Set<String> supplements = StoreSupplements.shippedKeys();
        Set<String> held = new TreeSet<>(new StoreCatalogue(aStore).heldProducts());
        held.removeAll(supplements);
        return held;
    }


    /** The products {@code aHeld} has and {@code aStaged} lacks, sorted. */
    static List<String> noLongerHeld(Set<String> aHeld, Set<String> aStaged)
    {
        Set<String> dropped = new TreeSet<>(aHeld);
        dropped.removeAll(aStaged);
        return List.copyOf(dropped);
    }


    /** Moves within one directory: atomic where the file system can, never a copy. */
    static void moveAtomically(Path aFrom, Path aTo) throws IOException
    {
        try
        {
            Files.move(aFrom, aTo, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        }
        catch (AtomicMoveNotSupportedException _)
        {
            Files.move(aFrom, aTo, StandardCopyOption.REPLACE_EXISTING);
        }
    }


    static void writeSidecar(Path aStore, Sidecar aSidecar) throws IOException
    {
        Path file = sidecarOf(aStore);
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(),
                file.getFileName().toString(), ".tmp");
        try
        {
            Files.writeString(temp, Json.write(aSidecar), StandardCharsets.UTF_8);
            moveAtomically(temp, file);
        }
        finally
        {
            deleteQuietly(temp);
        }
    }


    /** Whether a leftover of an interrupted seed lies in {@code aDir}. */
    static boolean hasLeftovers(Path aDir, String aName) throws IOException
    {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(aDir))
        {
            for (Path p : entries)
            {
                if (isLeftover(String.valueOf(p.getFileName()), aName))
                {
                    return true;
                }
            }
        }
        return false;
    }


    private static boolean isLeftover(String aEntry, String aName)
    {
        return aEntry.startsWith(aName + STAGING_INFIX) || aEntry.startsWith(aName + SCRATCH_INFIX)
                || (aEntry.startsWith(aName + SIDECAR_SUFFIX) && aEntry.endsWith(".tmp"));
    }


    /**
     * Leftovers of an interrupted seed (a killed JVM): this store's staging files, scratch
     * directories and sidecar temp files — called only under the seed lock.
     */
    static void sweep(Path aDir, String aName)
    {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(aDir))
        {
            for (Path p : entries)
            {
                String n = String.valueOf(p.getFileName());
                if (!isLeftover(n, aName))
                {
                    continue;
                }
                if (Files.isDirectory(p))
                {
                    EngineStoreSeedSource.deleteTree(p);
                }
                else
                {
                    deleteQuietly(p);
                }
            }
        }
        catch (IOException e)
        {
            LOG.warn("seed leftovers in {} not swept: {}", aDir, e.getMessage());
        }
    }


    private static void deleteQuietly(Path aFile)
    {
        try
        {
            Files.deleteIfExists(aFile);
        }
        catch (IOException e)
        {
            LOG.warn("{} not removed: {}", aFile, e.getMessage());
        }
    }


    /**
     * A message fit for a client and the log: without the API key, and with the store's directory
     * replaced by the file name (security review L8).
     */
    String scrub(String aMessage, Path aTarget)
    {
        String out = aMessage;
        String key = config.getApiKey();
        if (key != null && !key.isBlank())
        {
            out = out.replace(key, "***");
            out = out.replace(key.strip(), "***");
        }
        out = EngineStore.withoutDirectory(out, aTarget);
        Path folder = codetablesDir();
        if (folder != null)
        {
            // a server path, never served (G-350: the reader names its folder in a failure)
            out = out.replace(folder.toString(), "<editor.store.seed.codetables-dir>");
        }
        Path dir = aTarget.toAbsolutePath().getParent();
        if (dir != null)
        {
            out = out.replace(dir.toString(), "…");
        }
        return out;
    }
}
