package net.cumba.corej.editor.web.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import net.cumba.corej.editor.corpus.Explorer;
import net.cumba.corej.editor.corpus.RuleSearch;
import net.cumba.corej.editor.engine.Analysis;
import net.cumba.corej.editor.engine.CdtService;
import net.cumba.corej.editor.engine.DirectiveCatalogue;
import net.cumba.corej.editor.engine.FunctionCatalogue;
import net.cumba.corej.editor.engine.ScenarioCatalogue;
import net.cumba.corej.editor.git.BranchInfo;
import net.cumba.corej.editor.git.ChangedFile;
import net.cumba.corej.editor.git.CommitInfo;
import net.cumba.corej.editor.git.CorpusSource;
import net.cumba.corej.editor.git.MergeOutcome;
import net.cumba.corej.editor.git.PushOutcome;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.TagInfo;
import net.cumba.corej.editor.git.UnpushedInfo;
import net.cumba.corej.editor.run.ExportReport;
import net.cumba.corej.editor.run.RunReport;
import net.cumba.corej.editor.session.AccessMode;
import org.jspecify.annotations.Nullable;

/**
 * The request and response shapes of the API, one record each. Every mutating request carries the
 * client's {@code branch} and {@code head} (and {@code blob} for a file write), the §5.8.4
 * optimistic-concurrency triple; a mismatch is 409 {@code STALE}.
 */
public final class Dtos
{

    private Dtos()
    {
    }

    // ---- session -----------------------------------------------------------------------

    /**
     * {@code POST /api/session/login}. {@link #toString()} masks the token (security review L1: a
     * record's own {@code toString} prints every component, and Spring logs request bodies at
     * DEBUG).
     */
    public record LoginRequest(
            @Schema(description = "the forge login name", example = "mw") String login,
            @Schema(description = "a personal access token of that login") String token)
    {

        @Override
        public String toString()
        {
            return "LoginRequest[login=" + login + ", token=***]";
        }
    }


    /** {@code GET /api/session/csrf}. */
    public record CsrfInfo(@Schema(
            description = "the header a mutating request sends the token in") String headerName,
            String parameterName, String token)
    {
    }


    /** The authenticated session. */
    public record SessionInfo(long id, String login, String name, String email, AccessMode mode,
            @Schema(description = "the repository's default branch; never writable") String defaultBranch,
            @Schema(description = "set while the server removed this user's workspace and the user has neither dismissed the notice nor written again") @Nullable WorkspaceNotice notice)
    {
    }


    /**
     * The notice of a workspace the server removed (eviction for another author, or retention).
     */
    public record WorkspaceNotice(@Schema(
            description = "the branch the workspace was on; the session continues there") String branch,
            @Schema(description = "its commit then") String head,
            @Schema(description = "when it was removed, ISO-8601") String at,
            @Schema(description = "why, in words for the user") String reason,
            @Schema(description = "branches whose commits were never on the forge and are lost") List<String> lostBranches,
            @Schema(description = "uncommitted files that are lost") int lostUncommitted)
    {

        public WorkspaceNotice
        {
            lostBranches = List.copyOf(lostBranches);
        }
    }

    // ---- info --------------------------------------------------------------------------


    /** {@code GET /api/info}: the instance and the repository it is bound to. */
    public record ServiceInfo(String service, String version, String commit,
            RepositoryInfo repository,
            @Schema(description = "anonymous read access is served right now") boolean anonymousRead,
            EngineInfo engine,
            @Schema(description = "how long an unused author workspace is kept, as configured on this server") WorkspaceRetentionInfo workspaceRetention)
    {
    }


    /**
     * The two retentions of author workspaces, in words for the user ("1 day", "7 days", "36
     * hours"); empty: that kind of workspace is never deleted.
     */
    public record WorkspaceRetentionInfo(@Schema(
            description = "a workspace with nothing uncommitted and nothing unpushed is deleted after this long without use; empty: never") String clean,
            @Schema(description = "a workspace with unsaved (uncommitted or unpushed) work is deleted after this long without use, and that work is lost; empty: never") String withWork)
    {
    }


