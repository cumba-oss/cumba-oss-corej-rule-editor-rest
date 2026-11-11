package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.cumba.corej.authoring.AuthoredRuleAssembler;
import net.cumba.corej.authoring.PackageStandardsMap;
import net.cumba.corej.authoring.RuleInsight;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code PLAN-engine-tig-standard-runs} P3b (X-38; TX-D7, PN-C11) — the rule editor keys a TIG rule
 * by its leg exactly as the corpus generator does: the package stem a TIG rule runs from is its leg
 * package's ({@code tig-<leg>-1-0}), its product keys are the leg's
 * ({@code standards/tig/1-0/<leg>}), and a TIG ADaM-leg scenario gets the companion the
 * {@code TIG-ADAM} packaging declares. The editor reads all three through the authoring module
 * ({@code AuthoredRuleAssembler.standardsOf}, {@code RuleInsight.productKeysOf},
 * {@code PackageStandardsMap}), so this pins the editor's own seams over it. Before P3 the stem was
 * {@code tig-1-0} (no package of that name exists since the split) and the product key
 * {@code standards/tig/1-0} (no product).
 */
class TigLegPackagingTest
{

    private static final String TIG_CHECK = """
            Core:
              Id: "DRAFT-900099"
            Check:
              expression: 'AESEQ > 0'
            Standards:
            - Organization: "CDISC"
              Standards:
              - Name: "TIG"
                Substandard: "SDTM"
                Version: "1.0"
              - Name: "TIG"
                Substandard: "SEND"
                Version: "1.0"
            """;

    @Test
    void aTigRulesPackageStemsAndProductKeysAreItsLegs() throws IOException
    {
        var check = AuthoredRuleAssembler.readYamlTree(TIG_CHECK);
        assertEquals(List.of("tig-sdtm-1-0", "tig-send-1-0"), PackageCoverage.packageKeys(check));
        assertEquals(List.of("standards/tig/1-0/sdtm", "standards/tig/1-0/send"),
                RuleInsight.productKeysOf(AuthoredRuleAssembler.standardsOf(check)));
    }


    @Test
    void aTigAdamScenarioGetsTheCompanionItsPackagingDeclares(@TempDir Path aRoot)
        throws IOException
    {
        Path file = aRoot.resolve(PackageStandardsMap.FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                {
                  "standards": {
                    "TIG-SDTM": { "primary": ["tig/{version}/sdtm"] },
                    "TIG-ADAM": {
                      "primary": ["tig/{version}/adam"],
                      "companionByVersion": { "1-0": ["tig/{version}/sdtm"] }
                    }
                  }
                }
                """);
        RunJob job = new RunJob(TIG_CHECK, null, RunExecutorTest.STANDARDS, "", "s.cdt",
                aRoot.toString(), null, null, "test-engine", "DRAFT", Map.of(), aRoot.toString());
        // the .cdt harness asks with the ref's package standard (LibraryRef.packageStandard())
        assertEquals(List.of("standards/tig/1-0/sdtm"),
                RunExecutor.companionsOf(job).companionKeys("tig-adam", "1-0"));
        assertEquals(List.of(), RunExecutor.companionsOf(job).companionKeys("tig-sdtm", "1-0"),
                "the SDTM leg declares no companion");
    }
}
