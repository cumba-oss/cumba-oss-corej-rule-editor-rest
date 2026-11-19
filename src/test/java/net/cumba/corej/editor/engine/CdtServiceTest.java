package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The grid's parse / splice / expectations over the engine's {@code CdtDocument} (§5.6, §12). */
class CdtServiceTest
{

    @Test
    void parseYieldsBlocksColumnsEncodedCellsAndDirectives()
    {
        CdtService.Parsed p = CdtService.parse(RemoteRepo.SCENARIO_B_INVALID_TEXT);
        assertNull(p.error());
        assertEquals(1, p.datasets().size());
        CdtService.Dataset ae = p.datasets().get(0);
        assertEquals("AE", ae.name());
        assertEquals("Adverse Events", ae.label());
        assertEquals(List.of("STUDYID", "USUBJID", "AESEQ", "AETERM", "AEDECOD"),
                ae.columns().stream().map(CdtService.Column::name).toList());
        assertEquals("Num", ae.columns().get(2).type());
        assertEquals("Sequence Number", ae.columns().get(2).label());
        assertEquals(2, ae.rows().size());
        assertEquals("", ae.rows().get(0).get(3), "a quoted empty string is empty text");
        assertEquals("HEADACHE", ae.rows().get(0).get(4));
        assertEquals(List.of("test", "expectViolationCount"),
                p.directives().stream().map(CdtService.Directive::name).toList());
        assertEquals(2, p.directives().get(0).line(), "1-based line of #test");
    }


    @Test
    void missingSentinelsStayBareAndLiteralsThatLookLikeThemAreEscaped()
    {
        String text = """
                #!RuleTest
                #test X expect=noViolation domain=AE
                dataset AE
                col A type=Char
                col B type=Num
                ---
                . | .
                "." | 1
                ---
                """;
        CdtService.Parsed p = CdtService.parse(text);
        assertNull(p.error());
        List<List<String>> rows = p.datasets().get(0).rows();
        assertEquals(".", rows.get(0).get(0), "an unquoted dot is the missing sentinel");
        assertEquals("\\.", rows.get(1).get(0), "a quoted dot is the literal, escaped");
        // a round trip through the splice keeps both meanings
        String spliced = CdtService.splice(text, p.datasets().get(0));
        CdtService.Parsed again = CdtService.parse(spliced);
        assertEquals(rows, again.datasets().get(0).rows());
    }


    @Test
    void spliceRewritesOnlyTheTouchedBlock()
    {
        String text = RemoteRepo.SCENARIO_B_INVALID_TEXT;
        CdtService.Dataset ae = CdtService.parse(text).datasets().get(0);
        List<List<String>> rows = new ArrayList<>(ae.rows());
        rows.add(List.of("STUDY1", "01-002", "3", "", "RASH"));
        CdtService.Dataset edited = new CdtService.Dataset(ae.name(), ae.label(), ae.attrs(),
                ae.fence(), ae.columns(), rows);
        String out = CdtService.splice(text, edited);
        assertTrue(out.startsWith("#!RuleTest\n#test CDISC-CG0270 expect=violation domain=AE\n"
                + "#expectViolationCount 1\n"), "the prelude is untouched: " + out);
        CdtService.Parsed p = CdtService.parse(out);
        assertEquals(3, p.datasets().get(0).rows().size());
        assertEquals("RASH", p.datasets().get(0).rows().get(2).get(4));
    }


    @Test
    void anUnrepresentableCellIsRefusedWithTheEnginesMessage()
    {
        String text = RemoteRepo.SCENARIO_B_INVALID_TEXT;
        CdtService.Dataset ae = CdtService.parse(text).datasets().get(0);
        List<List<String>> rows = List.of(List.of("STUDY1", "01-001", "1", "a\nb", "X"));
        CdtService.Dataset edited = new CdtService.Dataset(ae.name(), ae.label(), ae.attrs(),
                ae.fence(), ae.columns(), rows);
        EditorException e = assertThrows(EditorException.class,
                () -> CdtService.splice(text, edited));
        assertEquals("CDT_UNREPRESENTABLE", e.code());
        assertEquals(400, e.status().value());
        EditorException noBlock = assertThrows(EditorException.class, () -> CdtService.splice(text,
                new CdtService.Dataset("DM", null, Map.of(), ae.fence(), ae.columns(), ae.rows())));
        assertEquals("CDT_UNREPRESENTABLE", noBlock.code());
        EditorException badType = assertThrows(EditorException.class, () -> CdtService.splice(text,
                new CdtService.Dataset("AE", null, Map.of(), ae.fence(), List
                        .of(new CdtService.Column("A", "Blob", null, null, null, null, Map.of())),
                        List.of(List.of("x")))));
        assertEquals("CDT_UNREPRESENTABLE", badType.code());
    }