    /**
     * The engine this instance runs (phase 3): its version, its rule-language level (the banner
     * compares it with the branch's {@code rules-src/LANGUAGE-LEVEL}, O13), the metadata store and
     * the run limits.
     */
    public record EngineInfo(@Nullable String version, int languageLevel, boolean storeAvailable,
            @Schema(description = "the open store's format version, -1 without a store") int storeFormat,
            @Schema(description = "why there is no store; empty when there is one") String storeReason,
            long runTimeoutSeconds, int maxBufferBytes,
            @Schema(description = "true exactly while a seed of the store runs (first seed or re-seed)") boolean seeding,
            @Schema(description = "the last or ongoing seed's state, whether or not a store is open"
                    + " (e.g. 'seeding (API)…', 'seed failed (API): …', 'incomplete (API): …');"
                    + " empty when there is nothing to say") String seedStatus,
            @Schema(description = "the open store's codetables part (G-350):"
                    + " SEEDED, NOT_SEEDED (no part: re-seed with editor.store.seed.codetables-dir;"
                    + " or a part a newer build wrote, left alone - the start-up log names it),"
                    + " OUTDATED (an older reader wrote it: re-seed) or UNKNOWN without a store",
                    allowableValues =
                    {
                            "SEEDED", "NOT_SEEDED", "OUTDATED", "UNKNOWN"
                    }) String storeCodetables,
            @Schema(description = "the seeded codetable editions, <ID>@<yyyy-MM-dd>; empty"
                    + " unless seeded or outdated") List<String> storeCodetableEditions){

        public EngineInfo
        {
            storeCodetableEditions = List.copyOf(storeCodetableEditions);
        }
    }


    /** The bound repository. */
    public record RepositoryInfo(String url, String owner, String name, String forge)
    {
    }

    // ---- workspace state ----------------------------------------------------------------


    /**
     * {@code GET /api/status}: what the session looks at and the dirty states the server knows
     * (unsaved is the browser's). A session without a workspace of its own — every read-only one,
     * and an editor before their first write — looks at a branch or tag of the shared store:
     * nothing uncommitted, nothing unpushed. A request without a session, while anonymous read is
     * served, gets the anonymous snapshot's view ({@code anonymous: true}).
     */
    public record Status(
            @Schema(description = "the branch, or the tag, the session looks at") String branch,
            String head, String defaultBranch, boolean readOnly,
            @Schema(description = "saved, uncommitted changes under the editable trees and of the tracked files (rules-src/package-standards.json)") List<ChangedFile> uncommitted,
            @Schema(description = "changes outside the editable trees (never staged)") List<ChangedFile> ignored,
            UnpushedInfo unpushed,
            @Schema(description = "whether 'branch' names a branch or a tag; a tag is reviewable, never writable (409 TAG_VIEW)") RefKey.Kind refKind,
            @Schema(description = "the answer comes from the session's own workspace; false: the session reads the shared store (every read-only session, a tag in view, an editor before the first write, which makes the workspace)") boolean workspace,
            @Schema(description = "the answer is the anonymous read snapshot (a request without a session while anonymous read is served): the default branch, read-only, nothing uncommitted or unpushed, no workspace; false for every session's answer. A client that holds a session and gets true has lost it: its cookie no longer authenticates") boolean anonymous)
    {

        public Status
        {
            uncommitted = List.copyOf(uncommitted);
            ignored = List.copyOf(ignored);
        }
    }


    /** {@code GET /api/branches}: the branches and the tags a session can look at. */
    public record Branches(
            @Schema(description = "the branch, or the tag, the session looks at") String current,
            String defaultBranch, String head, List<BranchInfo> branches,
            @Schema(description = "the repository's tags, each at the commit it peels to") List<TagInfo> tags)
    {

        public Branches
        {
            branches = List.copyOf(branches);
            tags = List.copyOf(tags);
        }
    }


