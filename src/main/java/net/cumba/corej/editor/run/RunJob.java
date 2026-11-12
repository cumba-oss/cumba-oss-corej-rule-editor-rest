package net.cumba.corej.editor.run;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What a run worker needs, and nothing else: the two authored texts, the package standards, the
 * scenario text with the file it stands for inside its confined sidecar tree, the dictionary bundle
 * and the store — all by value or by server-chosen absolute path. Written to the worker's stdin as
 * JSON (PLAN-rule-editor §5.8.5).
 *
 * @param checkYaml
 *            the rule buffer
 * @param docYaml
 *            the docs sidecar, or {@code null}
 * @param packageStandards
 *            the package's declared standards as the engine's JSON
 *            ({@code [{"id":"standards/sdtmig/3-4","role":"primary"}, …]})
 * @param cdtText
 *            the scenario buffer
 * @param scenarioFile
 *            the absolute path the scenario is run as (its directory exists inside the sidecar
 *            root)
 * @param sidecarRoot
 *            the absolute sidecar tree the scenario's includes may not leave
 * @param dictionariesDir
 *            the dummy dictionary bundle, or {@code null}
 * @param storePath
 *            the metadata store file, or {@code null}
 * @param engineVersion
 *            the engine version printed in the report, or {@code null}
 * @param family
 *            the rule's family directory ({@code CDISC}, {@code FDA}, …), or {@code null}
 * @param packageReporters
 *            per package of the authored check ({@code standard-version} key): the family's other
 *            rules in it that report an absence, as their packaged nodes' JSON text — the rules,
 *            not a flattened coverage, so the worker restricts them to the scenario's
 *            {@code #use-case} as the corpus does (R-TX TX-R1); empty unless the scenario carries
 *            {@code #reported-absent} ({@link PackageCoverage})
 * @param packagingRoot
 *            the absolute directory the branch's packaging is materialised under, as a module base
 *            directory ({@code <root>/rules-src/package-standards.json}, absent when the branch has
 *            none), or {@code null} for a host without packaging data — the worker answers the
 *            harness's companion products from it for ANY {@code (standard, version)}, through the
 *            corpus's own reader ({@code PackageStandardsMap.forPackage}; J-a fold 3, corpus
 *            parity: the fold-2 map answered only the pairs the check lists)
 */
public record RunJob(String checkYaml, @Nullable String docYaml,
        List<StandardRefJson> packageStandards, String cdtText, String scenarioFile,
        String sidecarRoot, @Nullable String dictionariesDir, @Nullable String storePath,
        @Nullable String engineVersion, @Nullable String family,
        Map<String, List<String>> packageReporters, @Nullable String packagingRoot)
{

    public RunJob
    {
        packageStandards = List.copyOf(packageStandards);
        Map<String, List<String>> copy = new LinkedHashMap<>();
        if (packageReporters != null)
        {
            packageReporters.forEach((k, v) -> copy.put(k, List.copyOf(v)));
        }
        packageReporters = Collections.unmodifiableMap(copy);
    }

    /** A {@code StandardRef} on the wire ({@code id}, {@code role} as its wire name). */
    public record StandardRefJson(String id, String role)
    {
    }
}