    @Test
    void expectationsReplaceTheOldLinesAtTheCanonicalPosition()
    {
        String text = RemoteRepo.SCENARIO_B_INVALID_TEXT;
        String out = CdtService.withExpectations(text,
                List.of("#expectViolationCount 2", "#expectViolationAt row=1 AEDECOD=HEADACHE",
                        "#expectViolationAt row=3 AEDECOD=RASH"));
        assertEquals("""
                #!RuleTest
                #test CDISC-CG0270 expect=violation domain=AE
                #expectViolationCount 2
                #expectViolationAt row=1 AEDECOD=HEADACHE
                #expectViolationAt row=3 AEDECOD=RASH
                dataset AE label="Adverse Events"
                """, out.substring(0, out.indexOf("col STUDYID")));
        // before the first #library line when there is one; CRLF kept
        String crlf = "#!RuleTest\r\n#test X expect=violation domain=AE\r\n"
                + "#expectViolationCount 9\r\n#library standard=sdtmig version=3-4\r\n"
                + "dataset AE\r\ncol A type=Char\r\n---\r\nx\r\n---\r\n";
        String out2 = CdtService.withExpectations(crlf, List.of("#expectViolationCount 1"));
        assertEquals("#!RuleTest\r\n#test X expect=violation domain=AE\r\n"
                + "#expectViolationCount 1\r\n#library standard=sdtmig version=3-4\r\n"
                + "dataset AE\r\ncol A type=Char\r\n---\r\nx\r\n---\r\n", out2);
        // removing every expectation
        String none = CdtService.withExpectations(text, List.of());
        assertFalse(none.contains("#expectViolation"));
        EditorException bad = assertThrows(EditorException.class,
                () -> CdtService.withExpectations(text, List.of("#note not an expectation")));
        assertEquals("BAD_REQUEST", bad.code());
    }


    @Test
    void aTextTheParserRefusesReportsTheErrorAndKeepsTheDirectives()
    {
        CdtService.Parsed p = CdtService.parse("#!RuleTest\n#test X expect=valid domain=AE\n"
                + "dataset AE\ncol A type=Char\n---\n1 | 2\n---\n");
        assertNotNull(p.error());
        assertEquals(List.of(), p.datasets());
        assertEquals(1, p.directives().size());
    }


    @Test
    void aPreludeWithoutADatasetYieldsEveryDirectiveToItsEnd()
    {
        // no dataset line ends the scan: it runs to the last line and no further
        List<CdtService.Directive> d = CdtService
                .directives("#!RuleTest\n#test X expect=violation domain=AE\n#reported-absent TS");
        assertEquals(List.of("test", "reported-absent"),
                d.stream().map(CdtService.Directive::name).toList());
        assertEquals(3, d.get(1).line());
    }

    static final String TWO_AE = """
            #!RuleTest
            #test X expect=violation domain=AE
            dataset AE
            col A type=Char
            ---
            first
            ---
            # between the blocks
            dataset AE
            col A type=Char
            ---
            second
            ---
            """;