    /** The §5.8.4 expectation alone (push, update-from-*). */
    public record Expect(String branch, String head)
    {
    }


    /** {@code POST /api/branches}: a new branch from the remote default branch. */
    public record CreateBranch(String name, String branch, String head)
    {
    }


    /** {@code POST /api/branches/switch}: to a branch, or to a tag for review. */
    public record SwitchBranch(String name, @Schema(
            description = "BRANCH (the default when absent) or TAG") RefKey.@Nullable Kind kind,
            String branch, String head)
    {

        /** The ref the request names; a request without a kind names a branch. */
        public RefKey target()
        {
            return new RefKey(kind == null ? RefKey.Kind.BRANCH : kind, name);
        }
    }


    /** {@code POST /api/branches/delete}: a local branch holding nothing unpushed. */
    public record DeleteBranch(String name)
    {
    }


    /** {@code POST /api/commit}. */
    public record Commit(String message, String branch, String head)
    {
    }


    /** A commit's result. */
    public record Committed(CommitInfo commit, String branch, String head)
    {
    }


    /** A push's result. */
    public record Pushed(PushOutcome push, @Schema(
            description = "the forge's create-pull-request page for the branch") String pullRequestUrl)
    {
    }


    /** An update-from-* result. */
    public record Updated(MergeOutcome merge, String branch, String head)
    {
    }


    /**
     * {@code POST /api/discard}: the files the user confirmed losing — they must be exactly the
     * current uncommitted files under the editable trees, else 409 {@code STALE}.
     */
    public record Discard(@Schema(
            description = "the uncommitted paths the user confirmed losing (status.uncommitted)") @Nullable List<String> paths,
            String branch, String head)
    {

        public Discard
        {
            paths = paths == null ? null : List.copyOf(paths);
        }
    }


    /** A discard's result. */
    public record Discarded(
            @Schema(description = "the changes discarded") List<ChangedFile> discarded,
            String branch, String head)
    {

        public Discarded
        {
            discarded = List.copyOf(discarded);
        }
    }

    // ---- files -------------------------------------------------------------------------


    /** {@code GET /api/files?path=}: one directory level. */
    public record Directory(String path, List<CorpusSource.TreeEntry> entries, String branch,
            String head)
    {

        public Directory
        {
            entries = List.copyOf(entries);
        }
    }


    /** {@code GET /api/files/content?path=}. */
    public record FileContent(String path, String content, @Schema(
            description = "the git blob id of the content; send it back on write") String blob,
            String branch, String head)
    {
    }


    /** {@code PUT /api/files/content}. */
    public record WriteFile(String path, String content, String branch, String head,
            @Schema(description = "the blob read; null when creating a file") @Nullable String blob)
    {
    }


    /** A write's result. */
    public record Written(String path, String blob, String branch, String head)
    {
    }

    // ---- explorer and search ------------------------------------------------------------


    /** {@code GET /api/explorer}. */
    public record ExplorerTree(String branch, String head, boolean anonymous,
            List<Explorer.Family> families,
            @Schema(description = "the branch's rules-src/LANGUAGE-LEVEL, null when it declares none") @Nullable Integer languageLevel)
    {

        public ExplorerTree
        {
            families = List.copyOf(families);
        }
    }


    /** {@code GET /api/search?q=}. */
    public record Search(String branch, String head, String query, List<RuleSearch.Hit> hits,
            int total, boolean truncated)
    {

        public Search
        {
            hits = List.copyOf(hits);
        }
    }

    // ---- the engine (phase 3) -----------------------------------------------------------


    /** {@code POST /api/analyse}: a rule buffer (and the docs buffer when the client holds one). */
    public record Analyse(String path, String content, @Nullable String docs)
    {
    }


    /** The analysis of a buffer on the view's branch. */
    public record Analysed(String branch, String head, Analysis analysis)
    {
    }


