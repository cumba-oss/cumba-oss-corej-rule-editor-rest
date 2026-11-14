package net.cumba.corej.editor.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.StoredCodelist;
import net.cumba.cdisc.metadata.store.StoredCtPackage;
import net.cumba.cdisc.metadata.store.StoredTerm;
import net.cumba.corej.authoring.CorpusIndex;
import net.cumba.corej.authoring.RuleFamily;
import net.cumba.corej.authoring.RuleInsight;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.corpus.CorpusAnalysisIndex;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.engine.CdtService;
import net.cumba.corej.editor.engine.CorpusText;
import net.cumba.corej.editor.engine.DirectiveCatalogue;
import net.cumba.corej.editor.engine.EngineStore;
import net.cumba.corej.editor.engine.FunctionCatalogue;
import net.cumba.corej.editor.engine.Json;
import net.cumba.corej.editor.engine.LruCache;
import net.cumba.corej.editor.engine.RuleAnalyser;
import net.cumba.corej.editor.engine.ScenarioCatalogue;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.git.PathPolicy;
import net.cumba.corej.editor.run.RunReport;
import net.cumba.corej.editor.run.RunService;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.web.dto.Dtos;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The engine behind the editor (PLAN-rule-editor phase 3): analysis of a buffer, the completion and
 * tooltip catalogues, the scenario list, related rules, the scenario grid's parse / splice /
 * expectations, and the run. Reads serve the session's working tree, else the anonymous snapshot
 * when it is on ({@link Access#read}); every buffer is size-capped ({@code 413 TOO_LARGE}, §5.8.5).
 * Nothing here writes to a workspace, and nothing slow holds its lock: a run exports under it and
 * runs outside it (security review M1), the corpus index is prepared under it and built outside it
 * (REST review #5), and the grid's text operations need no workspace at all (REST review #4).
 */
@RestController
@RequestMapping("/api")
@Tag(name = "engine", description = "Analysis, completion, scenarios, grid and runs")
public class EngineController
{

    static final String TOO_LARGE = "TOO_LARGE";

    static final int MAX_CT_TERMS = 500;

    /** The date a CT package id ends in ({@code sdtmct-2025-03-28}). */
    private static final Pattern PACKAGE_DATE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})$");

    /** Distinct {@code functions.md} texts whose catalogue is kept (REST review #11). */
    static final int MAX_FUNCTION_CATALOGUES = 8;

    private final Access access;

    private final RuleAnalyser analyser;

    private final CorpusAnalysisIndex index;

    private final EngineStore store;

    private final RunService runs;

    private final int maxBufferBytes;

    private final ClientAddress clients;

    /** Distinct {@code scenario-directives.md} texts whose catalogue is kept, as for functions. */
    static final int MAX_DIRECTIVE_CATALOGUES = MAX_FUNCTION_CATALOGUES;

    /** Catalogue by the SHA-1 of the branch's functions.md: bounded, so branches cannot grow it. */
    private final Map<String, List<FunctionCatalogue.FunctionInfo>> functionsByText = new LruCache<>(
            MAX_FUNCTION_CATALOGUES);

    /** Catalogue by the SHA-1 of the branch's scenario-directives.md, bounded the same way. */
    private final Map<String, List<DirectiveCatalogue.DirectiveInfo>> directivesByText = new LruCache<>(
            MAX_DIRECTIVE_CATALOGUES);

    /**
     * Creates the controller over the injected collaborators; the buffer size limit is
     * {@code editor.limits.max-buffer-bytes}.
     */
    public EngineController(Access aAccess, RuleAnalyser aAnalyser, CorpusAnalysisIndex aIndex,
            EngineStore aStore, RunService aRuns, EditorProperties aProperties,
            ClientAddress aClients)
    {
        access = aAccess;
        analyser = aAnalyser;
        index = aIndex;
        store = aStore;
        runs = aRuns;
        maxBufferBytes = aProperties.getLimits().getMaxBufferBytes();
        clients = aClients;
    }

    // ---- analysis -------------------------------------------------------------------------


    /**
     * {@code POST /api/analyse}: the analysis of a check buffer (diagnostics, derived fields, scope
     * universe, referenced variables) against the branch, with the branch and HEAD; {@code docs},
     * when given, stands in for the branch's docs sidecar. Executes nothing.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} when {@code path} or {@code content} is missing; 400
     *             {@code BAD_PATH} for a refused path; 413 {@code TOO_LARGE} for a buffer over
     *             {@code editor.limits.max-buffer-bytes}; 401 / 503 {@code WORKSPACE_BUSY} as for
     *             every read
     * @throws IOException
     *             when the corpus cannot be read
     */
    @PostMapping("/analyse")
    @Operation(summary = "Analyse a rule buffer: diagnostics, derived fields, scope universe,"
            + " referenced variables (in-process, no execution)")
    public Dtos.Analysed analyse(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestBody Dtos.Analyse aBody, HttpServletRequest aRequest)
        throws IOException
    {
        if (aBody.path() == null || aBody.content() == null)
        {
            throw Errors.badRequest("path and content are required");
        }
        String path = PathPolicy.check(aBody.path());
        requireSize(aBody.content(), "content");
        if (aBody.docs() != null)
        {
            requireSize(aBody.docs(), "docs");
        }
        return access.read(aUser, aRequest, v -> new Dtos.Analysed(v.branch(), v.head(),
                analyser.analyse(v.source(), path, aBody.content(), aBody.docs())));
    }


    /**
     * {@code GET /api/engine/functions}: the rule language's functions, their registry signatures
     * joined with the help text of the branch's {@code rule-guide/reference/functions.md} (an
     * absent file reads as no help text). Catalogues are cached per distinct file content.
     *
     * @throws EditorException
     *             401 without a session on an instance serving no anonymous reads; 503
     *             {@code WORKSPACE_BUSY} when the workspace lock did not come free in time
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping("/engine/functions")
    @Operation(summary = "The rule language's functions: registry signatures joined with the"
            + " branch's rule-guide/reference/functions.md help text")
    public Dtos.Functions functions(@AuthenticationPrincipal @Nullable SessionUser aUser,
            HttpServletRequest aRequest)
        throws IOException
    {
        return access.read(aUser, aRequest, v ->
        {
            String md = CorpusText.readOrEmpty(v.source(), CorpusText.FUNCTIONS_MD);
            return new Dtos.Functions(functions(md));
        });
    }


    List<FunctionCatalogue.FunctionInfo> functions(String aFunctionsMd)
    {
        String key = CorpusAnalysisIndex.sha1(aFunctionsMd.getBytes(StandardCharsets.UTF_8));
        synchronized (functionsByText)
        {
            return functionsByText.computeIfAbsent(key, k -> FunctionCatalogue.build(aFunctionsMd));
        }
    }


    /** How many function catalogues are kept right now (the bound's test). */
    int cachedFunctionCatalogues()
    {
        synchronized (functionsByText)
        {
            return functionsByText.size();
        }
    }


    /**
     * {@code GET /api/engine/cdt-directives}: the scenario directives, the engine's directive set
     * joined with the help text of the branch's {@code rule-guide/reference/scenario-directives.md}
     * (an absent file reads as no help text: the names still come back). Catalogues are cached per
     * distinct file content.
     *
     * @throws EditorException
     *             401 without a session on an instance serving no anonymous reads; 503
     *             {@code WORKSPACE_BUSY} when the workspace lock did not come free in time
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping("/engine/cdt-directives")
    @Operation(summary = "The .cdt scenario directives: the engine's directive set joined with the"
            + " branch's rule-guide/reference/scenario-directives.md help text")
    public Dtos.Directives cdtDirectives(@AuthenticationPrincipal @Nullable SessionUser aUser,
            HttpServletRequest aRequest)
        throws IOException
    {
        return access.read(aUser, aRequest, v ->
        {
            String md = CorpusText.readOrEmpty(v.source(), CorpusText.SCENARIO_DIRECTIVES_MD);
            return new Dtos.Directives(directives(md));
        });
    }


    List<DirectiveCatalogue.DirectiveInfo> directives(String aDirectivesMd)
    {
        String key = CorpusAnalysisIndex.sha1(aDirectivesMd.getBytes(StandardCharsets.UTF_8));
        synchronized (directivesByText)
        {
            return directivesByText.computeIfAbsent(key,
                    k -> DirectiveCatalogue.build(aDirectivesMd));
        }
    }


    /** How many directive catalogues are kept right now (the bound's test). */
    int cachedDirectiveCatalogues()
    {
        synchronized (directivesByText)
        {
            return directivesByText.size();
        }
    }


    /**
     * {@code GET /api/engine/schema}: the branch's authored rule schema as JSON, read from
     * {@code documentation/} else {@code schema/}.
     *
     * @throws EditorException
     *             404 {@code NO_SCHEMA} when the branch carries neither file; 422
     *             {@code SCHEMA_INVALID} when the file is not JSON; 401 / 503
     *             {@code WORKSPACE_BUSY} as for every read
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping("/engine/schema")
    @Operation(summary = "The branch's authored rule schema (rule-check.schema.json) for key and"
            + " enum completion and key tooltips; 404 NO_SCHEMA when the branch carries none,"
            + " 422 SCHEMA_INVALID when its file is not JSON")
    public Object schema(@AuthenticationPrincipal @Nullable SessionUser aUser,
            HttpServletRequest aRequest)
        throws IOException
    {
        return access.read(aUser, aRequest, v ->
        {
            Optional<String> text = CorpusText.read(v.source(), CorpusText.SCHEMA_DOCUMENTATION);
            if (text.isEmpty())
            {
                text = CorpusText.read(v.source(), CorpusText.SCHEMA_SCHEMA);
            }
            if (text.isEmpty())
            {
                throw new EditorException(HttpStatus.NOT_FOUND, "NO_SCHEMA",
                        "the branch carries no rule-check.schema.json");
            }
            try
            {
                return Json.parse(text.get());
            }
            catch (RuntimeException e)
            {
                // its own code (REST review #9): "absent" and "broken" are different situations
                EditorException notJson = new EditorException(HttpStatus.UNPROCESSABLE_CONTENT,
                        "SCHEMA_INVALID",
                        "the branch's rule-check.schema.json is not JSON: " + e.getMessage());
                notJson.initCause(e);
                throw notJson;
            }
        });
    }


    /**
     * {@code GET /api/engine/ct?codelist=&term=}: the codelists of the metadata store's CT whose
     * C-code or submission value equals the queried value (case-insensitive), searched newest
     * package first — by the date its id ends in, ties by id, undated ids last — until a package
     * brings the hits to three or more. This orders an author's tooltip; it binds no CT for any
     * check. With {@code term}, only the matching terms are listed; at most {@code MAX_CT_TERMS}
     * terms per codelist. Without a store, or for a blank queried value, the hits are empty.
     */
    @GetMapping("/engine/ct")
    @Operation(summary = "A codelist of the metadata store's CT, by C-code or submission value,"
            + " newest package first (tooltips); empty hits without a store")
    public Dtos.CodelistLookup codelist(@RequestParam("codelist") String aCodelist,
            @RequestParam(name = "term", required = false) @Nullable String aTerm)
    {
        return lookup(store.store().orElse(null), aCodelist, aTerm);
    }


    /** The lookup of {@link #codelist} over {@code aStore}; empty hits without one. */
    static Dtos.CodelistLookup lookup(@Nullable MetadataStore aStore, String aCodelist,
            @Nullable String aTerm)
    {
        String query = aCodelist.strip();
        List<Dtos.CodelistHit> hits = new ArrayList<>();
        if (aStore == null || query.isEmpty())
        {
            return new Dtos.CodelistLookup(query, hits);
        }
        for (String id : newestFirst(aStore.publishedCtPackages()))
        {
            Optional<StoredCtPackage> pkg = aStore.ctPackage(id);
            if (pkg.isEmpty())
            {
                continue;
            }
            for (StoredCodelist c : pkg.get().codelists())
            {
                if (query.equalsIgnoreCase(c.conceptId())
                        || query.equalsIgnoreCase(c.submissionValue()))
                {
                    hits.add(toHit(id, c, aTerm));
                }
            }
            if (hits.size() >= 3)
            {
                break;
            }
        }
        return new Dtos.CodelistLookup(query, hits);
    }


    /**
     * The package ids in the order the lookup searches them: by the {@code yyyy-mm-dd} date the id
     * ends in, newest first, whatever the standard prefix ({@code sdtmct-}, {@code sendct-},
     * {@code adamct-} …); ties by id; ids without such a date last, by id.
     */
    static List<String> newestFirst(Collection<String> aPackages)
    {
        List<String> packages = new ArrayList<>(aPackages);
        packages.sort(Comparator
                .comparing(EngineController::packageDate,
                        Comparator.nullsLast(Comparator.<String> reverseOrder()))
                .thenComparing(Comparator.naturalOrder()));
        return packages;
    }


    /** The {@code yyyy-mm-dd} a CT package id ends in, else null. */
    private static @Nullable String packageDate(String aPackageId)
    {
        Matcher m = PACKAGE_DATE.matcher(aPackageId);
        return m.find() ? m.group(1) : null;
    }


    static Dtos.CodelistHit toHit(String aPackage, StoredCodelist aCodelist, @Nullable String aTerm)
    {
        List<Dtos.CodelistTerm> terms = new ArrayList<>();
        for (StoredTerm t : aCodelist.terms())
        {
            if (aTerm != null && !aTerm.isBlank() && !aTerm.equalsIgnoreCase(t.submissionValue())
                    && !aTerm.equalsIgnoreCase(t.conceptId()))
            {
                continue;
            }
            if (terms.size() >= MAX_CT_TERMS)
            {
                break;
            }
            terms.add(new Dtos.CodelistTerm(t.conceptId(), t.submissionValue(), t.preferredTerm(),
                    t.definition()));
        }
        return new Dtos.CodelistHit(aPackage, aCodelist.conceptId(), aCodelist.submissionValue(),
                aCodelist.name(), aCodelist.preferredTerm(), aCodelist.definition(),
                aCodelist.extensible(), aCodelist.terms().size(), terms);
    }

    // ---- scenarios and related rules ----------------------------------------------------


    /**
     * {@code GET /api/scenarios?rule=}: the rule's scenario suite (each scenario's prelude facts
     * and the other files beside them) with the branch, HEAD, rule id and family.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} for a value that is no rule id; 401 / 503
     *             {@code WORKSPACE_BUSY} as for every read
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping("/scenarios")
    @Operation(summary = "The scenarios of a rule's suite directory with what their prelude"
            + " declares")
    public Dtos.Scenarios scenarios(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestParam("rule") String aRule, HttpServletRequest aRequest)
        throws IOException
    {
        String rule = requireRuleId(aRule);
        String family = RuleFamily.of(rule);
        return access.read(aUser, aRequest, v -> new Dtos.Scenarios(v.branch(), v.head(), rule,
                family, ScenarioCatalogue.suite(v.source(), family, rule)));
    }


    /**
     * {@code GET /api/related?rule=}: the rules related to {@code rule} through a shared authority
     * reference, the equivalence / relation registers and the minted parentage, each with its
     * family, check path and whether the branch holds it. The corpus index is prepared under the
     * workspace lock and built outside it.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} for a value that is no rule id; 401 / 503
     *             {@code WORKSPACE_BUSY} as for every read
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping("/related")
    @Operation(summary = "Rules related to one: a shared authority reference across families, the"
            + " repository's equivalence / relation classes and minted parentage where it carries"
            + " the registers (§5.5)")
    public Dtos.Related related(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestParam("rule") String aRule, HttpServletRequest aRequest)
        throws IOException
    {
        String rule = requireRuleId(aRule);
        // the index is prepared under the workspace lock and built outside it (REST review #5)
        Prepared prepared = access.read(aUser, aRequest,
                v -> new Prepared(v.branch(), v.head(), CorpusAnalysisIndex.prepare(v)));
        CorpusAnalysisIndex.Index idx = index.of(prepared.request());
        CorpusAnalysisIndex.RuleSummary summary = idx.rules().get(rule);
        List<CorpusIndex.ReferenceKey> references = summary == null || summary.check() == null
                ? idx.corpusIndex().referencesOf(rule)
                : CorpusIndex.referencesOf(summary.check());
        List<Dtos.RelatedRule> out = new ArrayList<>();
        for (RuleInsight.RelatedRule r : RuleInsight.related(rule, references, idx.corpusIndex()))
        {
            CorpusAnalysisIndex.RuleSummary other = idx.rules().get(r.coreId());
            String family = RuleFamily.of(r.coreId());
            out.add(new Dtos.RelatedRule(r.coreId(), r.relation(), r.via(),
                    other == null ? family : other.family(),
                    other == null ? CorpusLayout.checkPath(family, r.coreId()) : other.path(),
                    other != null));
        }
        return new Dtos.Related(prepared.branch(), prepared.head(), rule, out);
    }

    /** A view's coordinates and its prepared index request, carried out of the lock. */
    record Prepared(String branch, String head, CorpusAnalysisIndex.Request request)
    {
    }

    // ---- the scenario grid --------------------------------------------------------------

    /**
     * {@code POST /api/cdt/parse}: the scenario text's dataset blocks and prelude directives, or
     * the parser's message as {@code error} (still 200). Needs no workspace.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} when {@code content} is missing; 413 {@code TOO_LARGE}
     *             for a buffer over the limit; 401 without a session on an instance serving no
     *             anonymous reads
     */
    @PostMapping("/cdt/parse")
    @Operation(summary = "Parse a scenario text into its dataset blocks and prelude directives"
            + " (the engine's own parser; cells in its field encoding)")
    public CdtService.Parsed cdtParse(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestBody Dtos.CdtParse aBody, HttpServletRequest aRequest)
        throws IOException
    {
        requireContent(aBody.content());
        access.requireReader(aUser);
        return CdtService.parse(aBody.content());
    }


    /**
     * {@code POST /api/cdt/splice}: the scenario text with one dataset block rewritten from the
     * grid, addressed by {@code index} (else the first block of the dataset's name); all other text
     * unchanged. Needs no workspace.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} when {@code content} or {@code dataset} is missing; 400
     *             {@code CDT_UNREPRESENTABLE} when the block is not found or cannot be written so
     *             that the parser reads it back; 400 {@code CDT_HEADER_READ_ONLY} when the
     *             dataset's label, attrs or fence differ from the block's (the dataset line and
     *             fence are read-only); 413 {@code TOO_LARGE} for a buffer over the limit; 401
     *             without a session on an instance serving no anonymous reads
     */
    @PostMapping("/cdt/splice")
    @Operation(summary = "Rewrite one dataset block of a scenario text from the grid, addressed"
            + " by its index (else the first block of its name); everything else stays byte for"
            + " byte (400 CDT_UNREPRESENTABLE with the engine's message); the dataset line (label,"
            + " attrs, fence) is read-only — a differing one answers 400 CDT_HEADER_READ_ONLY")
    public Dtos.CdtText cdtSplice(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestBody Dtos.CdtSplice aBody)
    {
        requireContent(aBody.content());
        if (aBody.dataset() == null)
        {
            throw Errors.badRequest("dataset is required");
        }
        access.requireReader(aUser);
        return new Dtos.CdtText(CdtService.splice(aBody.content(), aBody.dataset(), aBody.index()));
    }


    /**
     * {@code POST /api/cdt/expectations}: the scenario text with its {@code #expectViolation*}
     * lines replaced by {@code lines} ({@code []} clears them) and, when {@code expect} is given,
     * the {@code #test} line's verdict set to it. Needs no workspace.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} when {@code content} or {@code lines} is missing, a line
     *             is no expectation, or the verdict cannot be written; 413 {@code TOO_LARGE} for a
     *             buffer over the limit; 401 without a session on an instance serving no anonymous
     *             reads
     */
    @PostMapping("/cdt/expectations")
    @Operation(summary = "Replace the #expectViolation* lines of a scenario text with the"
            + " confirmed ones and, with expect, set the #test line's expect= to the run's"
            + " proposal (take actual as expected)")
    public Dtos.CdtText cdtExpectations(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestBody Dtos.CdtExpectations aBody)
    {
        requireContent(aBody.content());
        List<String> lines = aBody.lines();
        if (lines == null)
        {
            // REST review #9: a missing list once wiped the expectations; [] does that on purpose
            throw Errors.badRequest("lines is required ([] clears the expectations)");
        }
        access.requireReader(aUser);
        return new Dtos.CdtText(
                CdtService.withExpectations(aBody.content(), lines, aBody.expect()));
    }

    // ---- the run --------------------------------------------------------------------------


    /**
     * {@code POST /api/run}: runs the rule buffer against the scenario buffer in a worker JVM,
     * after exporting both under the workspace lock; the worker runs outside it. One run at a time
     * per user (signed in) or per client key (anonymous, on the anonymous pool). The answer names
     * the branch, HEAD, rule path and scenario path with the run's report; a worker that times out
     * or answers too much is a report too, not an error.
     *
     * @throws EditorException
     *             400 {@code BAD_REQUEST} when {@code path}, {@code content}, {@code scenarioPath}
     *             or {@code scenarioContent} is missing; 400 {@code BAD_PATH} for a refused path or
     *             a scenario path that is no {@code .cdt} under the suites tree; 413
     *             {@code TOO_LARGE} for a buffer over {@code editor.limits.max-buffer-bytes}; 401
     *             without a reader; 409 {@code RUN_IN_PROGRESS}; 429 {@code RATE_LIMITED} for an
     *             anonymous client; 503 {@code RUN_BUSY} beyond the queue; 503
     *             {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the export cannot read the corpus or write the run's scratch
     */
    @PostMapping("/run")
    @Operation(summary = "Run one rule buffer against one scenario buffer in a child JVM worker:"
            + " one run at a time per user or anonymous client (409 RUN_IN_PROGRESS), 503 RUN_BUSY"
            + " beyond the queue, 503 WORKSPACE_BUSY when the workspace stays locked, 429"
            + " RATE_LIMITED for anonymous clients")
    public Dtos.RunResult run(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestBody Dtos.Run aBody, HttpServletRequest aRequest)
        throws IOException
    {
        if (aBody.path() == null || aBody.content() == null || aBody.scenarioPath() == null
                || aBody.scenarioContent() == null)
        {
            throw Errors.badRequest("path, content, scenarioPath and scenarioContent are required");
        }
        String path = PathPolicy.check(aBody.path());
        String scenarioPath = PathPolicy.check(aBody.scenarioPath());
        RunService.requireScenarioPath(scenarioPath);
        requireSize(aBody.content(), "content");
        requireSize(aBody.scenarioContent(), "scenarioContent");
        if (aBody.docs() != null)
        {
            requireSize(aBody.docs(), "docs");
        }
        access.requireReader(aUser);
        boolean anonymous = aUser == null;
        String runner = aUser != null ? RunService.userRunner(aUser.id())
                : RunService.clientRunner(clients.key(aRequest));
        // security review M1 / REST review #1: one run per runner; the export under the
        // workspace lock, the worker outside it — a run never blocks the user's other requests
        try (RunService.Ticket ticket = runs.admit(runner, anonymous))
        {
            ExportedRun exported = access.read(aUser, aRequest,
                    v -> new ExportedRun(v.branch(), v.head(), runs.prepare(v.source(), path,
                            aBody.content(), aBody.docs(), scenarioPath, aBody.scenarioContent())));
            RunReport report = runs.execute(exported.run(), ticket);
            return new Dtos.RunResult(exported.branch(), exported.head(), path, scenarioPath,
                    report);
        }
    }

    /** A run exported under the lock, with the view's coordinates. */
    record ExportedRun(String branch, String head, RunService.PreparedRun run)
    {
    }

    // ---- helpers --------------------------------------------------------------------------

    private void requireContent(@Nullable String aContent)
    {
        if (aContent == null)
        {
            throw Errors.badRequest("content is required");
        }
        requireSize(aContent, "content");
    }


    void requireSize(String aText, String aWhat)
    {
        int bytes = aText.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > maxBufferBytes)
        {
            throw new EditorException(HttpStatus.CONTENT_TOO_LARGE, TOO_LARGE,
                    aWhat + " is " + bytes + " bytes; the limit is " + maxBufferBytes);
        }
    }


    static String requireRuleId(String aRule)
    {
        String rule = aRule.strip();
        if (rule.isEmpty() || rule.indexOf('/') >= 0 || rule.indexOf('\\') >= 0
                || rule.startsWith(".") || rule.length() > 100)
        {
            throw Errors.badRequest("not a rule id: " + aRule);
        }
        return rule;
    }
}
