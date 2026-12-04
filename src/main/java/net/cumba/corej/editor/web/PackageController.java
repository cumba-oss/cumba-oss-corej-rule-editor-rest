package net.cumba.corej.editor.web;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;
import net.cumba.corej.authoring.AuthoredRuleAssembler;
import net.cumba.corej.authoring.AuthoredRuleAssembler.StandardVersion;
import net.cumba.corej.authoring.PackageAssembler;
import net.cumba.corej.authoring.PackageAssembler.Triple;
import net.cumba.corej.authoring.PackageStandardsMap;
import net.cumba.corej.authoring.RuleFamily;
import net.cumba.corej.core.model.StandardRef;
import net.cumba.corej.editor.corpus.CorpusAnalysisIndex;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.engine.PackageStandards;
import net.cumba.corej.editor.engine.PackageStandardsFile;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.git.CorpusSource;
import net.cumba.corej.editor.git.Workspace;
import net.cumba.corej.editor.run.ExportJob;
import net.cumba.corej.editor.run.ExportReport;
import net.cumba.corej.editor.run.RunService;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.web.dto.Dtos;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Rule packaging in the editor (PLAN-feature-rule-editor-packaging design 3): the view's packages,
 * the structured write of {@code rules-src/package-standards.json}, and the export of selected
 * packages as the release ships them. A package is not a folder: it is a
 * {@code (family, standard, version)} triple the rules' {@code Standards} name (PK-Q1 (a)), found
 * and assembled by the authoring API the corpus generator runs, so the editor and the gate cannot
 * disagree (PK-Q2 (a)).
 *
 * <ul>
 * <li>{@code GET /api/packages} — a read ({@code READ_GETS}): anonymously readable while the
 * snapshot is served (PK-C7);</li>
 * <li>{@code PUT /api/packages/standards} — edit mode, the branch / HEAD / blob stamp of every
 * write (PK-C4);</li>
 * <li>{@code POST /api/packages/export} — every mode, read-only and anonymous included
 * ({@code READ_POSTS}; PK-Q5 (a)), through the run pool in a child worker (PK-C3): the view is read
 * under the workspace lock (its changed corpus files over the HEAD snapshot), the input is copied
 * from that and the worker runs without it.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/packages")
@Tag(name = "packages", description = "Rule packages: list, declare their standards, export")
public class PackageController
{

    private static final Logger LOG = LoggerFactory.getLogger(PackageController.class);

    /** The response header of a successful export: {@link Dtos.ExportSummary} as compact JSON. */
    public static final String EXPORT_REPORT_HEADER = "X-Export-Report";

    /** The media type of the export. */
    static final String ZIP = "application/zip";

    /** The most packages one export may select. */
    static final int MAX_SELECTION = 1000;

    /** The longest list the export header carries; the counts are exact. */
    static final int SUMMARY_LIST_MAX = 50;

    /** The problem code of an entry the standards form refuses. */
    static final String STANDARDS_ENTRY = "STANDARDS_ENTRY";

    /** The problem code of a create naming a family the view does not have (PK-Q7). */
    static final String UNKNOWN_FAMILY = "UNKNOWN_FAMILY";