    /** {@code GET /api/engine/functions}. */
    public record Functions(List<FunctionCatalogue.FunctionInfo> functions)
    {

        public Functions
        {
            functions = List.copyOf(functions);
        }
    }


    /** {@code GET /api/engine/cdt-directives}. */
    public record Directives(List<DirectiveCatalogue.DirectiveInfo> directives)
    {

        public Directives
        {
            directives = List.copyOf(directives);
        }
    }


    /** {@code GET /api/scenarios?rule=}. */
    public record Scenarios(String branch, String head, String rule, String family,
            ScenarioCatalogue.Suite suite)
    {
    }


    /** One related rule with where it lives (§5.5). */
    public record RelatedRule(String coreId, String relation, String via, String family,
            String path, boolean exists)
    {
    }


    /** {@code GET /api/related?rule=}. */
    public record Related(String branch, String head, String rule, List<RelatedRule> related)
    {

        public Related
        {
            related = List.copyOf(related);
        }
    }


    /** {@code POST /api/cdt/parse}. */
    public record CdtParse(String content)
    {
    }


    /** {@code POST /api/cdt/splice}: the text and the one dataset block the grid rewrote. */
    public record CdtSplice(String content, @Schema(
            description = "the block as /api/cdt/parse returned it with columns / rows edited; name, label, attrs and fence must equal the block's — the dataset line and fence are read-only") CdtService.Dataset dataset,
            @Schema(description = "the block's position in /api/cdt/parse's datasets (0-based); null addresses the first block of dataset.name — send it: a scenario may hold two blocks of one name") @Nullable Integer index)
    {
    }


    /**
     * {@code POST /api/cdt/expectations}: the text, the confirmed expectation lines and — for a
     * run's proposal — the verdict it sets on the {@code #test} line.
     */
    public record CdtExpectations(String content, @Schema(
            description = "the #expectViolation* lines to write; required ([] clears them)") @Nullable List<String> lines,
            @Schema(description = "the expect= the #test line gets: the run report's expectations.expect (violation | noViolation); null leaves the verdict") @Nullable String expect)
    {

        public CdtExpectations
        {
            lines = lines == null ? null : List.copyOf(lines);
        }
    }


    /** A rewritten scenario text. */
    public record CdtText(String content)
    {
    }


    /** {@code POST /api/run}: the rule buffer and the scenario buffer (O8). */
    public record Run(String path, String content, @Nullable String docs, String scenarioPath,
            String scenarioContent)
    {
    }


    /**
     * The judged run, with what it ran: the branch and HEAD of the view and the two paths — so
     * "take actual as expected" binds to the run's scenario, not to whatever is selected later
     * (REST review #2).
     */
    public record RunResult(String branch, String head,
            @Schema(description = "the rule's check path the run was asked for") String path,
            @Schema(description = "the scenario the run judged") String scenarioPath,
            RunReport report)
    {
    }


    /** {@code GET /api/engine/ct?codelist=}: a codelist of the store's CT, newest package first. */
    public record CodelistLookup(String query, List<CodelistHit> hits)
    {

        public CodelistLookup
        {
            hits = List.copyOf(hits);
        }
    }


    /** One codelist as one CT package publishes it. */
    public record CodelistHit(String ctPackage, @Nullable String conceptId,
            @Nullable String submissionValue, @Nullable String name, @Nullable String preferredTerm,
            @Nullable String definition, @Nullable Boolean extensible, int termCount,
            List<CodelistTerm> terms)
    {

        public CodelistHit
        {
            terms = List.copyOf(terms);
        }
    }


    public record CodelistTerm(@Nullable String conceptId, @Nullable String submissionValue,
            @Nullable String preferredTerm, @Nullable String definition)
    {
    }

    // ---- templates (PLAN-feature-rule-editor-add-rule-action) -----------------------------


