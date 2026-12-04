package net.cumba.corej.editor.run;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * What a package-export worker answers on stdout (PLAN-feature-rule-editor-packaging PK-Q6): the
 * validation the corpus build runs — the assembly-time refusals and an engine load of the produced
 * packages — and, for a valid export, what the zip holds. The zip itself is a file in the job's
 * output directory, never on stdout.
 *
 * @param status
 *            {@code DONE}, or {@code ABORTED} when the worker did not finish ({@link #code} says
 *            why)
 * @param code
 *            the stop code of an aborted export ({@code TIMEOUT}, {@code WORKER_FAILED},
 *            {@code TOO_LARGE}, {@code INTERRUPTED}), else {@code null}
 * @param detail
 *            the stop's explanation, else {@code null}
 * @param problems
 *            every refusal, in the order met; empty for a valid export (a zip was written)
 * @param excluded
 *            the selected packages the release shape leaves out, by file name
 * @param parked
 *            the parked rules that name a selected package → the file names of those packages
 * @param packages
 *            the exported packages, in the manifest's order; empty unless valid
 * @param loadErrors
 *            the rules of the exported packages that the engine loads with a load error of their
 *            own — reported, not refused: the corpus ships such rules (the engine reports the error
 *            when it runs them)
 * @param millis
 *            the worker's wall-clock time
 */
public record ExportReport(String status, @Nullable String code, @Nullable String detail,
        List<Problem> problems, List<String> excluded, Map<String, List<String>> parked,
        List<Exported> packages, List<Problem> loadErrors, long millis)
{

    /** A finished export. */
    public static final String DONE = "DONE";

    /** An export whose worker did not finish. */
    public static final String ABORTED = "ABORTED";

    /** The lists copied, the parked rules in id order. */
    public ExportReport
    {
        problems = List.copyOf(problems);
        excluded = List.copyOf(excluded);
        parked = Collections.unmodifiableMap(new TreeMap<>(parked));
        packages = List.copyOf(packages);
        loadErrors = List.copyOf(loadErrors);
    }


    /**
     * An export that did not finish.
     *
     * @param aCode
     *            the stop code
     * @param aDetail
     *            why, for a person
     * @param aMillis
     *            how long it ran
     * @return the report
     */
    public static ExportReport stopped(String aCode, String aDetail, long aMillis)
    {
        return new ExportReport(ABORTED, aCode, aDetail, List.of(), List.of(), Map.of(), List.of(),
                List.of(), aMillis);
    }


    /** Whether the worker finished and found nothing to refuse: a zip was written. */
    public boolean valid()
    {
        return DONE.equals(status) && problems.isEmpty();
    }

    /**
     * One refusal (or, in {@link #loadErrors}, one rule's load error).
     *
     * @param code
     *            the authoring API's code ({@code INCOMPLETE_STANDARDS}, {@code RULE_REFUSED},
     *            {@code UNKNOWN_FAMILY}, {@code UNKNOWN_PACKAGE}, {@code FILE_NAME_COLLISION},
     *            {@code NOTHING_TO_EXPORT}) or the editor's ({@code RULE_UNREADABLE},
     *            {@code DUPLICATE_RULE_ID}, {@code PACKAGING_INPUT}, {@code LOAD_FAILED},
     *            {@code LOAD_ERROR})
     * @param ruleId
     *            the rule it concerns, or {@code null}
     * @param file
     *            the file it concerns (a package file name or a repository path), or {@code null}
     * @param message
     *            what is wrong, for a person
     */
    public record Problem(String code, @Nullable String ruleId, @Nullable String file,
            String message)
    {
    }


    /**
     * One exported package, as its manifest entry names it.
     *
     * @param file
     *            the package file name
     * @param family
     *            the rule family
     * @param standard
     *            the standard name
     * @param version
     *            the standard version
     * @param ruleCount
     *            the rules it carries
     */
    public record Exported(String file, String family, String standard, String version,
            int ruleCount)
    {
    }
}
