package net.cumba.corej.editor.run;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.cumba.corej.core.RulePackageManifest;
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
 * @param packageReported
 *            per package of the authored check ({@code standard-version} key): the datasets the
 *            family's other rules in it report absent — empty unless the scenario carries
 *            {@code #reported-absent} ({@link PackageCoverage})
 * @param packageCompanions
 *            per package of the authored check ({@code standard-version} key, every
 *            {@code Standards} entry): the companion products its packaging declares, as resolved
 *            {@code standards/<id>} keys — what the harness wraps an ADaM {@code #library-ref}
 *            scenario of that {@code (standard, version)} with (J-a fold 2; the corpus answers the
 *            same question from {@code rules-src/package-standards.json})
 */
public record RunJob(String checkYaml, @Nullable String docYaml,
        List<StandardRefJson> packageStandards, String cdtText, String scenarioFile,
        String sidecarRoot, @Nullable String dictionariesDir, @Nullable String storePath,
        @Nullable String engineVersion, @Nullable String family,
        Map<String, List<String>> packageReported, Map<String, List<String>> packageCompanions)
{

    public RunJob
    {
        packageStandards = List.copyOf(packageStandards);
        packageReported = copyOf(packageReported);
        packageCompanions = copyOf(packageCompanions);
    }


    private static Map<String, List<String>> copyOf(@Nullable Map<String, List<String>> aMap)
    {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        if (aMap != null)
        {
            aMap.forEach((k, v) -> copy.put(k, List.copyOf(v)));
        }
        return Collections.unmodifiableMap(copy);
    }


    /** The {@code standard-version} key of a package, from the harness's or the check's tokens. */
    public static String packageKey(String aStandard, String aVersion)
    {
        return RulePackageManifest.enc(aStandard) + "-" + RulePackageManifest.enc(aVersion);
    }

    /** A {@code StandardRef} on the wire ({@code id}, {@code role} as its wire name). */
    public record StandardRefJson(String id, String role)
    {
    }
}