    /**
     * {@code GET /api/templates/rule}: a new rule's files from the general template, where they go,
     * and what the id check found worth a warning.
     */
    public record RuleTemplate(
            @Schema(description = "the family directory the rule goes into") String family,
            String checkPath, String checkText, String docsPath, String docsText,
            @Schema(description = "the scenario suite directory of the rule") String scenarioDir,
            @Schema(description = "warnings that do not refuse the id: it is named elsewhere in the corpus") List<String> warnings)
    {

        public RuleTemplate
        {
            warnings = List.copyOf(warnings);
        }
    }


    /** {@code POST /api/templates/strip}: a rule file's text. */
    public record StripRequest(@Nullable String text)
    {
    }


    /** The text without its empty fields, and how many it lost. */
    public record Stripped(String text, int removed)
    {
    }

    // ---- packages (PLAN-feature-rule-editor-packaging) ------------------------------------


    /** A package's identity: the rule family crossed with one {@code (standard, version)}. */
    public record PackageRef(
            @Schema(description = "the rule family (CDISC, COREJ, DRAFT, FDA, PMDA)") String family,
            @Schema(description = "the standard name (SDTMIG, ADaMIG, TIG-SDTM, …)") String standard,
            @Schema(description = "the standard version (3.4)") String version)
    {
    }


    /** A library standard a package declares ({@code package-standards.json}). */
    public record DeclaredStandard(
            @Schema(description = "the library product, e.g. sdtmig/3-4") String id,
            @Schema(description = "primary or companion") String role)
    {
    }


    /** One package of the view. */
    public record PackageInfo(String family, String standard, String version, @Schema(
            description = "the package file, rules-<family>-<standard>-<version>.json") String file,
            @Schema(description = "the rules of the family that name the package (parked rules not counted)") int ruleCount,
            @Schema(description = "the library standards the package declares") List<DeclaredStandard> standards,
            @Schema(description = "whether the family ships in a release (false: DRAFT)") boolean released,
            @Schema(description = "whether its rules or declaration differ from HEAD (uncommitted changes)") boolean uncommitted)
    {

        public PackageInfo
        {
            standards = List.copyOf(standards);
        }
    }


    /** One standard's entry of {@code package-standards.json}, as the form edits it. */
    public record StandardsEntry(@Schema(
            description = "the primary library products; {version} expands to the package version in dash form") List<String> primary,
            @Schema(description = "dash-form package version -> companion library products") Map<String, List<String>> companionByVersion,
            @Schema(description = "the entry's _note, kept by every edit") @Nullable String note)
    {

        public StandardsEntry
        {
            primary = List.copyOf(primary);
            companionByVersion = java.util.Collections
                    .unmodifiableMap(new java.util.LinkedHashMap<>(companionByVersion));
        }
    }


    /** {@code GET /api/packages}: the packages of the view and what the wizard edits. */
    public record Packages(String branch, String head, @Schema(
            description = "the families a package can be created in: the existing family directories the release rosters know") List<String> families,
            @Schema(description = "every package the view's rules name, by file name") List<PackageInfo> packages,
            @Schema(description = "the git blob id of rules-src/package-standards.json; send it back on the standards write; null when the branch has none") @Nullable String standardsBlob,
            @Schema(description = "the entries of rules-src/package-standards.json by standard name, in file order") Map<String, StandardsEntry> standards,
            @Schema(description = "why rules-src/package-standards.json cannot be read, else null") @Nullable String standardsProblem)
    {

        public Packages
        {
            families = List.copyOf(families);
            packages = List.copyOf(packages);
            standards = java.util.Collections
                    .unmodifiableMap(new java.util.LinkedHashMap<>(standards));
        }
    }


    /** The package the wizard creates with its standards write. */
    public record CreatePackage(@Nullable String family, @Nullable String version)
    {
    }


