package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import net.cumba.corej.core.RulePackageLoader;
import net.cumba.corej.core.model.Rule;
import net.cumba.corej.ruletest.cdt.ruletest.RuleTestCdt;
import net.cumba.corej.ruletest.cdt.ruletest.RuleTestScenario;
import net.cumba.corej.ruletest.cdt.ruletest.RunEnvironment;
import net.cumba.corej.ruletest.cdt.ruletest.ScenarioRunner;
import net.cumba.corej.ruletest.cdt.ruletest.ViolationLocationCheck;
import net.cumba.datatable.view.OverlayDataTable;
import org.junit.jupiter.api.Test;

/**
 * {@code PLAN-bugfix-split-member-row-identity} SRI-T8 (RV-P64 H1): "take actual as expected"
 * proposes the {@code SEQ} pin under the column the run read the finding's sequence from
 * ({@code ScenarioRunner.EvalOutcome.sequenceColumn()}), never {@code <file name>SEQ} — so an
 * {@code AE} fixture keeps {@code AESEQ=}, an Associated Persons {@code APMH} (SDTMIG-AP 1.0:
 * {@code MHSEQ}) proposes {@code MHSEQ=}, and the proposal verifies on the fixture it came from.
 */
class RunExecutorSequencePinTest
{

    private static final RunEnvironment ENV = new RunEnvironment(RunEnvironment.StoreAvailability
            .unavailable("no store", "no store in this test", false), null, null);

    private static Rule rule(String aId, String aCheck, String aExtra) throws IOException
    {
        Rule rule = RulePackageLoader.loadFromString("""
                {"rules":{"%1$s":{"Core":{"Id":"%1$s","Status":"Published","Version":"1"},
                "Executability":"Fully Executable",%3$s
                "Check":{"expression":"%2$s"},"Outcome":{"Message":"m"}}}}
                """.formatted(aId, aCheck, aExtra)).getRules().get(aId);
        assertNotNull(rule);
        assertNull(rule.getLoadError(), rule.getLoadError());
        return rule;
    }


    /** The proposal's {@code #expectViolationAt} lines for {@code aCdt}, and their verification. */
    private static List<String> proposed(Rule aRule, String aCdt)
    {
        RuleTestScenario s = RuleTestCdt.parse(aCdt, "s.cdt", null);
        OverlayDataTable primary = s.primaryTable();
        assertNotNull(primary);
        ScenarioRunner.ScenarioEvaluation ev = ScenarioRunner.evaluate(aRule, s, primary, null, ENV,
                null);
        assertNotNull(ev.outcome(), String.valueOf(ev.stop()));
        RunReport.Expectations e = RunExecutor.expectations(aRule, s, aCdt, ev.outcome());
        assertNotNull(e);
        List<String> ats = e.lines().stream().filter(l -> l.startsWith("#expectViolationAt"))
                .toList();
        // the proposed text re-parses and its pins verify on the same fixture
        String confirmed = aCdt.replace("#expectViolationCount 1\n",
                String.join("\n", e.lines()) + "\n");
        RuleTestScenario again = RuleTestCdt.parse(confirmed, "s.cdt", null);
        assertTrue(ViolationLocationCheck
                .verify(again, ev.outcome().violations(), ev.outcome().totalCount(), false, primary)
                .pass(), confirmed);
        return ats;
    }


    @Test
    void anAeProposalKeepsAeseq() throws IOException
    {
        List<String> ats = proposed(rule("COREJ-XX0068", "not empty(USUBJID)", ""), """
                #!RuleTest
                #test COREJ-XX0068 expect=violation domain=AE
                #expectViolationCount 1
                dataset AE
                col STUDYID type=Char
                col DOMAIN type=Char
                col USUBJID type=Char
                col AESEQ type=Num
                ---
                S1 | AE | S1-01 | 2
                ---
                """);
        assertTrue(ats.get(0).contains("AESEQ=2"), ats.toString());
    }


    @Test
    void anAssociatedPersonsProposalPinsItsParentSequence() throws IOException
    {
        List<String> ats = proposed(rule("COREJ-XX0068", "not empty(USUBJID)", ""), """
                #!RuleTest
                #test COREJ-XX0068 expect=violation domain=APMH
                #expectViolationCount 1
                dataset APMH
                col STUDYID type=Char
                col DOMAIN type=Char
                col APID type=Char
                col USUBJID type=Char
                col MHSEQ type=Num
                ---
                S1 | APMH | AP-1 | S1-01 | 3
                ---
                """);
        // red before the fix: no SEQ pin at all (the engine read APMHSEQ)
        assertTrue(ats.get(0).contains("MHSEQ=3"), ats.toString());
        assertFalse(ats.get(0).contains("APMH"), ats.toString());
    }


    @Test
    void anExpandedRulesProposalKeepsAeseq() throws IOException
    {
        // CL-P64 LOW-1: a wildcard rule takes the expanded yield of ScenarioRunner.evaluate
        List<String> ats = proposed(
                rule("COREJ-XX0069", "AEFLxx == \\\"Y\\\"",
                        "\"Sensitivity\":\"Record\",\"wildcards\":{\"xx\":{\"min\":1,\"max\":9}},"),
                """
                        #!RuleTest
                        #test COREJ-XX0069 expect=violation domain=AE
                        #expectViolationCount 1
                        dataset AE
                        col STUDYID type=Char
                        col DOMAIN type=Char
                        col USUBJID type=Char
                        col AESEQ type=Num
                        col AEFL01 type=Char
                        col AEFL02 type=Char
                        ---
                        S1 | AE | S1-01 | 5 | Y | N
                        ---
                        """);
        assertTrue(ats.get(0).contains("AESEQ=5"), ats.toString());
    }
}
