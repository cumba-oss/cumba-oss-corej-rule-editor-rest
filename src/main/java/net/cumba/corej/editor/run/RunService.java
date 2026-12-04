package net.cumba.corej.editor.run;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.cumba.corej.authoring.RuleFamily;
import net.cumba.corej.authoring.RuleIdMapPackaging;
import net.cumba.corej.core.VersionInfo;
import net.cumba.corej.core.model.Rule;
import net.cumba.corej.core.model.StandardRef;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.engine.CorpusText;
import net.cumba.corej.editor.engine.EngineStore;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.engine.PackageStandards;
import net.cumba.corej.editor.engine.RuleAnalyser;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.git.CorpusSource;
import net.cumba.corej.editor.git.WorkspaceService;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Runs as child JVM workers (PLAN-rule-editor §5.8.5, review H5). A run's inputs are the two
 * buffers (rule, scenario) and the scenario's suite directory as the view serves it: the
 * directory's other files (the sidecars) are exported into a server-owned scratch tree, the
 * scenario buffer is written where the file is or would be, and the worker's
 * {@code SidecarResolver} is rooted at the exported suites tree — so a {@code ../}, absolute or
 * symlinked sidecar path has nothing to reach and the engine refuses it (§5.8.6). The worker never
 * sees the workspace: a read-only user, an anonymous reader and an unsaved buffer all run the same
 * way.
 *
 * <p>
 * A run has three steps, and only the first holds the workspace lock (security review M1, REST
 * review #1): {@link #admit} (one run at a time per runner — a user, or an anonymous client — §5.7;
 * {@code 409 RUN_IN_PROGRESS}; anonymous clients are rate-limited, {@code 429 RATE_LIMITED}),
 * {@link #prepare} (the export — the caller holds the lock), {@link #execute} (a worker slot, the
 * worker, the scratch cleanup — the caller holds NO lock).
 * </p>
 *
 * <p>
 * Limits: {@code editor.run.max-concurrent} workers at once, {@code max-queued} waiting (beyond
 * that {@code 503 RUN_BUSY}), {@code timeout} wall-clock after which the process is killed
 * ({@code ABORTED TIMEOUT}; a run interrupted while its worker runs — a server shutdown — is killed
 * too and reported {@code ABORTED INTERRUPTED}), {@code max-heap} as the worker's {@code -Xmx},
 * {@code max-report-bytes} of answer ({@code ABORTED TOO_LARGE}, security review M5). Anonymous
 * runs have a pool of their own ({@code anonymous-max-concurrent}, {@code anonymous-max-queued},
 * {@code anonymous-timeout}; security review M4), so the public can never take a signed-in author's
 * worker. An anonymous package export runs in that pool under {@code anonymous-export-timeout}
 * (owner 2026-12-04, Q43: a whole-corpus export measured 21–23 s against the 20 s of a run).
 * </p>
 */
@Component
public final class RunService
{

    private static final Logger LOG = LoggerFactory.getLogger(RunService.class);

    static final String RUNS_DIR = ".runs";

    /** The report code of a worker that answered more than {@code max-report-bytes}. */
    static final String TOO_LARGE = "TOO_LARGE";

    /** The report code of a run interrupted while its worker ran (a server shutdown). */
    static final String INTERRUPTED = "INTERRUPTED";

    /** The report code of a worker that failed or answered nothing usable. */
    public static final String WORKER_FAILED = "WORKER_FAILED";

    /** How long past the timeout a worker's own watchdog halts it, should the parent not. */
    static final Duration WATCHDOG_MARGIN = Duration.ofSeconds(15);

    /**
     * The environment a worker inherits, by upper-cased name (security review L4): what starting a
     * JVM needs, nothing that changes the engine's semantics ({@code MAX_ERRORS_PER_RULE} …) and no
     * {@code JAVA_TOOL_OPTIONS}.
     */
    static final Set<String> WORKER_ENVIRONMENT = Set.of("PATH", "SYSTEMROOT", "WINDIR", "TEMP",
            "TMP", "TMPDIR", "LANG", "LC_ALL", "LC_CTYPE", "TZ");

    private final EditorProperties.Run config;

    private final EngineStore store;

    private final PackageStandards standards;

    private final Path runsRoot;

    private final Pool pool;

    private final Pool anonymousPool;

    private final Set<String> active = ConcurrentHashMap.newKeySet();

    private final RateLimiter anonymousLimit;

    /**
     * An anonymous export's worker timeout ({@code anonymous-export-timeout}, owner 2026-12-04).
     */
    private final Duration anonymousExportTimeout;

    private final @Nullable String engineVersion;

    /**
     * Creates the service from {@code editor.run}: the signed-in and the anonymous worker pools (at
     * least one worker each, a negative queue read as none) and the anonymous runs-per-minute
     * limit. Creates the runs' scratch directory under the workspace root.
     *
     * @throws IOException
     *             when the scratch directory cannot be created
     */
    public RunService(EditorProperties aProperties, EngineStore aStore, PackageStandards aStandards,
            WorkspaceService aWorkspaces)
        throws IOException
    {
        config = aProperties.getRun();
        store = aStore;
        standards = aStandards;
        runsRoot = aWorkspaces.root().resolve(RUNS_DIR);
        Files.createDirectories(runsRoot);
        sweep(runsRoot);
        pool = new Pool("run", config.getMaxConcurrent(), config.getMaxQueued(),
                config.getQueueWait(), config.getTimeout());
        anonymousPool = new Pool("anonymous run", config.getAnonymousMaxConcurrent(),
                config.getAnonymousMaxQueued(), config.getQueueWait(),
                config.getAnonymousTimeout());
        anonymousLimit = new RateLimiter(config.getAnonymousRunsPerMinute(), Duration.ofMinutes(1));
        anonymousExportTimeout = config.getAnonymousExportTimeout();
        engineVersion = engineVersion();
    }


