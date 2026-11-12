package net.cumba.corej.editor.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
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
import net.cumba.corej.core.RulePackageLoader;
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
 * name, the family's <em>other</em> rules that report an absence — as their packaged nodes, so the
 * rules travel and not a pre-flattened coverage; the worker ({@link #refusal}, with the buffer and
 * the parsed scenario) selects the package as the corpus does
 * ({@link ScenarioRuleSelector#packageKey}), loads those rules back, adds the buffer rule and
 * refuses through {@link ReportedAbsentCoverage#refusal}. Both coverages are
 * {@link ReportedAbsentCoverage#reportedDatasets(java.util.Collection, String)} under the
 * scenario's {@code #use-case}, the derivation the corpus factory runs (R-TX TX-R1: a coverage
 * flattened on the server could not be restricted to the scenario's use case, so a scenario the
 * corpus refuses passed here).
 * </p>
 */
final class PackageCoverage
{

    private static final ObjectMapper JSON = new ObjectMapper();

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
     * Per package of the authored check: the family's other rules in that package that report an
     * absence under some use case, as their packaged nodes' JSON text (the worker loads them back,
     * {@link #reporters}). The authored rule's own file is skipped — the buffer stands for it, and
     * the worker adds the buffer rule. Only a check whose text names an {@code exists} call is
     * assembled: a bare presence rule's whole Check is a {@code ds_exists} / {@code not ds_exists}
     * call, so every other file cannot cover a dataset. A rule that reports nothing when no use
     * case restricts the run reports nothing under any use case (the restriction only drops rules),
     * so it does not travel.
     *
     * @return package key → its reporting rules' packaged nodes, in corpus listing order; one entry
     *         per package of the authored check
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
        Map<String, List<String>> members = new LinkedHashMap<>();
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
            JsonNode packaged = assembled.packagedNode();
            if (rule == null || packaged == null || assembled.hasErrors() || assembled.parked()
                    || ReportedAbsentCoverage.reportedDatasets(List.of(rule)).isEmpty())
            {
                continue; // a rule that does not load, never runs or reports no absence
            }
            for (String key : keys)
            {
                List<String> pkg = members.get(key);
                if (pkg != null)
                {
                    pkg.add(packaged.toString());
                }
            }
        }
        return members;
    }


    /**
     * The reporting rules {@link #derive} sent for a package, loaded back through the engine's
     * loader as the authoring assembler loads them ({@link AuthoredRuleAssembler#packageJson}), one
     * rule per package document so two files sharing a {@code Core.Id} cannot collapse.
     *
     * @param aPackagedNodes
     *            the packaged nodes' JSON text
     * @return the loaded rules, in order
     * @throws IOException
     *             when a node cannot be read back
     */
    static List<Rule> reporters(List<String> aPackagedNodes) throws IOException
    {
        List<Rule> out = new ArrayList<>(aPackagedNodes.size());
        for (String text : aPackagedNodes)
        {
            JsonNode node = JSON.readTree(text);
            JsonNode id = node.path("Core").path("Id");
            String coreId = id.isTextual() ? id.asText() : "";
            Map<String, Rule> loaded = RulePackageLoader
                    .loadFromString(AuthoredRuleAssembler.packageJson(node, coreId, List.of()),
                            System.Logger.Level.DEBUG)
                    .getRules();
            Rule rule = loaded == null ? null : loaded.get(coreId);
            if (rule != null)
            {
                out.add(rule);
            }
        }
        return out;
    }


    /**
     * The refusal the corpus factory would give the scenario, or {@code null}: the package the
     * corpus selects for it, that package's other reporting rules (server-derived) plus the buffer
     * rule (when the buffer is a member), their coverage restricted to the scenario's
     * {@code #use-case} as the corpus factory restricts it, judged by
     * {@link ReportedAbsentCoverage#refusal}.
     *
     * @throws UncheckedIOException
     *             when a server-derived rule cannot be read back (the server assembled it from a
     *             rule that loaded, so this is a defect, not an authoring error)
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
            List<Rule> pkg;
            try
            {
                pkg = new ArrayList<>(
                        reporters(aJob.packageReporters().getOrDefault(key, List.of())));
            }
            catch (IOException e)
            {
                throw new UncheckedIOException(
                        "the '" + key + "' package's reporting rules cannot be read back", e);
            }
            if (holding.contains(key))
            {
                pkg.add(aRule);
            }
            reported.addAll(ReportedAbsentCoverage.reportedDatasets(pkg, aScenario.getUseCase()));
        }
        String family = aJob.family() == null ? "unknown" : aJob.family().toLowerCase(Locale.ROOT);
        return ReportedAbsentCoverage.refusal(aScenario, reported,
                ReportedAbsentCoverage.packageLabel(family, key));
    }
}