    /**
     * {@code PUT /api/packages/standards}: one standard's entry of
     * {@code rules-src/package-standards.json}, with the optimistic-concurrency triple.
     */
    public record WriteStandards(String branch, String head, @Schema(
            description = "the blob read from GET /api/packages; null when the branch has no file") @Nullable String blob,
            @Schema(description = "the standard's name, as the file keys it") @Nullable String standard,
            @Nullable List<String> primary, @Nullable Map<String, List<String>> companionByVersion,
            @Schema(description = "set by the New package wizard: the package must not exist yet (409 PACKAGE_EXISTS)") @Nullable CreatePackage create)
    {

        /** The collections copied; a null stays null (the handler refuses it by name). */
        public WriteStandards
        {
            primary = primary == null ? null
                    : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(primary));
            companionByVersion = companionByVersion == null ? null
                    : java.util.Collections
                            .unmodifiableMap(new java.util.LinkedHashMap<>(companionByVersion));
        }
    }


    /** The standards write's answer: the file's new blob and the packages the entry reaches. */
    public record StandardsWritten(String path, String blob, String branch, String head, @Schema(
            description = "false when the entry was already as sent: the file is untouched") boolean changed,
            @Schema(description = "the view's packages the entry declares standards for, with their new declaration; the created package first, with no rule yet") List<PackageInfo> affected)
    {

        public StandardsWritten
        {
            affected = List.copyOf(affected);
        }
    }


    /** {@code POST /api/packages/export}. */
    public record PackageExport(@Nullable List<PackageRef> packages, @Schema(
            description = "true: every selected package, DRAFT included; false: the release shape") boolean includeDraft)
    {

        /** The selection copied; a null (or a null entry) stays, for the handler to refuse. */
        public PackageExport
        {
            packages = packages == null ? null
                    : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(packages));
        }
    }


    /**
     * What the {@code X-Export-Report} header of a successful export carries, as compact JSON: the
     * zip's packages and rules, the selected packages the release shape left out, and the rules
     * worth a look — every list capped at {@code 50} entries, each count exact.
     */
    public record ExportSummary(int packages, int rules, @Schema(
            description = "selected packages the release shape leaves out (DRAFT), by file name; at most 50") List<String> excluded,
            @Schema(description = "how many selected packages the release shape leaves out") int excludedCount,
            @Schema(description = "parked rules (Executability: Not Executable) naming a selected package: in none; at most 50") List<String> parked,
            int parkedCount,
            @Schema(description = "rules the engine loads with a load error of their own: shipped, reported when run; at most 50") List<String> loadErrors,
            int loadErrorCount)
    {

        public ExportSummary
        {
            excluded = List.copyOf(excluded);
            parked = List.copyOf(parked);
            loadErrors = List.copyOf(loadErrors);
        }
    }


    /**
     * Documentation only (the OpenAPI shape of an export's {@code 400}): the problem detail the
     * error handler answers, with the editor's {@code code} and, for {@code PACKAGE_INVALID}, every
     * problem and the worker's report. Never built: the handler writes the {@code ProblemDetail}.
     */
    @Schema(description = "An export refused: RFC 9457 problem detail with the editor's code")
    public record ExportRefusal(String type, String title, int status, String detail,
            String instance, @Schema(description = "PACKAGE_INVALID or BAD_REQUEST") String code,
            @Schema(description = "PACKAGE_INVALID: every problem the corpus build would fail on") @Nullable List<ExportReport.Problem> problems,
            @Schema(description = "PACKAGE_INVALID: the selected packages the release shape leaves out") @Nullable List<String> excluded,
            @Schema(description = "PACKAGE_INVALID: parked rule id -> the selected package files naming it") @Nullable Map<String, List<String>> parked,
            @Schema(description = "PACKAGE_INVALID: the rules the engine loads with a load error of their own") @Nullable List<ExportReport.Problem> loadErrors)
    {

        public ExportRefusal
        {
            problems = problems == null ? null : List.copyOf(problems);
            excluded = excluded == null ? null : List.copyOf(excluded);
            parked = parked == null ? null : Map.copyOf(parked);
            loadErrors = loadErrors == null ? null : List.copyOf(loadErrors);
        }
    }
}