    @Test
    void aSpliceAddressesItsBlockByIndex()
    {
        // REST review #6: by name, the edit of the SECOND AE block overwrote the first
        CdtService.Parsed p = CdtService.parse(TWO_AE);
        assertEquals(2, p.datasets().size());
        CdtService.Dataset second = p.datasets().get(1);
        CdtService.Dataset edited = new CdtService.Dataset(second.name(), second.label(),
                second.attrs(), second.fence(), second.columns(),
                List.of(List.of("second"), List.of("added")));
        String out = CdtService.splice(TWO_AE, edited, 1);
        assertEquals(TWO_AE.replace("second\n---\n", "second\nadded\n---\n"), out,
                "the second block changed, every other byte kept");
        CdtService.Parsed back = CdtService.parse(out);
        assertEquals(List.of(List.of("first")), back.datasets().get(0).rows());
        assertEquals(List.of(List.of("second"), List.of("added")), back.datasets().get(1).rows());
        // the control: by name the FIRST block is the one rewritten
        String byName = CdtService.splice(TWO_AE, edited);
        assertEquals(List.of(List.of("second"), List.of("added")),
                CdtService.parse(byName).datasets().get(0).rows());
        // an index past the blocks, or naming another dataset, is refused
        assertEquals("CDT_UNREPRESENTABLE",
                assertThrows(EditorException.class, () -> CdtService.splice(TWO_AE, edited, 2))
                        .code());
        CdtService.Dataset dm = new CdtService.Dataset("DM", null, Map.of(), second.fence(),
                second.columns(), List.of(List.of("x")));
        assertEquals("CDT_UNREPRESENTABLE",
                assertThrows(EditorException.class, () -> CdtService.splice(TWO_AE, dm, 0)).code());
    }

    /** A block with a label, two attrs and a five-dash fence; a second block without a label. */
    static final String HEADED = """
            #!RuleTest
            #test X expect=noViolation domain=DM
            dataset DM label="Demographics" origin=CRF source=SDTM
            col A type=Char
            -----
            x
            -----
            dataset AE
            col B type=Char
            ---
            y
            ---
            """;

    private static CdtService.Dataset withHeader(CdtService.Dataset aBlock, String aLabel,
            Map<String, String> aAttrs, String aFence)
    {
        return new CdtService.Dataset(aBlock.name(), aLabel, aAttrs, aFence, aBlock.columns(),
                List.of(List.of("x"), List.of("z")));
    }


    static Stream<Arguments> headerEdits()
    {
        Map<String, String> attrs = Map.of("origin", "CRF", "source", "SDTM");
        Map<String, String> changed = new LinkedHashMap<>(attrs);
        changed.put("origin", "DERIVED");
        Map<String, String> added = new LinkedHashMap<>(attrs);
        added.put("extra", "1");
        Map<String, String> removed = Map.of("origin", "CRF");
        return Stream.of(Arguments.of("Demographix", attrs, "-----", List.of("label")),
                Arguments.of("Demographics", changed, "-----", List.of("attrs")),
                Arguments.of("Demographics", added, "-----", List.of("attrs")),
                Arguments.of("Demographics", removed, "-----", List.of("attrs")),
                Arguments.of("Demographics", attrs, "---", List.of("fence")),
                Arguments.of("Demographix", changed, "-----", List.of("label", "attrs")));
    }


    /**
     * A2-E-9 (owner ruling (a), RL-P2/P3): the dataset line and its fence are read-only in a
     * splice. A label, attrs or fence that differ from the block's are refused with 400
     * CDT_HEADER_READ_ONLY naming exactly the differing fields — never written, never silently
     * dropped.
     */
    @ParameterizedTest
    @MethodSource("headerEdits")
    void aSpliceThatChangesTheHeaderIsRefusedNamingTheFields(String aLabel,
            Map<String, String> aAttrs, String aFence, List<String> aFields)
    {
        CdtService.Dataset dm = CdtService.parse(HEADED).datasets().get(0);
        CdtService.Dataset edited = withHeader(dm, aLabel, aAttrs, aFence);
        for (Integer index : java.util.Arrays.asList(null, 0))
        {
            EditorException e = assertThrows(EditorException.class,
                    () -> CdtService.splice(HEADED, edited, index));
            assertEquals(400, e.status().value());
            assertEquals("CDT_HEADER_READ_ONLY", e.code());
            assertTrue(
                    e.getMessage().startsWith(
                            "dataset DM: " + String.join(", ", aFields) + " differ from the text"),
                    e.getMessage());
        }
    }