    /**
     * Deletes everything under {@code .runs/} at start-up (lane-2 review L3): a server that crashed
     * mid-export leaves its scratch tree there (an export copies its families' rules, up to the
     * whole corpus). No run or export of this server is in flight yet, and no worker outlives its
     * parent for long — its own watchdog halts it {@link #WATCHDOG_MARGIN} past its timeout, and
     * nobody reads its output any more — so every entry is stale. That holds because one server
     * instance owns its workspace root (one instance serves one repository, README); a second
     * instance started on the same root would delete the first's scratch trees in flight.
     */
    static void sweep(Path aRunsRoot) throws IOException
    {
        List<Path> left;
        try (Stream<Path> entries = Files.list(aRunsRoot))
        {
            left = entries.toList();
        }
        for (Path p : left)
        {
            deleteTree(p);
        }
        if (!left.isEmpty())
        {
            LOG.info("deleted {} scratch entries a previous server left under {}", left.size(),
                    aRunsRoot);
        }
    }


    /** The signed-in or the anonymous worker pool (tests hold its slots). */
    Pool pool(boolean anAnonymous)
    {
        return anAnonymous ? anonymousPool : pool;
    }


    /** The runs' scratch directory, {@code <workspace-root>/.runs}. */
    Path runsRoot()
    {
        return runsRoot;
    }


    /** The engine's version, read from the jar that holds {@code Rule} (either twin's name). */
    static @Nullable String engineVersion()
    {
        try
        {
            return VersionInfo.forClass(Rule.class).version();
        }
        catch (RuntimeException e)
        {
            return null;
        }
    }


    /**
     * The engine's version as its jar declares it, read once at construction; {@code null} when it
     * cannot be read.
     */
    public @Nullable String engineVersionOrNull()
    {
        return engineVersion;
    }

    // ---- admission ------------------------------------------------------------------------

    /**
     * One admitted run of one runner; {@link #close() closing} it lets the runner run again.
     * Obtained from {@link #admit}, closed by whoever admitted (try-with-resources).
     */
    public final class Ticket implements AutoCloseable
    {

        private final String runner;

        private final boolean anonymous;

        private final AtomicBoolean closed = new AtomicBoolean();

        Ticket(String aRunner, boolean aAnonymous)
        {
            runner = aRunner;
            anonymous = aAnonymous;
        }


        /** Whether the run uses the anonymous pool and timeout. */
        public boolean anonymous()
        {
            return anonymous;
        }


        @Override
        public void close()
        {
            if (closed.compareAndSet(false, true))
            {
                active.remove(runner);
            }
        }
    }

    /** The runner key of a signed-in user: every session of the user is one runner. */
    public static String userRunner(long aUserId)
    {
        return "user:" + aUserId;
    }


    /** The runner key of an anonymous client (its address key). */
    public static String clientRunner(String aClientKey)
    {
        return "client:" + aClientKey;
    }