    /** A package version the wizard creates: letters and digits, dot- or dash-separated. */
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9]+([.-][A-Za-z0-9]+)*");

    /** The header's JSON: ASCII only (a header value is ISO-8859-1). */
    private static final JsonMapper HEADER_JSON = JsonMapper.builder()
            .enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();

    private final Access access;

    private final CorpusAnalysisIndex index;

    private final PackageStandards standards;

    private final RunService runs;

    private final ClientAddress clients;

    /**
     * Creates the controller over the injected access gate, the per-view corpus index, the package
     * standards reader, the run pool and the client address resolver.
     */
    public PackageController(Access aAccess, CorpusAnalysisIndex aIndex,
            PackageStandards aStandards, RunService aRuns, ClientAddress aClients)
    {
        access = aAccess;
        index = aIndex;
        standards = aStandards;
        runs = aRuns;
        clients = aClients;
    }

    // ---- the listing ------------------------------------------------------------------------

    /**
     * What a read of the view hands out of the workspace lock: the coordinates, the prepared index
     * request, the HEAD snapshot, the standards file of the view and of HEAD, and the existing
     * family directories.
     */
    private record Looked(String branch, String head, CorpusAnalysisIndex.Request request,
            CorpusSource headSnapshot, @Nullable String standardsText,
            @Nullable String standardsBlob, @Nullable String headStandardsText,
            List<String> families)
    {
    }


    /** The view's packages: each package's members, the view's map, and HEAD's. */
    private record Listing(Map<Triple, SortedSet<String>> members,
            Map<Triple, SortedSet<String>> headMembers, PackageStandardsMap map,
            PackageStandardsMap headMap, @Nullable String mapProblem)
    {
    }

    /**
     * {@code GET /api/packages}: every package the view's rules name — the family crossed with each
     * {@code (Name, Version)} of a rule's {@code Standards}, parked rules left out, as the corpus
     * generator discovers them — with its rule count, its declared standards and whether it differs
     * from HEAD; the families a package can be created in; and the entries of
     * {@code package-standards.json} with its blob, for the standards form.
     *
     * @throws EditorException
     *             401 without a session while no anonymous snapshot is served; and as
     *             {@link Access#read}
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping
    @Operation(summary = "The view's rule packages: rule counts, declared standards, uncommitted"
            + " marker; the families and the package-standards.json entries the wizard edits")
    public Dtos.Packages packages(@AuthenticationPrincipal @Nullable SessionUser aUser,
            HttpServletRequest aRequest)
        throws IOException
    {
        Looked looked = access.read(aUser, aRequest, PackageController::look);
        Listing listing = listing(looked);
        List<Dtos.PackageInfo> infos = new ArrayList<>();
        for (Triple t : sorted(listing.members().keySet()))
        {
            infos.add(info(t, listing));
        }
        Map<String, Dtos.StandardsEntry> entries = new LinkedHashMap<>();
        String problem = listing.mapProblem();
        String standardsText = looked.standardsText();
        if (standardsText != null && problem == null)
        {
            try
            {
                PackageStandardsFile.entries(standardsText).forEach((name, e) -> entries.put(name,
                        new Dtos.StandardsEntry(e.primary(), e.companionByVersion(), e.note())));
            }
            catch (IOException e)
            {
                problem = e.getMessage();
            }
        }
        return new Dtos.Packages(looked.branch(), looked.head(), looked.families(), infos,
                looked.standardsBlob(), entries, problem);
    }


    /** The locked half of a listing: what the view holds, nothing assembled. */
    private static Looked look(Access.View aView) throws IOException
    {
        List<String> present = new ArrayList<>();
        for (CorpusSource.TreeEntry e : aView.source().list(CorpusLayout.CHECKS))
        {
            if (e.directory())
            {
                present.add(e.name());
            }
        }
        List<String> families = new ArrayList<>();
        for (String f : rosters())
        {
            if (present.contains(f))
            {
                families.add(f);
            }
        }
        byte[] file = aView.source().read(PackageStandardsFile.PATH).orElse(null);
        byte[] headFile = aView.headSnapshot().read(PackageStandardsFile.PATH).orElse(null);
        return new Looked(aView.branch(), aView.head(), CorpusAnalysisIndex.prepare(aView),
                aView.headSnapshot(), file == null ? null : text(file),
                file == null ? null : Workspace.blobId(file),
                headFile == null ? null : text(headFile), families);
    }


    /** The view's packages, built outside the lock from the (cached) per-view index. */
    private Listing listing(Looked aLooked) throws IOException
    {
        CorpusAnalysisIndex.Request request = aLooked.request();
        Map<Triple, SortedSet<String>> members = members(index.of(request));
        Map<Triple, SortedSet<String>> headMembers = request.changeHashes().isEmpty() ? members
                : members(index.of(new CorpusAnalysisIndex.Request(aLooked.head(), aLooked.head(),
                        Map.of(), aLooked.headSnapshot())));
        String problem = null;
        PackageStandardsMap map;
        try
        {
            map = standards.of(Objects.requireNonNullElse(aLooked.standardsText(), ""));
        }
        catch (IOException e)
        {
            problem = e.getMessage();
            map = PackageStandardsMap.empty();
        }
        PackageStandardsMap headMap;
        try
        {
            headMap = standards.of(Objects.requireNonNullElse(aLooked.headStandardsText(), ""));
        }
        catch (IOException e)
        {
            headMap = PackageStandardsMap.empty();
        }
        return new Listing(members, headMembers, map, headMap, problem);
    }


    /**
     * Every package the index's rules name → its members: the family of the rule's {@code Core.Id}
     * ({@link RuleFamily#of}) crossed with each complete {@code (Name, Version)} of its
     * {@code Standards} ({@link AuthoredRuleAssembler#standardsOf}), parked rules left out — the
     * discovery of {@link PackageAssembler}, counted.
     */
    static Map<Triple, SortedSet<String>> members(CorpusAnalysisIndex.Index anIndex)
    {
        Map<Triple, SortedSet<String>> out = new HashMap<>();
        for (CorpusAnalysisIndex.RuleSummary rule : anIndex.rules().values())
        {
            JsonNode check = rule.check();
            if (check == null || AuthoredRuleAssembler.isParked(check))
            {
                continue;
            }
            String id;
            try
            {
                id = PackageAssembler.checkKey(check);
            }
            catch (IllegalArgumentException e)
            {
                continue;
            }
            String family = RuleFamily.of(id);
            for (StandardVersion sv : AuthoredRuleAssembler.standardsOf(check))
            {
                out.computeIfAbsent(new Triple(family, sv.name(), sv.version()),
                        _ -> new TreeSet<>()).add(id);
            }
        }
        return out;
    }


    private static Dtos.PackageInfo info(Triple aPackage, Listing aListing)
    {
        SortedSet<String> rules = aListing.members().getOrDefault(aPackage, new TreeSet<>());
        List<StandardRef> declared = aListing.map().forPackage(aPackage.standard(),
                aPackage.version());
        boolean uncommitted = !rules.equals(aListing.headMembers().get(aPackage)) || !declared
                .equals(aListing.headMap().forPackage(aPackage.standard(), aPackage.version()));
        return new Dtos.PackageInfo(aPackage.family(), aPackage.standard(), aPackage.version(),
                aPackage.fileName(), rules.size(), declared(declared),
                RuleFamily.RELEASED.contains(aPackage.family()), uncommitted);
    }


    private static List<Dtos.DeclaredStandard> declared(List<StandardRef> someRefs)
    {
        return someRefs.stream().map(r -> new Dtos.DeclaredStandard(r.id(), r.role().wireName()))
                .toList();
    }


    private static List<Triple> sorted(java.util.Collection<Triple> someTriples)
    {
        List<Triple> out = new ArrayList<>(someTriples);
        out.sort(Comparator.comparing(Triple::fileName).thenComparing(Triple::standard)
                .thenComparing(Triple::version));
        return out;
    }


    private static List<String> rosters()
    {
        List<String> out = new ArrayList<>(RuleFamily.RELEASED);
        out.addAll(RuleFamily.UNRELEASED);
        return out;
    }


    private static String text(byte[] aBytes)
    {
        return new String(aBytes, StandardCharsets.UTF_8);
    }

    // ---- the standards write ----------------------------------------------------------------

    /** What the write answers out of the workspace lock. */
    private record Written(String text, String blob, String branch, String head, boolean changed)
    {
    }

    /**
     * {@code PUT /api/packages/standards}: sets one standard's entry of
     * {@code rules-src/package-standards.json} — {@code primary} and {@code companionByVersion};
     * the entry's {@code _note}, the file's {@code _about}, every other key and the key order are
     * kept, a new standard is appended — in the file's own house format, so a no-op leaves the
     * file's bytes and an edit changes only the entry's lines. With {@code create}, the New package
     * wizard's first step: the family must exist and the package must not ({@code 409
     * PACKAGE_EXISTS}). Answers the new blob and the view's packages the entry declares standards
     * for. The only way the file is written: the generic save refuses its path.
     *
     * @throws EditorException
     *             401 without a session; 403 {@code READ_ONLY}; 400 {@code BAD_REQUEST} when
     *             {@code branch}, {@code head}, {@code standard} or {@code primary} is missing; 400
     *             {@code PACKAGE_INVALID} for an entry the packaging cannot load, or a create in a
     *             family the view does not have; 409 {@code PACKAGE_EXISTS}; 409 {@code STALE} when
     *             branch, HEAD or blob moved on; 409 {@code DEFAULT_BRANCH}; 409 {@code TAG_VIEW};
     *             503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the file cannot be read or written
     */
    @PutMapping("/standards")
    @Operation(summary = "Set one standard's entry of rules-src/package-standards.json (primary,"
            + " companionByVersion) in the file's own format; with create, the New package"
            + " wizard's step (409 PACKAGE_EXISTS)")
    public Dtos.StandardsWritten writeStandards(
            @AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestBody Dtos.WriteStandards aBody, HttpServletRequest aRequest)
        throws IOException
    {
        // the filter answers an anonymous call 401 first; never a 500 from a null principal
        if (aUser == null)
        {
            throw Errors.unauthenticated("no session");
        }
        aUser.requireEditMode();
        if (aBody.branch() == null || aBody.head() == null || aBody.standard() == null
                || aBody.primary() == null)
        {
            throw Errors.badRequest("branch, head, standard and primary are required");
        }
        String standard = aBody.standard();
        List<String> primary = List.copyOf(aBody.primary());
        Map<String, List<String>> companions = new LinkedHashMap<>();
        if (aBody.companionByVersion() != null)
        {
            aBody.companionByVersion()
                    .forEach((k, v) -> companions.put(k, v == null ? List.of() : List.copyOf(v)));
        }
        List<ExportReport.Problem> problems = new ArrayList<>();
        PackageStandardsFile.problems(standard, primary, companions).forEach(m -> problems.add(
                new ExportReport.Problem(STANDARDS_ENTRY, null, PackageStandardsFile.PATH, m)));
        Dtos.CreatePackage create = aBody.create();
        String createFamily = create == null ? null : create.family();
        String createVersion = create == null ? null : create.version();
        if (create != null && (createFamily == null || createVersion == null
                || !VERSION.matcher(createVersion).matches()))
        {
            problems.add(new ExportReport.Problem(STANDARDS_ENTRY, null, null,
                    "create names a family and a version (letters and digits, '.' or '-'"
                            + " between them)"));
        }
        if (!problems.isEmpty())
        {
            throw Errors.packageInvalid("the entry is refused: " + problems.get(0).message(),
                    problems, Map.of());
        }

        Looked looked = access.read(aUser, aRequest, PackageController::look);
        Listing listing = listing(looked);
        Triple created = null;
        if (createFamily != null && createVersion != null)
        {
            if (!looked.families().contains(createFamily))
            {
                throw Errors.packageInvalid(
                        "no family " + createFamily + " to create the"
                                + " package in: a new family is a corpus change by hand",
                        List.of(new ExportReport.Problem(UNKNOWN_FAMILY, null, null,
                                "the families are " + looked.families())),
                        Map.of());
            }
            created = new Triple(createFamily, standard, createVersion);
            // Checked outside the workspace lock, on the listing the index built (lane-2 review
            // L5): the index is too costly to build under the lock. Harmless: a create writes
            // only the standard's entry — the same bytes as the plain write of that entry — and
            // no package file; a package that came to exist meanwhile (a rule saved naming it,
            // by this user's own other tab: the workspace is theirs alone) loses only this
            // advisory 409, never data. HEAD and the file's blob are re-checked under the lock.
            String file = created.fileName();
            for (Triple t : listing.members().keySet())
            {
                if (t.fileName().equals(file))
                {
                    throw Errors.packageExists(file, t.family(), t.standard(), t.version());
                }
            }
        }

        Written written = access.change(aUser, aRequest, aBody.branch(), aBody.head(), (ws, c) ->
        {
            Optional<byte[]> current = ws.read(PackageStandardsFile.PATH);
            String currentBlob = current.map(Workspace::blobId).orElse(null);
            if (!Objects.equals(currentBlob, aBody.blob()))
            {
                throw Errors.stale("the file '" + PackageStandardsFile.PATH + "'",
                        ws.currentBranch(), ws.head().name());
            }
            PackageStandardsFile.Edited edited;
            try
            {
                edited = PackageStandardsFile.withEntry(
                        current.map(PackageController::text).orElse(null), standard, primary,
                        companions);
            }
            catch (IOException | RuntimeException e)
            {
                EditorException refused = Errors.packageInvalid(
                        "the edited file cannot be loaded: " + e.getMessage(),
                        List.of(new ExportReport.Problem(STANDARDS_ENTRY, null,
                                PackageStandardsFile.PATH, String.valueOf(e.getMessage()))),
                        Map.of());
                refused.initCause(e);
                throw refused;
            }
            String blob = currentBlob;
            if (edited.changed())
            {
                blob = ws.write(PackageStandardsFile.PATH,
                        edited.text().getBytes(StandardCharsets.UTF_8), currentBlob);
            }
            return new Written(edited.text(), Objects.requireNonNull(blob), ws.currentBranch(),
                    ws.head().name(), edited.changed());
        });

        PackageStandardsMap map = standards.of(written.text());
        Listing after = new Listing(listing.members(), listing.headMembers(), map,
                listing.headMap(), null);
        // the names only, leniently: the write is stored, and another entry the form cannot read
        // (hand-edited, loaded by the corpus's reader) must not turn it into a 500 whose retry is
        // 409 STALE (lane-2 review L2)
        List<String> keys = PackageStandardsFile.names(written.text());
        List<Dtos.PackageInfo> affected = new ArrayList<>();
        if (created != null)
        {
            affected.add(info(created, after));
        }
        for (Triple t : sorted(listing.members().keySet()))
        {
            if (declares(standard, t.standard(), keys))
            {
                affected.add(info(t, after));
            }
        }
        return new Dtos.StandardsWritten(PackageStandardsFile.PATH, written.blob(),
                written.branch(), written.head(), written.changed(), affected);
    }


    /**
     * Whether the entry keyed {@code anEntry} declares the packages of {@code aPackageStandard}, as
     * {@link PackageStandardsMap#forPackage} looks an entry up: the entry keyed exactly so, else
     * the first whose key equals it ignoring case.
     */
    static boolean declares(String anEntry, String aPackageStandard, List<String> someKeys)
    {
        if (someKeys.contains(aPackageStandard))
        {
            return anEntry.equals(aPackageStandard);
        }
        return someKeys.stream().filter(k -> k.equalsIgnoreCase(aPackageStandard)).findFirst()
                .map(anEntry::equals).orElse(false);
    }

    // ---- the export -------------------------------------------------------------------------

    /**
     * What an export reads under the lock: the view's coordinates and its index request — the HEAD
     * snapshot with the uncommitted corpus files' bytes over it, immutable, so the index and the
     * copy read one and the same tree after the lock is released.
     */
    private record ExportView(String branch, String head, CorpusAnalysisIndex.Request request)
    {
    }

    /**
     * {@code POST /api/packages/export}: the selected packages as the release ships them — the
     * package files, {@code packages.json} naming exactly them, and the corpus's {@code LICENSE},
     * zipped — from the view (an editor's working tree with its uncommitted changes, else a commit;
     * the anonymous snapshot for an anonymous caller), DRAFT packages left out unless
     * {@code includeDraft}. No {@code corpus} provenance key and no {@code source/} bundle (PK-C8).
     * The worker validates as the corpus build does (PK-Q6): any refusal — including a package the
     * engine cannot load — answers {@code 400 PACKAGE_INVALID} with every {@code problem} and no
     * zip; a valid export answers the zip with its summary in the {@value #EXPORT_REPORT_HEADER}
     * header. One worker per user or anonymous client, through the run pool.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} without {@code packages}, with an entry lacking a field
     *             or with more than {@value #MAX_SELECTION}; 400 {@code PACKAGE_INVALID}; 401
     *             without a reader; 409 {@code RUN_IN_PROGRESS}; 429 {@code RATE_LIMITED} for an
     *             anonymous client; 503 {@code RUN_BUSY} beyond the queue; 503
     *             {@code EXPORT_ABORTED} when the worker did not finish; 503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the export cannot read the corpus, write its scratch or answer the zip
     */
    @PostMapping("/export")
    @Operation(summary = "Export packages as the release ships them (a zip of the packages,"
            + " packages.json and LICENSE), validated as the corpus build validates; 400"
            + " PACKAGE_INVALID lists the problems", responses =
    {
            @ApiResponse(responseCode = "200",
                    description = "the zip; its summary in the X-Export-Report header",
                    headers = @Header(name = EXPORT_REPORT_HEADER,
                            description = "the export's summary as compact JSON (ASCII,"
                                    + " non-ASCII escaped) in the shape of ExportSummary",
                            schema = @Schema(implementation = Dtos.ExportSummary.class)),
                    content = @Content(mediaType = ZIP,
                            schema = @Schema(type = "string", format = "binary"))),
            @ApiResponse(responseCode = "400",
                    description = "PACKAGE_INVALID: the problems the corpus build would"
                            + " fail on, with the worker's report; BAD_REQUEST: a"
                            + " malformed selection (code and detail only)",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = Dtos.ExportRefusal.class)))
    })
    public void export(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestBody Dtos.PackageExport aBody, HttpServletRequest aRequest,
            HttpServletResponse aResponse)
        throws IOException
    {
        List<ExportJob.PackageRef> selection = selection(aBody);
        access.requireReader(aUser);
        boolean anonymous = aUser == null;
        String runner = aUser != null ? RunService.userRunner(aUser.id())
                : RunService.clientRunner(clients.key(aRequest));
        // The worker slot is taken BEFORE the input is copied (lane-2 review M1): a full pool is
        // 503 RUN_BUSY with nothing copied, and no workspace lock is held while queued. The
        // reverse is accepted (confirmation look on the lane-2 fold, LOW): the slot is held while
        // this request waits for the workspace lock (kind 1, bounded by
        // editor.limits.workspace-lock-wait, then 503 WORKSPACE_BUSY), reads the index and copies
        // — bounded, no deadlock (nothing waits for a slot holding the lock), a pool slot idle
        // meanwhile (RunService.reserve)
        try (RunService.Ticket ticket = runs.admit(runner, anonymous);
                RunService.Slot slot = runs.reserve(ticket))
        {
            ExportView view = access.read(aUser, aRequest,
                    v -> new ExportView(v.branch(), v.head(), CorpusAnalysisIndex.prepare(v)));
            // outside the lock: the index (cached per view; the listing built it) and the copy
            // read the same immutable tree
            RunService.PreparedExport prepared = runs.prepareExport(view.request().source(),
                    selection, aBody.includeDraft(), idFamilies(view.request()));
            runs.export(prepared, slot, (report, zip) ->
            {
                answer(report, zip, fileName(view.branch(), view.head()), aResponse);
                return report;
            });
        }
    }


    /**
     * What the view's index knows of the export's trees (confirmation look on the Q43 lane-2 fold,
     * MEDIUM): every indexed check and docs file's path → the family of the id it names
     * ({@code Core.Id}, a sidecar's {@code Core}; {@code ""} when it names none), so the copy picks
     * the files by their ids as the package assembly does, not by their names; {@code null} when
     * the index cannot be built — the copy then takes every family directory rather than guess.
     * Package-private for the test that a working index keeps an unrelated family out of the copy.
     */
    @Nullable
    Map<String, String> idFamilies(CorpusAnalysisIndex.Request aRequest)
    {
        CorpusAnalysisIndex.Index built;
        try
        {
            built = index.of(aRequest);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("export without the view's index, copying every family directory: {}",
                    e.toString());
            return null;
        }
        return idFamilies(built);
    }


    /** {@link #idFamilies(CorpusAnalysisIndex.Request)} of a built index. */
    static Map<String, String> idFamilies(CorpusAnalysisIndex.Index anIndex)
    {
        Map<String, String> out = new HashMap<>();
        for (CorpusAnalysisIndex.RuleSummary rule : anIndex.rules().values())
        {
            String id;
            try
            {
                id = rule.check() == null ? null : PackageAssembler.checkKey(rule.check());
            }
            catch (IllegalArgumentException e)
            {
                id = null;
            }
            out.put(rule.path(), id == null ? "" : RuleFamily.of(id));
            String docsPath = rule.docsPath();
            if (docsPath != null)
            {
                String docsId = rule.docsId();
                out.put(docsPath, docsId == null ? "" : RuleFamily.of(docsId));
            }
        }
        return out;
    }


    private static List<ExportJob.PackageRef> selection(Dtos.PackageExport aBody)
    {
        if (aBody.packages() == null)
        {
            throw Errors.badRequest("packages is required");
        }
        if (aBody.packages().size() > MAX_SELECTION)
        {
            throw Errors.badRequest("at most " + MAX_SELECTION + " packages per export");
        }
        List<ExportJob.PackageRef> out = new ArrayList<>();
        for (Dtos.PackageRef p : aBody.packages())
        {
            if (p == null || blank(p.family()) || blank(p.standard()) || blank(p.version()))
            {
                throw Errors.badRequest("every package names its family, standard and version");
            }
            out.add(new ExportJob.PackageRef(p.family(), p.standard(), p.version()));
        }
        return out;
    }


    private static boolean blank(@Nullable String aValue)
    {
        return aValue == null || aValue.isBlank();
    }


    /** The worker's verdict as the answer: an error, or the zip streamed with its summary. */
    static void answer(ExportReport aReport, @Nullable Path aZip, String aFileName,
            HttpServletResponse aResponse)
        throws IOException
    {
        if (ExportReport.ABORTED.equals(aReport.status()))
        {
            throw Errors.exportAborted(String.valueOf(aReport.code()),
                    String.valueOf(aReport.detail()));
        }
        if (aReport.problems().isEmpty() && aZip == null)
        {
            // nothing in the selection is wrong: the worker failed to leave what it reported
            throw Errors.exportAborted(RunService.WORKER_FAILED,
                    "the export worker reported a valid export but left no zip — the server log"
                            + " has its output");
        }
        if (!aReport.problems().isEmpty())
        {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("excluded", aReport.excluded());
            details.put("parked", aReport.parked());
            details.put("loadErrors", aReport.loadErrors());
            int n = aReport.problems().size();
            throw Errors
                    .packageInvalid(
                            "the export is refused: " + n + " problem" + (n == 1 ? "" : "s")
                                    + " the corpus build would fail on",
                            aReport.problems(), details);
        }
        aResponse.setStatus(HttpServletResponse.SC_OK);
        aResponse.setContentType(ZIP);
        aResponse.setContentLengthLong(Files.size(aZip));
        aResponse.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + aFileName + "\"");
        aResponse.setHeader(EXPORT_REPORT_HEADER, HEADER_JSON.writeValueAsString(summary(aReport)));
        // runs with the Ticket held (this runner's next export waits for it), the worker slot
        // already released. Each blocked write is bounded by the servlet container's socket write
        // timeout (server.tomcat.connection-timeout, unset here so Tomcat's 60 s; its NIO
        // connector uses it as the write timeout): a client that stops reading fails the write
        // with an IOException, which closes the Ticket. The whole transfer is not bounded — a
        // client that keeps reading slowly holds, for as long as it reads, only its own Ticket and
        // the scratch zip; no pool slot and no workspace lock
        try (OutputStream out = aResponse.getOutputStream())
        {
            Files.copy(aZip, out);
        }
    }


    /** {@code rules-<branch>-<short head>.zip}, the branch reduced to safe characters. */
    static String fileName(String aBranch, String aHead)
    {
        String branch = aBranch.replaceAll("[^A-Za-z0-9._-]", "-");
        String head = aHead.length() > 7 ? aHead.substring(0, 7) : aHead;
        return ("rules-" + branch + "-" + head + ".zip").toLowerCase(Locale.ROOT);
    }


    static Dtos.ExportSummary summary(ExportReport aReport)
    {
        int rules = aReport.packages().stream().mapToInt(ExportReport.Exported::ruleCount).sum();
        List<String> parked = new ArrayList<>(aReport.parked().keySet());
        List<String> loadErrors = new ArrayList<>(new TreeSet<>(
                aReport.loadErrors().stream().map(p -> String.valueOf(p.ruleId())).toList()));
        List<String> excluded = aReport.excluded();
        return new Dtos.ExportSummary(aReport.packages().size(), rules,
                excluded.subList(0, Math.min(SUMMARY_LIST_MAX, excluded.size())), excluded.size(),
                parked.subList(0, Math.min(SUMMARY_LIST_MAX, parked.size())), parked.size(),
                loadErrors.subList(0, Math.min(SUMMARY_LIST_MAX, loadErrors.size())),
                loadErrors.size());
    }
}