    /** By index the header is compared with the indexed block, not with the first of the name. */
    @Test
    void aSpliceByIndexComparesTheIndexedBlock()
    {
        String text = TWO_AE.replaceFirst("dataset AE\n", "dataset AE label=\"One\"\n").replace(
                "# between the blocks\ndataset AE\n",
                "# between the blocks\ndataset AE label=\"Two\"\n");
        CdtService.Parsed p = CdtService.parse(text);
        CdtService.Dataset first = p.datasets().get(0);
        CdtService.Dataset second = p.datasets().get(1);
        assertEquals("Two", second.label());
        CdtService.Dataset asSecond = new CdtService.Dataset(second.name(), "Two", second.attrs(),
                second.fence(), second.columns(), List.of(List.of("edited")));
        String out = CdtService.splice(text, asSecond, 1);
        assertEquals(List.of(List.of("edited")), CdtService.parse(out).datasets().get(1).rows());
        CdtService.Dataset asFirst = new CdtService.Dataset(second.name(), first.label(),
                second.attrs(), second.fence(), second.columns(), List.of(List.of("edited")));
        EditorException e = assertThrows(EditorException.class,
                () -> CdtService.splice(text, asFirst, 1));
        assertEquals("CDT_HEADER_READ_ONLY", e.code());
    }


    /** An index outside the blocks is still today's refusal, not a 500 from the header lookup. */
    @Test
    void aSpliceByABadIndexIsStillUnrepresentable()
    {
        CdtService.Dataset dm = CdtService.parse(HEADED).datasets().get(0);
        for (int index : new int[]
        {
                2, -1
        })
        {
            EditorException e = assertThrows(EditorException.class,
                    () -> CdtService.splice(HEADED, dm, index));
            assertEquals(400, e.status().value());
            assertEquals("CDT_UNREPRESENTABLE", e.code());
        }
    }


    /**
     * A splice that echoes the header as {@code /api/cdt/parse} gave it (the SPA's every splice) is
     * written as before — a block without a label echoes {@code null} — by name and by index.
     */
    @Test
    void aSpliceThatEchoesTheParsedHeaderIsWritten()
    {
        CdtService.Parsed p = CdtService.parse(HEADED);
        CdtService.Dataset dm = p.datasets().get(0);
        CdtService.Dataset ae = p.datasets().get(1);
        assertNull(ae.label());
        CdtService.Dataset dmRows = new CdtService.Dataset(dm.name(), dm.label(), dm.attrs(),
                dm.fence(), dm.columns(), List.of(List.of("x"), List.of("z")));
        CdtService.Dataset aeRows = new CdtService.Dataset(ae.name(), ae.label(), ae.attrs(),
                ae.fence(), ae.columns(), List.of(List.of("y"), List.of("w")));
        String dmOut = HEADED.replace("x\n-----\n", "x\nz\n-----\n");
        String aeOut = HEADED.replace("y\n---\n", "y\nw\n---\n");
        assertEquals(dmOut, CdtService.splice(HEADED, dmRows));
        assertEquals(dmOut, CdtService.splice(HEADED, dmRows, 0));
        assertEquals(aeOut, CdtService.splice(HEADED, aeRows));
        assertEquals(aeOut, CdtService.splice(HEADED, aeRows, 1));
    }


    /**
     * FOLD-CORE's {@code #expect-skip-reason} is valid only with {@code expect=skipped}: taking a
     * skipped scenario's actual (a violation) as expected must drop the pin with the verdict, or
     * the engine's parser refuses the rewritten text.
     */
    @Test
    void rewritingASkippedScenarioDropsItsSkipReasonPin()
    {
        String skipped = """
                #!RuleTest
                #test X expect=skipped domain=AE
                #expect-skip-reason "not in Scope.Domains.Include"
                dataset AE
                col A type=Char
                ---
                x
                ---
                """;
        assertNotNull(net.cumba.corej.ruletest.cdt.ruletest.RuleTestCdt.parse(skipped,
                "skipped.cdt", null), "the pinned skip parses as written");
        String out = CdtService.withExpectations(skipped,
                List.of("#expectViolationCount 1", "#expectViolationAt row=1 A=x"), "violation");
        assertFalse(out.contains("#expect-skip-reason"), out);
        assertTrue(out.startsWith("#!RuleTest\n#test X expect=violation domain=AE\n"), out);
        assertNotNull(
                net.cumba.corej.ruletest.cdt.ruletest.RuleTestCdt.parse(out, "rewritten.cdt", null),
                "the rewritten text parses");
    }


