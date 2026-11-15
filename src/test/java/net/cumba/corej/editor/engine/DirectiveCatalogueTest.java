package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.cumba.corej.editor.engine.DirectiveCatalogue.DirectiveInfo;
import net.cumba.corej.ruletest.cdt.ruletest.RuleTestCdt;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * The directive catalogue joins the engine's directive set with the branch's guide page
 * ({@code PLAN-feature-rule-editor-extras} RX1, C1): the names are the engine's, the prose the
 * guide's.
 */
class DirectiveCatalogueTest
{

    private static final String GUIDE = """
            # Scenario directives

            ## The run

            ### #runLevel

            `#runLevel <LEVEL>`

            The run's severity threshold.

            **Constraints** `Reject`, `Error`, `Warning` or `Info`.

            ### #frobnicate

            `#frobnicate`

            A section for a directive the engine does not accept.
            """;

    private static List<String> engineNames()
    {
        List<String> names = new ArrayList<>();
        names.add(RuleTestCdt.SHEBANG);
        RuleTestCdt.DIRECTIVES.forEach(k -> names.add("#" + k));
        return names;
    }


    @Test
    void theNamesAreTheEnginesInItsOrder()
    {
        List<DirectiveInfo> catalogue = DirectiveCatalogue.build(GUIDE);
        assertEquals(engineNames(), catalogue.stream().map(DirectiveInfo::name).toList(),
                "the shebang, then the directives as dispatched; the guide's extra is dropped");
    }


    @Test
    void aDescribedDirectiveCarriesTheGuidesHelp()
    {
        DirectiveInfo runLevel = DirectiveCatalogue.build(GUIDE).stream()
                .filter(d -> "#runLevel".equals(d.name())).findFirst().orElseThrow();
        assertEquals("#runLevel <LEVEL>", runLevel.syntax());
        assertEquals("The run's severity threshold.", runLevel.summary());
        assertEquals(Map.of("Constraints", "`Reject`, `Error`, `Warning` or `Info`."),
                runLevel.sections());
    }


    @Test
    void withoutThePageTheNamesStillComeBack()
    {
        for (String text : List.of("", "  \n"))
        {
            List<DirectiveInfo> catalogue = DirectiveCatalogue.build(text);
            assertEquals(engineNames(), catalogue.stream().map(DirectiveInfo::name).toList());
            assertTrue(catalogue.stream().allMatch(
                    d -> d.syntax() == null && d.summary() == null && d.sections().isEmpty()),
                    "no help text without the page");
        }
        DirectiveInfo test = DirectiveCatalogue.build(GUIDE).stream()
                .filter(d -> "#test".equals(d.name())).findFirst().orElseThrow();
        assertNull(test.syntax(), "a directive the page does not describe is listed by name");
        assertNull(test.summary());
    }


    /**
     * A page the engine refuses (a heading given twice) serves the names alone, never a failure,
     * and logs one WARN naming the engine's reason (final review R1 L5: it used to be silent); a
     * page the engine accepts logs nothing (the control).
     */
    @Test
    void aPageWithARepeatedHeadingServesTheNamesAlone()
    {
        Logger logger = (Logger) LoggerFactory.getLogger(DirectiveCatalogue.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            DirectiveCatalogue.build(GUIDE);
            assertEquals(List.of(), appender.list, "an accepted page logs nothing");
            List<DirectiveInfo> catalogue = DirectiveCatalogue.build(
                    "### #runLevel\n\n`#runLevel <LEVEL>`\n\nOne.\n\n### #runLevel\n\nTwo.\n");
            assertEquals(engineNames(), catalogue.stream().map(DirectiveInfo::name).toList());
            assertTrue(catalogue.stream().allMatch(d -> d.summary() == null));
            assertEquals(1, appender.list.size(), appender.list.toString());
            ILoggingEvent warn = appender.list.getFirst();
            assertEquals(Level.WARN, warn.getLevel());
            assertTrue(warn.getFormattedMessage().contains("#runLevel"),
                    "the engine's reason names the heading: " + warn.getFormattedMessage());
        }
        finally
        {
            logger.detachAppender(appender);
        }
    }
}