    /**
     * Admits a run: one at a time per runner (§5.7, security review M1 — a user cannot multiply
     * workers through tabs or logins), and the anonymous rate limit (§5.8.5).
     *
     * @param aRunner
     *            {@link #userRunner} or {@link #clientRunner}
     * @param aAnonymous
     *            an anonymous client: rate-limited, the anonymous pool
     * @throws EditorException
     *             {@code 409 RUN_IN_PROGRESS}, {@code 429 RATE_LIMITED}
     */
    public Ticket admit(String aRunner, boolean aAnonymous)
    {
        if (!active.add(aRunner))
        {
            throw new EditorException(HttpStatus.CONFLICT, "RUN_IN_PROGRESS",
                    "a run of yours is still in progress: one run at a time — wait for its "
                            + "result");
        }
        if (aAnonymous && !anonymousLimit.tryAcquire(aRunner))
        {
            active.remove(aRunner);
            throw new EditorException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "anonymous runs are limited to " + config.getAnonymousRunsPerMinute()
                            + " per minute per client");
        }
        return new Ticket(aRunner, aAnonymous);
    }


    /**
     * A scenario path is a {@code .cdt} under the suites tree (on top of the allow-list check the
     * caller made); checked before anything is admitted or exported.
     */
    public static void requireScenarioPath(String aScenarioPath)
    {
        if (!aScenarioPath.startsWith(CorpusLayout.SCENARIOS + "/")
                || !aScenarioPath.endsWith(CorpusLayout.CDT))
        {
            throw new EditorException(HttpStatus.BAD_REQUEST, "BAD_PATH",
                    "a scenario is a .cdt file under " + CorpusLayout.SCENARIOS);
        }
    }


    /**
     * Run one rule buffer against one scenario buffer: {@link #admit}, {@link #prepare},
     * {@link #execute} in one call — for a caller that holds no lock on the source (tests, an
     * immutable snapshot).
     *
     * @param aAnonymousKey
     *            the client key of an anonymous request, else {@code null} (no per-runner guard)
     */
    public RunReport run(CorpusSource aSource, String aCheckPath, String aCheckText,
            @Nullable String aDocsText, String aScenarioPath, String aCdtText,
            @Nullable String aAnonymousKey)
        throws IOException
    {
        requireScenarioPath(aScenarioPath);
        try (Ticket ticket = aAnonymousKey == null ? admit("inline:" + UUID.randomUUID(), false)
                : admit(clientRunner(aAnonymousKey), true))
        {
            return execute(
                    prepare(aSource, aCheckPath, aCheckText, aDocsText, aScenarioPath, aCdtText),
                    ticket);
        }
    }

    // ---- prepare (under the caller's lock) --------------------------------------------------

    /**
     * An exported run: the job and the scratch tree it lives in, deleted by {@link #execute}.
     *
     * @param job
     *            what the worker reads
     * @param scratch
     *            {@code .runs/<uuid>}
     */
    public record PreparedRun(RunJob job, Path scratch)
    {
    }

    /**
     * Export the suite directory and the buffers into a fresh scratch tree — the only step that
     * reads the source, so the only one that needs the caller's workspace lock. On failure nothing
     * is left behind (REST review #10).
     *
     * @param aSource
     *            the view (the suite directory's sidecars and the dictionaries come from it)
     * @param aCheckPath
     *            the rule's check path (names the docs sidecar)
     * @param aCheckText
     *            the rule buffer
     * @param aDocsText
     *            the docs buffer, or {@code null} to read the sidecar from the view
     * @param aScenarioPath
     *            the scenario's repository path (checked against the allow-list by the caller)
     * @param aCdtText
     *            the scenario buffer
     */
    public PreparedRun prepare(CorpusSource aSource, String aCheckPath, String aCheckText,
            @Nullable String aDocsText, String aScenarioPath, String aCdtText)
        throws IOException
    {
        requireScenarioPath(aScenarioPath);
        String docs = aDocsText;
        if (docs == null)
        {
            String docsPath = docsPathOf(aCheckPath);
            docs = docsPath == null ? null : CorpusText.read(aSource, docsPath).orElse(null);
        }
        JsonNode check = RuleAnalyser.readCheck(aCheckText);
        List<RunJob.StandardRefJson> refs = new ArrayList<>();
        if (check != null)
        {
            for (StandardRef r : standards.forCheck(aSource, check))
            {
                refs.add(new RunJob.StandardRefJson(r.id(), r.role().wireName()));
            }
        }
        // #reported-absent: the reporting rules of the packages the check names, from the branch's
        // other rules — the worker judges them under the scenario's use case as the corpus factory
        // does (PackageCoverage)
        Map<String, List<String>> packageReporters = aCdtText.contains(PackageCoverage.DIRECTIVE)
                ? PackageCoverage.derive(aSource, standards, aCheckPath, check)
                : Map.of();
        Path scratch = Files.createDirectories(runsRoot.resolve(UUID.randomUUID().toString()));
        try
        {
            return new PreparedRun(export(aSource, scratch, aCheckText, docs, refs, aScenarioPath,
                    aCdtText, PackageCoverage.familyOf(aCheckPath), packageReporters), scratch);
        }
        catch (IOException | RuntimeException e)
        {
            deleteTree(scratch);
            throw e;
        }
    }


    private RunJob export(CorpusSource aSource, Path aScratch, String aCheckText,
            @Nullable String aDocs, List<RunJob.StandardRefJson> aRefs, String aScenarioPath,
            String aCdtText, @Nullable String aFamily, Map<String, List<String>> aPackageReporters)
        throws IOException
    {
        String suiteDir = aScenarioPath.substring(0, aScenarioPath.lastIndexOf('/'));
        Path suite = Files.createDirectories(aScratch.resolve(suiteDir));
        for (CorpusSource.TreeEntry e : aSource.list(suiteDir))
        {
            if (e.directory())
            {
                continue;
            }
            String path = suiteDir + "/" + e.name();
            if (path.equals(aScenarioPath) || e.name().endsWith(CorpusLayout.CDT))
            {
                continue; // the sidecars travel; the other scenarios are not this run's
            }
            Optional<byte[]> bytes = aSource.read(path);
            if (bytes.isPresent())
            {
                Files.write(suite.resolve(e.name()), bytes.get());
            }
        }
        Path scenarioFile = aScratch.resolve(aScenarioPath);
        Files.writeString(scenarioFile, aCdtText, StandardCharsets.UTF_8);
        String dictionaries = null;
        if (aCdtText.contains("#dictionaries"))
        {
            Path dir = aScratch.resolve(CorpusText.DICTIONARIES_DIR);
            int copied = 0;
            for (CorpusSource.TreeEntry e : aSource.list(CorpusText.DICTIONARIES_DIR))
            {
                Optional<byte[]> bytes = e.directory() ? Optional.empty()
                        : aSource.read(CorpusText.DICTIONARIES_DIR + "/" + e.name());
                if (bytes.isPresent())
                {
                    Files.createDirectories(dir);
                    Files.write(dir.resolve(e.name()), bytes.get());
                    copied++;
                }
            }
            dictionaries = copied == 0 ? null : dir.toString();
        }
        // J-a fold 3 (corpus parity): the branch's packaging travels as the file itself, at its
        // module-relative path, so the worker answers the harness's companion products for ANY
        // (standard, version) through the corpus's own reader — the fold-2 map answered only the
        // pairs the check lists, where AbstractRuleTestSuitesFactory.companions() answers all
        String packaging = CorpusText.readOrEmpty(aSource, CorpusText.PACKAGE_STANDARDS);
        if (!packaging.isBlank())
        {
            Path file = aScratch.resolve(CorpusText.PACKAGE_STANDARDS);
            Files.createDirectories(file.getParent());
            Files.writeString(file, packaging, StandardCharsets.UTF_8);
        }
        return new RunJob(aCheckText, aDocs, aRefs, aCdtText, scenarioFile.toString(),
                aScratch.resolve(CorpusLayout.SCENARIOS).toString(), dictionaries,
                store.path().map(Path::toString).orElse(null), engineVersion, aFamily,
                aPackageReporters, aScratch.toString());
    }


    static @Nullable String docsPathOf(String aCheckPath)
    {
        return RuleAnalyser.docsPathOf(aCheckPath);
    }

    // ---- execute (no lock) --------------------------------------------------------------------


    /**
     * A worker slot of the ticket's pool, the worker, then the scratch tree deleted — the caller
     * holds no workspace lock here.
     *
     * @throws EditorException
     *             {@code 503 RUN_BUSY} when the pool and its queue are full
     */
    public RunReport execute(PreparedRun aRun, Ticket aTicket) throws IOException
    {
        Pool p = aTicket.anonymous() ? anonymousPool : pool;
        try
        {
            return p.withSlot(() -> spawn(aRun.job(), p.timeout));
        }
        finally
        {
            deleteTree(aRun.scratch());
        }
    }

    // ---- package export (PLAN-feature-rule-editor-packaging PK-C3) -----------------------------

    /**
     * An exported package export: the job and the scratch tree it lives in, deleted by
     * {@link #export(PreparedExport, Slot, ExportSink)}.
     *
     * @param job
     *            what the worker reads
     * @param scratch
     *            {@code .runs/<uuid>}
     */
    public record PreparedExport(ExportJob job, Path scratch)
    {
    }


    /** What the caller does with a finished export while its zip still exists. */
    @FunctionalInterface
    public interface ExportSink<T>
    {

        /**
         * Answers the export.
         *
         * @param aReport
         *            the worker's report (aborted, invalid or valid)
         * @param aZip
         *            the zip, present exactly when the report is {@link ExportReport#valid()};
         *            deleted after this returns
         * @return what the caller answers
         * @throws IOException
         *             when the zip cannot be read or answered
         */
        T accept(ExportReport aReport, @Nullable Path aZip) throws IOException;
    }

    /** The trees of the view an export reads: everything the corpus generator reads of a rule. */
    static final List<String> EXPORT_TREES = List.of(CorpusLayout.CHECKS, CorpusLayout.DOCS);

    /** The single files of the view an export reads, when present. */
    static final List<String> EXPORT_FILES = List.of(CorpusText.PACKAGE_STANDARDS,
            ExportExecutor.LICENSE, RuleIdMapPackaging.REGISTER_FILE,
            RuleIdMapPackaging.BASELINE_FILE);

    /** The exported tree's directory in the scratch. */
    static final String EXPORT_INPUT = "input";

    /** The worker's output directory in the scratch. */
    static final String EXPORT_OUTPUT = "output";

    /**
     * Export the view's packaging inputs into a fresh scratch tree — every {@code .yaml} of the
     * selected packages' family directories under {@code rules-src/checks} and
     * {@code rules-src/docs} (lane-2 review M1: never the whole corpus for one package), the files
     * of the other directories that can reach a selected package (below), the package standards,
     * the licence and the two id-map registers, as the source serves them. The caller passes an
     * immutable source (the view's HEAD snapshot with its uncommitted corpus files laid over it,
     * {@code CorpusAnalysisIndex.Request#source}), so this needs no workspace lock. On failure
     * nothing is left behind.
     *
     * <p>
     * A package's members are found by the family of their {@code Core.Id} (a docs sidecar's:
     * {@code Core}; {@link RuleFamily#of}), and no save-time or corpus guard holds a rule's
     * directory or file name equal to it (confirmation look on the Q43 lane-2 fold, MEDIUM). So a
     * file of an unselected directory is copied too when its NAME is of a selected family, when the
     * view's index knows it under an id of a selected family ({@code someIdFamilies}: the indexed
     * files' paths → the family of the id each names, {@code ""} when it names none), and when the
     * index does not know it (a nested file, a second file of one name, a docs file without its
     * check) rather than guessing; without an index ({@code null}) every family directory is copied
     * whole. The worker refuses every copied file filed under another family than its id's
     * ({@code FAMILY_DIRECTORY}) or named otherwise ({@code RULE_FILE_NAME}) — a selective copy
     * never silently drops a member. A {@code .yaml} directly under a tree (in no family directory)
     * is copied always.
     * </p>
     *
     * @param aSource
     *            the view, immutable
     * @param somePackages
     *            the selection
     * @param anIncludeDraft
     *            the DRAFT-inclusive shape instead of the release shape
     * @param someIdFamilies
     *            what the view's index knows of the trees' files, or {@code null} to copy every
     *            family directory
     * @return the exported job
     * @throws IOException
     *             when the view cannot be read or the scratch written
     */
    public PreparedExport prepareExport(CorpusSource aSource,
            List<ExportJob.PackageRef> somePackages, boolean anIncludeDraft,
            @Nullable Map<String, String> someIdFamilies)
        throws IOException
    {
        Path scratch = Files.createDirectories(runsRoot.resolve(UUID.randomUUID().toString()));
        try
        {
            Path input = Files.createDirectories(scratch.resolve(EXPORT_INPUT));
            Path output = Files.createDirectories(scratch.resolve(EXPORT_OUTPUT));
            Set<String> families = new HashSet<>();
            somePackages.forEach(p -> families.add(p.family()));
            for (String tree : EXPORT_TREES)
            {
                copyFamilies(aSource, tree, input, families, someIdFamilies);
            }
            for (String file : EXPORT_FILES)
            {
                Optional<byte[]> bytes = aSource.read(file);
                if (bytes.isPresent())
                {
                    Path target = input.resolve(file);
                    Files.createDirectories(target.getParent());
                    Files.write(target, bytes.get());
                }
            }
            return new PreparedExport(new ExportJob(input.toString(), somePackages, anIncludeDraft,
                    output.toString()), scratch);
        }
        catch (IOException | RuntimeException e)
        {
            deleteTree(scratch);
            throw e;
        }
    }


    /**
     * Copies one tree ({@code rules-src/checks} or {@code rules-src/docs}) for a selection: a
     * selected family's directory whole, of any other directory the files {@link #reaches} accepts,
     * and the {@code .yaml} files directly under the tree.
     */
    private static void copyFamilies(CorpusSource aSource, String aTree, Path aTarget,
            Set<String> someFamilies, @Nullable Map<String, String> someIdFamilies)
        throws IOException
    {
        for (CorpusSource.TreeEntry e : aSource.list(aTree))
        {
            String name = e.name();
            if (!plainName(name))
            {
                continue;
            }
            String path = aTree + "/" + name;
            if (!e.directory())
            {
                copyFile(aSource, path, aTarget);
            }
            else if (someFamilies.contains(name))
            {
                copyTree(aSource, path, aTarget, _ -> true);
            }
            else
            {
                copyTree(aSource, path, aTarget,
                        file -> reaches(file, someFamilies, someIdFamilies));
            }
        }
    }


    /**
     * Whether a {@code .yaml} file of an unselected family directory may reach a selected package,
     * so the export copies it: always without the view's index ({@code someIdFamilies} null); else
     * when its name is of a selected family, when the index knows it under an id of a selected
     * family, and when the index does not know it.
     *
     * @param aPath
     *            the file's repository-relative path
     */
    static boolean reaches(String aPath, Set<String> someFamilies,
            @Nullable Map<String, String> someIdFamilies)
    {
        if (someIdFamilies == null)
        {
            return true;
        }
        String name = aPath.substring(aPath.lastIndexOf('/') + 1);
        if (someFamilies.contains(
                RuleFamily.of(name.substring(0, name.length() - CorpusLayout.YAML.length()))))
        {
            return true;
        }
        String idFamily = someIdFamilies.get(aPath);
        return idFamily == null || someFamilies.contains(idFamily);
    }


    /**
     * Copies the {@code .yaml} files of a view's directory that {@code aWanted} accepts by
     * repository-relative path, recursively, under {@code aTarget} at those paths.
     */
    private static void copyTree(CorpusSource aSource, String aDirectory, Path aTarget,
            Predicate<String> aWanted)
        throws IOException
    {
        for (CorpusSource.TreeEntry e : aSource.list(aDirectory))
        {
            String name = e.name();
            if (!plainName(name))
            {
                continue;
            }
            String path = aDirectory + "/" + name;
            if (e.directory())
            {
                copyTree(aSource, path, aTarget, aWanted);
            }
            else if (name.endsWith(CorpusLayout.YAML) && aWanted.test(path))
            {
                copyFile(aSource, path, aTarget);
            }
        }
    }


    /**
     * Whether an entry name from the source is a plain file name: {@code .}, {@code ..}, a
     * separator or a hidden name is skipped — the corpus trees hold none, and the scratch must
     * never be left.
     */
    private static boolean plainName(String aName)
    {
        return !aName.isEmpty() && aName.charAt(0) != '.' && aName.indexOf('/') < 0
                && aName.indexOf('\\') < 0;
    }


    /** Copies one {@code .yaml} file of the view to its repository-relative path. */
    private static void copyFile(CorpusSource aSource, String aPath, Path aTarget)
        throws IOException
    {
        if (!aPath.endsWith(CorpusLayout.YAML))
        {
            return;
        }
        Optional<byte[]> bytes = aSource.read(aPath);
        if (bytes.isPresent())
        {
            Path target = aTarget.resolve(aPath);
            Files.createDirectories(target.getParent());
            Files.write(target, bytes.get());
        }
    }

    /**
     * A worker slot of a pool, taken by {@link #reserve} BEFORE an export's input is prepared
     * (lane-2 review M1: a full pool refuses before anything is copied, and nothing is copied for a
     * request that would then be refused); released by
     * {@link #export(PreparedExport, Slot, ExportSink)} as soon as the worker ended, else by
     * {@link #close()} (try-with-resources). Closing twice releases once.
     */
    public static final class Slot implements AutoCloseable
    {

        private final Pool slotPool;

        private final Duration slotTimeout;

        private final AtomicBoolean released = new AtomicBoolean();

        Slot(Pool aPool, Duration aTimeout)
        {
            slotPool = aPool;
            slotTimeout = aTimeout;
        }


        /** The export worker's timeout in this slot (see {@link RunService#reserve}). */
        Duration timeout()
        {
            return slotTimeout;
        }


        @Override
        public void close()
        {
            if (released.compareAndSet(false, true))
            {
                slotPool.release();
            }
        }
    }

    /**
     * Takes a worker slot of the ticket's pool for an export, before its input is prepared. The
     * wait for a slot is the pool's queue wait — kind 1, bounded by {@code editor.run.queue-wait},
     * expiring as {@code 503 RUN_BUSY} — and the caller holds no workspace lock while it waits.
     *
     * <p>
     * The reverse holds, by design (confirmation look on the Q43 lane-2 fold, LOW, accepted): the
     * slot is held while the caller then waits for the workspace lock (kind 1, bounded by
     * {@code editor.limits.workspace-lock-wait}, expiring as {@code 503 WORKSPACE_BUSY}), then
     * reads the view's index (seconds when it must be built) and copies the input — each bounded,
     * and nothing holds the workspace lock while it waits for a slot, so no deadlock; the cost is a
     * pool slot idle for that while. The order is what makes {@code RUN_BUSY} come before anything
     * is copied (lane-2 review M1).
     * </p>
     *
     * <p>
     * The slot's worker timeout is the pool's ({@code editor.run.timeout}) for a signed-in author,
     * and {@code editor.run.anonymous-export-timeout} for an anonymous client (owner 2026-12-04,
     * Q43 (a)): an export assembles whole families — a whole-corpus export measured 21–23 s — so
     * the anonymous run timeout does not bound it.
     * </p>
     *
     * @throws EditorException
     *             {@code 503 RUN_BUSY} when the pool and its queue are full, or no slot came free
     *             within the queue wait
     */
    public Slot reserve(Ticket aTicket)
    {
        Pool p = aTicket.anonymous() ? anonymousPool : pool;
        if (!p.acquire())
        {
            throw p.busy();
        }
        return new Slot(p, aTicket.anonymous() ? anonymousExportTimeout : p.timeout);
    }


    /**
     * The export worker in the reserved slot, the slot released, then {@code aSink} with the report
     * and the zip, then the scratch tree deleted — the caller holds no workspace lock here, and the
     * slot is released before the sink runs (answering a slow client holds no worker).
     */
    public <T> T export(PreparedExport anExport, Slot aSlot, ExportSink<T> aSink) throws IOException
    {
        try
        {
            ExportReport report;
            try (aSlot)
            {
                report = spawnExport(anExport, aSlot.timeout());
            }
            Path zip = Path.of(anExport.job().outputDir(), ExportJob.ZIP);
            return aSink.accept(report, report.valid() && Files.isRegularFile(zip) ? zip : null);
        }
        finally
        {
            deleteTree(anExport.scratch());
        }
    }


    /** The export worker, its stops mapped to an aborted report as a run's are. */
    ExportReport spawnExport(PreparedExport anExport, Duration aTimeout) throws IOException
    {
        Launched w = launch(Json.writeBytes(anExport.job()), List.of(RunWorker.EXPORT),
                anExport.scratch(), aTimeout);
        return switch (w.end())
        {
        case INTERRUPTED -> ExportReport.stopped(INTERRUPTED,
                "the export was interrupted before its worker finished (e.g. server shutdown)"
                        + " and the worker was killed",
                w.millis());
        case TIMEOUT -> ExportReport.stopped("TIMEOUT", "the export exceeded "
                + aTimeout.toSeconds() + " s and was killed — export fewer packages at once",
                w.millis());
        case TOO_LARGE -> ExportReport.stopped(TOO_LARGE, "the export's report exceeded "
                + config.getMaxReportBytes() / (1024 * 1024) + " MiB and the worker was killed",
                w.millis());
        case FAILED -> ExportReport.stopped(WORKER_FAILED, "the export worker ended with exit code "
                + w.exit() + heapNote(w.exit()) + " — the server log has its output", w.millis());
        case ANSWERED -> exportReport(w);
        };
    }


    private static ExportReport exportReport(Launched aWorker)
    {
        try (InputStream in = aWorker.stdout().stream())
        {
            return Json.read(in, ExportReport.class);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("export worker answered no report: {}", aWorker.stderr().text(), e);
            return ExportReport.stopped(WORKER_FAILED,
                    "the export worker answered no report — the server log has its output",
                    aWorker.millis());
        }
    }

    /** A unit of work in a worker slot. */
    @FunctionalInterface
    interface Work<T>
    {

        T call() throws IOException;
    }


    /**
     * A worker pool: a fair semaphore of {@code maxConcurrent} slots and a bounded queue in front
     * of it (REST review #10: the queue is entered by compare-and-set, never check-then-increment,
     * and an immediate acquire honours the fairness instead of barging past the queue).
     */
    static final class Pool
    {

        private final String name;

        private final Semaphore running;

        private final AtomicInteger queued = new AtomicInteger();

        private final int maxConcurrent;

        private final int maxQueued;

        private final Duration queueWait;

        final Duration timeout;

        Pool(String aName, int aMaxConcurrent, int aMaxQueued, Duration aQueueWait,
                Duration aTimeout)
        {
            name = aName;
            maxConcurrent = Math.max(1, aMaxConcurrent);
            maxQueued = Math.max(0, aMaxQueued);
            running = new Semaphore(maxConcurrent, true);
            queueWait = aQueueWait;
            timeout = aTimeout;
        }


        <T> T withSlot(Work<T> aWork) throws IOException
        {
            if (!acquire())
            {
                throw busy();
            }
            try
            {
                return aWork.call();
            }
            finally
            {
                release();
            }
        }


        /** Gives back a slot taken with {@link #acquire()}. */
        void release()
        {
            running.release();
        }


        /**
         * A slot at once, else a place in the queue and a slot within {@code queueWait} (kind 1,
         * bounded; false on expiry, on a full queue and on an interrupt).
         */
        boolean acquire()
        {
            try
            {
                // tryAcquire(0, …) honours the fair ordering; tryAcquire() would barge
                if (running.tryAcquire(0, TimeUnit.MILLISECONDS))
                {
                    return true;
                }
                if (!enterQueue())
                {
                    return false;
                }
                try
                {
                    return running.tryAcquire(queueWait.toMillis(), TimeUnit.MILLISECONDS);
                }
                finally
                {
                    queued.decrementAndGet();
                }
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return false;
            }
        }


        /** A place in the queue, or false when it is full — never more than {@code maxQueued}. */
        boolean enterQueue()
        {
            while (true)
            {
                int q = queued.get();
                if (q >= maxQueued)
                {
                    return false;
                }
                if (queued.compareAndSet(q, q + 1))
                {
                    return true;
                }
            }
        }


        /** Leaves a place taken with {@link #enterQueue()} (tests). */
        void leaveQueue()
        {
            queued.decrementAndGet();
        }


        /** Takes every free slot at once and answers how many (tests: a full pool, no thread). */
        int takeAll()
        {
            return running.drainPermits();
        }


        /** Gives back slots taken with {@link #takeAll()} (tests). */
        void giveBack(int aSlots)
        {
            running.release(aSlots);
        }


        int queued()
        {
            return queued.get();
        }


        EditorException busy()
        {
            return new EditorException(HttpStatus.SERVICE_UNAVAILABLE, "RUN_BUSY",
                    "every " + name + " worker is busy and the queue is full (" + maxConcurrent
                            + " running, " + maxQueued + " queued) — try again shortly");
        }
    }

    /**
     * Start a worker for the job, feed it from its own thread, wait up to the timeout — counted
     * from the start, not from the end of the feeding (security review L5) — and kill it past that.
     */
    RunReport spawn(RunJob aJob, Duration aTimeout) throws IOException
    {
        Launched w = launch(Json.writeBytes(aJob), List.of(), Path.of(aJob.sidecarRoot()),
                aTimeout);
        return switch (w.end())
        {
        case INTERRUPTED -> RunReport
                .stopped("ABORTED", INTERRUPTED,
                        "the run was interrupted before its worker finished (e.g. server "
                                + "shutdown) and the worker was killed",
                        List.of(), w.millis(), "child");
        case TIMEOUT -> RunReport.stopped("ABORTED", "TIMEOUT",
                "the run exceeded " + aTimeout.toSeconds()
                        + " s and was killed — a catastrophic expression or an exhausting join?",
                List.of(), w.millis(), "child");
        case TOO_LARGE -> RunReport.stopped("ABORTED", TOO_LARGE,
                "the run's report exceeded " + config.getMaxReportBytes() / (1024 * 1024)
                        + " MiB and the worker was killed — too many findings for the "
                        + "editor; narrow the scenario",
                List.of(), w.millis(), "child");
        case FAILED -> RunReport.stopped(
                "ABORTED", WORKER_FAILED, "the run worker ended with exit code " + w.exit()
                        + heapNote(w.exit()) + " — the server log has its output",
                List.of(), w.millis(), "child");
        case ANSWERED -> report(w);
        };
    }


    private RunReport report(Launched aWorker)
    {
        try (InputStream in = aWorker.stdout().stream())
        {
            return Json.read(in, RunReport.class).withTiming(aWorker.millis(), "child");
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("run worker answered no report: {}", aWorker.stderr().text(), e);
            return RunReport.stopped("ABORTED", WORKER_FAILED,
                    "the run worker answered no report — the server log has its output", List.of(),
                    aWorker.millis(), "child");
        }
    }


    /** The out-of-memory note of a worker's exit code 3 ({@code -XX:+ExitOnOutOfMemoryError}). */
    private String heapNote(int anExit)
    {
        return anExit == 3
                ? " (out of memory: the heap cap " + config.getMaxHeap() + " was exhausted)"
                : "";
    }

    /** How a worker ended. */
    enum End
    {
        /** It exited 0 with something on stdout. */
        ANSWERED,
        /** The caller was interrupted while it ran; it was killed. */
        INTERRUPTED,
        /** It ran past the timeout; it was killed. */
        TIMEOUT,
        /** It answered more than {@code max-report-bytes}; it was killed. */
        TOO_LARGE,
        /** It exited non-zero, or 0 without an answer. */
        FAILED
    }


    /**
     * A finished worker.
     *
     * @param end
     *            how it ended
     * @param exit
     *            its exit code ({@link End#ANSWERED} / {@link End#FAILED})
     * @param stdout
     *            its answer
     * @param stderr
     *            the tail of its stderr
     * @param millis
     *            its wall-clock time
     */
    record Launched(End end, int exit, Collector stdout, Bounded stderr, long millis)
    {
    }

    /**
     * Starts a worker JVM ({@link RunWorker}, with {@code someArgs}) in {@code aDirectory}, feeds
     * it the job from its own thread and waits for it up to {@code aTimeout} — counted from the
     * start (security review L5), a bounded wait whose expiry kills the worker
     * ({@link End#TIMEOUT}); an interrupt kills it too ({@link End#INTERRUPTED}). Every later wait
     * (the kill, the pumps) is bounded as well.
     */
    Launched launch(byte[] aJob, List<String> someArgs, Path aDirectory, Duration aTimeout)
        throws IOException
    {
        long t0 = System.nanoTime();
        List<String> command = new ArrayList<>();
        command.add(javaCommand());
        command.add("-Xmx" + config.getMaxHeap());
        command.add("-XX:+ExitOnOutOfMemoryError");
        command.add("-XX:TieredStopAtLevel=1");
        command.add("-Djava.awt.headless=true");
        command.add("-Dfile.encoding=UTF-8");
        command.add("-Duser.home=" + System.getProperty("user.home"));
        command.add("-D" + RunWorker.WATCHDOG_PROPERTY + "="
                + aTimeout.plus(WATCHDOG_MARGIN).toMillis());
        command.add("-cp");
        command.add(classpath());
        command.add(RunWorker.class.getName());
        command.addAll(someArgs);
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(aDirectory.toFile());
        Map<String, String> env = pb.environment();
        Map<String, String> kept = workerEnvironment(env);
        env.clear();
        env.putAll(kept);
        Process process = pb.start();
        Bounded stderr = new Bounded(config.getWorkerLogBytes());
        Thread errPump = pump(process.getErrorStream(), stderr);
        Collector stdout = new Collector(config.getMaxReportBytes(), process::destroyForcibly);
        Thread outPump = pump(process.getInputStream(), stdout);
        Thread feeder = feed(process, aJob);
        boolean finished;
        boolean interrupted = false;
        try
        {
            // bounded: the worker timeout (editor.run.timeout / anonymous-timeout /
            // anonymous-export-timeout); its expiry kills
            finished = process.waitFor(aTimeout.toMillis(), TimeUnit.MILLISECONDS);
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            finished = false;
            interrupted = true;
        }
        if (!finished)
        {
            process.destroyForcibly();
            try
            {
                process.waitFor(10, TimeUnit.SECONDS);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
            join(feeder);
            join(outPump);
            join(errPump);
            if (interrupted)
            {
                LOG.warn("run worker killed: the run was interrupted (pid {})", process.pid());
                return new Launched(End.INTERRUPTED, -1, stdout, stderr, millis(t0));
            }
            LOG.warn("run worker killed after {} (pid {})", aTimeout, process.pid());
            return new Launched(End.TIMEOUT, -1, stdout, stderr, millis(t0));
        }
        join(feeder);
        join(outPump);
        join(errPump);
        if (stdout.overflowed())
        {
            LOG.warn("run worker answered more than {} bytes and was killed (pid {})",
                    config.getMaxReportBytes(), process.pid());
            return new Launched(End.TOO_LARGE, -1, stdout, stderr, millis(t0));
        }
        int exit = process.exitValue();
        if (exit != 0 || stdout.size() == 0)
        {
            LOG.warn("run worker exit {}: {}", exit, stderr.text());
            return new Launched(End.FAILED, exit, stdout, stderr, millis(t0));
        }
        return new Launched(End.ANSWERED, exit, stdout, stderr, millis(t0));
    }


    /** The parent's environment reduced to {@link #WORKER_ENVIRONMENT} (case-insensitive). */
    static Map<String, String> workerEnvironment(Map<String, String> aParent)
    {
        Map<String, String> out = new LinkedHashMap<>();
        aParent.forEach((k, v) ->
        {
            if (WORKER_ENVIRONMENT.contains(k.toUpperCase(Locale.ROOT)))
            {
                out.put(k, v);
            }
        });
        return out;
    }


    /** Writes the job to the worker's stdin on a thread of its own, then closes it. */
    private static Thread feed(Process aProcess, byte[] aJob)
    {
        Thread t = new Thread(() ->
        {
            try (OutputStream in = aProcess.getOutputStream())
            {
                in.write(aJob);
            }
            catch (IOException e)
            {
                // the worker died or was killed before reading: its exit code tells
                LOG.debug("worker stdin closed early", e);
            }
        }, "run-worker-stdin");
        t.setDaemon(true);
        t.start();
        return t;
    }


    String javaCommand()
    {
        String configured = config.getJavaCommand();
        if (configured != null && !configured.isBlank())
        {
            return configured;
        }
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }


    /**
     * The worker's class path: configured, else under the bootstrap launcher the bundle's
     * {@code lib/*} ({@code bootstrap.dir} is the launcher's own property), else this JVM's.
     */
    String classpath()
    {
        String configured = config.getClasspath();
        if (configured != null && !configured.isBlank())
        {
            return configured;
        }
        String bootstrapDir = System.getProperty("bootstrap.dir");
        if (bootstrapDir != null && !bootstrapDir.isBlank())
        {
            return Path.of(bootstrapDir, "lib", "*").toString();
        }
        return System.getProperty("java.class.path");
    }


    private static Thread pump(InputStream aIn, Sink aSink)
    {
        Thread t = new Thread(() ->
        {
            try (InputStream in = aIn)
            {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0)
                {
                    aSink.accept(buf, n);
                }
            }
            catch (IOException e)
            {
                LOG.debug("worker stream closed", e);
            }
        }, "run-worker-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }


    private static void join(Thread aThread)
    {
        try
        {
            aThread.join(5_000);
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    interface Sink
    {

        void accept(byte[] aBuffer, int aLength);
    }


    /**
     * Collects the worker's report up to a cap (security review M5): past it, the bytes are
     * dropped, the overflow is flagged and the worker is killed at once (it would only keep the CPU
     * busy). The report is parsed straight from the buffer — no String copy.
     */
    static final class Collector implements Sink
    {

        private final int limit;

        private final Runnable onOverflow;

        private byte[] bytes = new byte[8192];

        private int count;

        private boolean overflow;

        Collector(int aLimit, Runnable aOnOverflow)
        {
            limit = Math.max(1024, aLimit);
            onOverflow = aOnOverflow;
        }


        @Override
        public void accept(byte[] aBuffer, int aLength)
        {
            boolean kill = false;
            synchronized (this)
            {
                if (overflow)
                {
                    return;
                }
                if ((long) count + aLength > limit)
                {
                    overflow = true;
                    bytes = new byte[0];
                    count = 0;
                    kill = true;
                }
                else
                {
                    if (count + aLength > bytes.length)
                    {
                        bytes = Arrays.copyOf(bytes, (int) Math.min(limit,
                                Math.max(2L * bytes.length, count + aLength)));
                    }
                    System.arraycopy(aBuffer, 0, bytes, count, aLength);
                    count += aLength;
                }
            }
            if (kill)
            {
                onOverflow.run();
            }
        }


        synchronized boolean overflowed()
        {
            return overflow;
        }


        synchronized int size()
        {
            return count;
        }


        synchronized InputStream stream()
        {
            return new ByteArrayInputStream(bytes, 0, count);
        }
    }


    /** Keeps the last {@code limit} bytes. */
    static final class Bounded implements Sink
    {

        private final int limit;

        private byte[] tail = new byte[0];

        Bounded(int aLimit)
        {
            limit = Math.max(256, aLimit);
        }


        @Override
        public synchronized void accept(byte[] aBuffer, int aLength)
        {
            byte[] joined = new byte[tail.length + aLength];
            System.arraycopy(tail, 0, joined, 0, tail.length);
            System.arraycopy(aBuffer, 0, joined, tail.length, aLength);
            if (joined.length > limit)
            {
                byte[] cut = new byte[limit];
                System.arraycopy(joined, joined.length - limit, cut, 0, limit);
                joined = cut;
            }
            tail = joined;
        }


        synchronized String text()
        {
            return new String(tail, StandardCharsets.UTF_8);
        }
    }

    static void deleteTree(Path aRoot)
    {
        if (!Files.exists(aRoot))
        {
            return;
        }
        try (Stream<Path> walk = Files.walk(aRoot))
        {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList())
            {
                Files.deleteIfExists(p);
            }
        }
        catch (IOException e)
        {
            LOG.warn("run scratch {} not fully deleted: {}", aRoot.getFileName(), e.getMessage());
        }
    }


    private static long millis(long aStartNanos)
    {
        return (System.nanoTime() - aStartNanos) / 1_000_000;
    }
}