    /**
     * EG-C9 ({@code PLAN-feature-engine-absent-dataset-record} C12): {@code #absent} needs
     * {@code expect=skipped} with {@code #expect-skip-reason}, so taking an {@code #absent}
     * scenario's actual as expected must drop it with the pin, or the engine's parser refuses the
     * editor's own proposal (400). ⚠ The input is not parsed here: the OSS twin's engine learns
     * {@code #absent} only with the plan's OSS port, and this file is byte-identical in both twins;
     * the rewritten text, which no longer carries the directive, parses in both.
     */
    @Test
    void rewritingAnAbsentScenarioDropsTheAbsentDirective()
    {
        String absent = """
                #!RuleTest
                #test X expect=skipped domain=AE
                #absent EX
                #expect-skip-reason "dataset EX is not in the study"
                dataset AE
                col A type=Char
                ---
                x
                ---
                """;
        String out = CdtService.withExpectations(absent, List.of("#expectViolationCount 0"),
                "noViolation");
        assertFalse(out.contains("#absent"), out);
        assertFalse(out.contains("#expect-skip-reason"), out);
        assertNotNull(
                net.cumba.corej.ruletest.cdt.ruletest.RuleTestCdt.parse(out, "rewritten.cdt", null),
                "the rewritten text parses");
    }


    @Test
    void takingActualAsExpectedRewritesTheVerdictOnTheTestLine()
    {
        // REST review #2: the verdict moves with the proposal, and what only the old verdict
        // admits goes with it
        String error = """
                #!RuleTest
                #test X  expect=executionError   domain=AE # keep
                #expect-execution-error "boom"
                #expectViolationCount 0
                dataset AE
                col A type=Char
                ---
                x
                ---
                """;
        String out = CdtService.withExpectations(error,
                List.of("#expectViolationCount 1", "#expectViolationAt row=1 A=x"), "violation");
        assertTrue(out.startsWith("""
                #!RuleTest
                #test X  expect=violation   domain=AE # keep
                #expectViolationCount 1
                #expectViolationAt row=1 A=x
                dataset AE
                """), out);
        assertFalse(out.contains("#expect-execution-error"), out);
        assertEquals("#test X  expect=violation   domain=AE # keep",
                CdtService.testLineWith(error, "violation"));
        // noViolation clears; a location expectation beside it is refused
        String cleared = CdtService.withExpectations(RemoteRepo.SCENARIO_B_INVALID_TEXT, List.of(),
                "noViolation");
        assertTrue(cleared.startsWith(
                "#!RuleTest\n#test CDISC-CG0270 expect=noViolation " + "domain=AE\ndataset AE"),
                cleared);
        assertEquals("BAD_REQUEST",
                assertThrows(EditorException.class,
                        () -> CdtService.withExpectations(RemoteRepo.SCENARIO_B_INVALID_TEXT,
                                List.of("#expectViolationAt row=1 A=x"), "noViolation")).code());
        assertEquals("BAD_REQUEST",
                assertThrows(EditorException.class, () -> CdtService
                        .withExpectations(RemoteRepo.SCENARIO_B_INVALID_TEXT, List.of(), "skipped"))
                                .code(),
                "only the verdicts a run proposes");
        assertEquals("BAD_REQUEST",
                assertThrows(EditorException.class,
                        () -> CdtService.withExpectations(
                                "dataset AE\ncol A type=Char\n---\nx\n---\n", List.of(),
                                "violation")).code(),
                "no #test line to rewrite");
        assertNull(CdtService.testLineWith("dataset AE\n", "violation"));
        // a line without the token gets one; CRLF and the terminator are kept
        assertEquals("#test X domain=AE expect=noViolation\r\n",
                CdtService.rewriteExpect("#test X domain=AE\r\n", "noViolation"));
    }


    @Test
    void aBareHashLineIsNoDirective()
    {
        // "#" alone has no name: it is skipped, never read past its end
        CdtService.Parsed p = CdtService.parse("""
                #!RuleTest
                #
                #test X expect=noViolation domain=AE
                dataset AE
                col A type=Char
                ---
                x
                ---
                """);
        assertNull(p.error());
        assertEquals(List
                .of(new CdtService.Directive(3, "test", "#test X expect=noViolation domain=AE")),
                p.directives());
    }


