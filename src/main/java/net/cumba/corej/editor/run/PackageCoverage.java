package net.cumba.corej.editor.run;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.cumba.corej.authoring.AssembledRule;
import net.cumba.corej.authoring.AuthoredRuleAssembler;
import net.cumba.corej.core.RulePackageManifest;
import net.cumba.corej.core.model.Rule;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.engine.CorpusText;
import net.cumba.corej.editor.engine.PackageStandards;
import net.cumba.corej.editor.engine.RuleAnalyser;
import net.cumba.corej.editor.git.CorpusSource;
import net.cumba.corej.ruletest.cdt.ruletest.ReportedAbsentCoverage;
import net.cumba.corej.ruletest.cdt.ruletest.RuleTestScenario;
import net.cumba.corej.ruletest.cdt.ruletest.ScenarioRuleSelector;
import org.jspecify.annotations.Nullable;

/**
 * The editor's half of the {@code #reported-absent} coverage check: the corpus factories refuse a
 * listed dataset no rule of the rule's package reports ({@link ReportedAbsentCoverage}), and an
 * editor run must refuse the same scenario with the same message — else a scenario authored green
 * here fails in the corpus.
 *
 * <p>
 * The editor holds no assembled package, so the two halves split where the data is: the server
 * ({@link #derive}, with the branch) collects, per package the authored rule's {@code Standards}
 * name, the coverage of the family's <em>other</em> rules; the worker ({@link #refusal}, with the
 * buffer) selects the package as the corpus does ({@link ScenarioRuleSelector#packageKey}), adds
 * the buffer's own coverage and refuses through {@link ReportedAbsentCoverage#refusal}. Both
 * coverages are {@link ReportedAbsentCoverage#reportedDatasets}, the derivation the corpus runs.
 * </p>
 */
final class PackageCoverage
{

    /** The directive the server gates the corpus walk on (a scenario without it costs nothing). */
    static final String DIRECTIVE = "#reported-absent";

    private PackageCoverage()
    {
    }


    /**
     * The {@code standard-version} keys of the packages a check is assembled into — the corpus
     * generator's {@code rules-<family>-<standard>-<version>.json} stems
     * ({@link RulePackageManifest#enc}), in {@code Standards} order.
     */
    static List<String> packageKeys(@Nullable JsonNode aCheck)
    {
        if (aCheck == null)
        {
            return List.of();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (AuthoredRuleAssembler.StandardVersion sv : AuthoredRuleAssembler.standardsOf(aCheck))
        {
            keys.add(RulePackageManifest.enc(sv.name()) + "-"
                    + RulePackageManifest.enc(sv.version()));
        }
        return List.copyOf(keys);
    }


    /** The family directory of a check path ({@code rules-src/checks/<FAMILY>/<ID>.yaml}). */
    static @Nullable String familyOf(String aCheckPath)
    {
        String prefix = CorpusLayout.CHECKS + "/";
        if (!aCheckPath.startsWith(prefix))
        {
            return null;
        }
        String[] parts = aCheckPath.substring(prefix.length()).split("/", -1);
        return parts.length == 2 ? parts[0] : null;
    }


    /**
     * Per package of the authored check: the datasets the family's other rules in that package
     * report absent. The authored rule's own file is skipped — the buffer stands for it, and the
     * worker adds the buffer's coverage. Only a check whose text names an {@code exists} call is
     * assembled: a bare presence rule's whole Check is a {@code ds_exists} / {@code ds_not_exists}
     * call, so every other file cannot cover a dataset.
     *
     * @return package key → covered datasets, sorted; one entry per package of the authored check
     */
    static Map<String, List<String>> derive(CorpusSource aSource, PackageStandards aStandards,
            String aCheckPath, @Nullable JsonNode aCheck)
        throws IOException
    {
        List<String> holding = packageKeys(aCheck);
        String family = familyOf(aCheckPath);
        if (holding.isEmpty() || family == null)
        {
            return Map.of();
        }
        Map<String, List<Rule>> members = new LinkedHashMap<>();
        for (String key : holding)
        {
            members.put(key, new ArrayList<>());
        }
        String dir = CorpusLayout.CHECKS + "/" + family;
        for (CorpusSource.TreeEntry file : aSource.list(dir))
        {
            String path = dir + "/" + file.name();
            if (file.directory() || !CorpusLayout.isCheckFile(file.name())
                    || path.equals(aCheckPath))
            {
                continue;
            }
            String text = CorpusText.readOrEmpty(aSource, path);
            if (!text.contains("exists"))
            {
                continue;
            }
            JsonNode check = RuleAnalyser.readCheck(text);
            if (check == null)
            {
                continue;
            }
            List<String> keys = packageKeys(check);
            if (keys.stream().noneMatch(members::containsKey))
            {
                continue;
            }
            AssembledRule assembled = AuthoredRuleAssembler.assemble(text, null,
                    aStandards.forCheck(aSource, check));
            Rule rule = assembled.rule();
            if (rule == null || assembled.hasErrors() || assembled.parked())
            {
                continue; // a rule that does not load or never runs reports nothing
            }
            for (String key : keys)
            {
                List<Rule> pkg = members.get(key);
                if (pkg != null)
                {
                    pkg.add(rule);
                }
            }
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<Rule>> e : members.entrySet())
        {
            out.put(e.getKey(), List
                    .copyOf(new TreeSet<>(ReportedAbsentCoverage.reportedDatasets(e.getValue()))));
        }
        return out;
    }


    /**
     * The refusal the corpus factory would give the scenario, or {@code null}: the package the
     * corpus selects for it, the server-derived coverage of that package's other rules plus the
     * buffer rule's own (when the buffer is a member), judged by
     * {@link ReportedAbsentCoverage#refusal}.
     */
    static @Nullable String refusal(RunJob aJob, Rule aRule, RuleTestScenario aScenario)
    {
        if (aScenario.getReportedAbsent().isEmpty())
        {
            return null;
        }
        List<String> holding = packageKeys(RuleAnalyser.readCheck(aJob.checkYaml()));
        String key = ScenarioRuleSelector.packageKey(aScenario, holding);
        Set<String> reported = new TreeSet<>();
        if (key != null)
        {
            reported.addAll(aJob.packageReported().getOrDefault(key, List.of()));
            if (holding.contains(key))
            {
                reported.addAll(ReportedAbsentCoverage.reportedDatasets(List.of(aRule)));
            }
        }
        String family = aJob.family() == null ? "unknown" : aJob.family().toLowerCase(Locale.ROOT);
        return ReportedAbsentCoverage.refusal(aScenario, reported,
                ReportedAbsentCoverage.packageLabel(family, key));
    }
}