    @Test
    void theAttributesOfTheBlockAndItsColumnsSurviveTheSplice()
    {
        String text = """
                #!RuleTest
                #test X expect=noViolation domain=AE
                dataset AE origin=CRF
                col A type=Char source=SDTM
                ---
                x
                ---
                """;
        CdtService.Dataset ae = CdtService.parse(text).datasets().get(0);
        assertEquals(Map.of("origin", "CRF"), ae.attrs());
        assertEquals(Map.of("source", "SDTM"), ae.columns().get(0).attrs());
        CdtService.Dataset edited = new CdtService.Dataset(ae.name(), ae.label(), ae.attrs(),
                ae.fence(), ae.columns(), List.of(List.of("x"), List.of("y")));
        CdtService.Dataset back = CdtService.parse(CdtService.splice(text, edited)).datasets()
                .get(0);
        assertEquals(Map.of("origin", "CRF"), back.attrs(), "the dataset's attributes");
        assertEquals(Map.of("source", "SDTM"), back.columns().get(0).attrs(),
                "the column's attributes");
        assertEquals(List.of(List.of("x"), List.of("y")), back.rows());
    }


    @Test
    void theLineTerminatorIsCrlfWhenTheTextStartsWithOne()
    {
        String crlf = "\r\n#test X expect=violation domain=AE\r\ndataset AE\r\n";
        assertEquals(
                "\r\n#test X expect=violation domain=AE\r\n#expectViolationCount 1\r\n"
                        + "dataset AE\r\n",
                CdtService.withExpectations(crlf, List.of("#expectViolationCount 1")));
    }


    @Test
    void theTestLineMayBeTheFirstLine()
    {
        String text = "#test X expect=violation domain=AE\ndataset AE\n";
        assertEquals("#test X expect=noViolation domain=AE\ndataset AE\n",
                CdtService.withExpectations(text, List.of(), "noViolation"));
        assertEquals("#test X expect=noViolation domain=AE",
                CdtService.testLineWith(text, "noViolation"));
    }


    @Test
    void expectationsGoAtTheEndOfATextWithoutABlockOrALibraryLine()
    {
        // the last line without a terminator gets one before the expectations follow it
        assertEquals("#!RuleTest\n#test X expect=violation domain=AE\n#expectViolationCount 1\n",
                CdtService.withExpectations("#!RuleTest\n#test X expect=violation domain=AE",
                        List.of("#expectViolationCount 1")));
        assertEquals("#!RuleTest\n#expectViolationCount 1\n",
                CdtService.withExpectations("#!RuleTest\n", List.of("#expectViolationCount 1")));
        // a block on the first line: the expectations go before it
        assertEquals("#expectViolationCount 1\ndataset AE\n",
                CdtService.withExpectations("dataset AE\n", List.of("#expectViolationCount 1")));
    }


    @Test
    void everyLineBreakTheParserKnowsEndsTheLineBeforeTheExpectations()
    {
        // the \R class CdtParser splits on: a line ending in any of them gets no second break
        for (char c : new char[]
        {
                0x0D, 0x0A, 0x0B, 0x0C, 0x85, 0x2028, 0x2029
        })
        {
            String br = String.valueOf(c);
            String text = "#test X expect=violation domain=AE" + br + "dataset AE\n";
            assertEquals(
                    "#test X expect=violation domain=AE" + br + "#expectViolationCount 1\n"
                            + "dataset AE\n",
                    CdtService.withExpectations(text, List.of("#expectViolationCount 1")),
                    "after U+" + Integer.toHexString(br.charAt(0)));
        }
    }


    @Test
    void noViolationAdmitsOnlyAZeroCount()
    {
        String text = RemoteRepo.SCENARIO_B_INVALID_TEXT;
        String zero = CdtService.withExpectations(text, List.of("#expectViolationCount 0"),
                "noViolation");
        assertTrue(zero.startsWith("#!RuleTest\n#test CDISC-CG0270 expect=noViolation domain=AE\n"
                + "#expectViolationCount 0\ndataset AE"), zero);
        assertEquals("BAD_REQUEST", assertThrows(EditorException.class, () -> CdtService
                .withExpectations(text, List.of("#expectViolationCount 2"), "noViolation")).code());
    }


    @Test
    void aTextWithoutATestLineHasNoneToRewrite()
    {
        // no #test line and no block to stop the scan: it ends at the last line
        EditorException none = assertThrows(EditorException.class,
                () -> CdtService.withExpectations("#!RuleTest\n", List.of(), "violation"));
        assertEquals("BAD_REQUEST", none.code());
        assertNull(CdtService.testLineWith("#!RuleTest\n#note x\n", "violation"));
    }

}
