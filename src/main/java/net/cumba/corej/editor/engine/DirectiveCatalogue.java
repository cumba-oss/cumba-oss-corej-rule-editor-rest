package net.cumba.corej.editor.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.cumba.corej.authoring.DirectiveHelp;
import net.cumba.corej.ruletest.cdt.ruletest.RuleTestCdt;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The scenario directives for the {@code .cdt} Text view's completion and hover help
 * ({@code PLAN-feature-rule-editor-extras} RX1, call C1): the engine's directive set
 * ({@link RuleTestCdt#SHEBANG} and {@link RuleTestCdt#DIRECTIVES}, the names) joined with the help
 * text of the branch's {@code rule-guide/reference/scenario-directives.md} through the engine's own
 * {@link DirectiveHelp} parser (the prose), exactly as {@link FunctionCatalogue} joins the function
 * registry with {@code functions.md}. A directive the guide does not describe is still listed by
 * name; a guide section for a directive the engine lacks is dropped; a missing page, or one the
 * engine refuses (a repeated heading), is not an error: the names come back alone (a refused page
 * logs a WARN naming the engine's reason).
 */
public final class DirectiveCatalogue
{

    private static final Logger LOG = LoggerFactory.getLogger(DirectiveCatalogue.class);

    /**
     * One directive.
     *
     * @param name
     *            the directive with its {@code #}: {@code #!RuleTest}, {@code #test}, …
     * @param syntax
     *            the guide's syntax line, or {@code null}
     * @param summary
     *            the guide's one-line summary, or {@code null}
     * @param sections
     *            the guide's named sub-sections (constraints, example), or empty
     */
    public record DirectiveInfo(String name, @Nullable String syntax, @Nullable String summary,
            Map<String, String> sections)
    {

        public DirectiveInfo
        {
            sections = Map.copyOf(sections);
        }
    }

    private DirectiveCatalogue()
    {
    }


    /**
     * The branch's page, or {@code null} when the engine refuses it (a heading given twice): the
     * names are then served without help text, as for a missing page — a broken branch page must
     * not fail the endpoint (the corpus guard reds on it). The refusal is logged as a WARN with the
     * engine's reason (final review R1 L5), so the missing help text is not silent.
     */
    private static @Nullable DirectiveHelp parse(String aMarkdown)
    {
        try
        {
            return DirectiveHelp.parse(aMarkdown);
        }
        catch (IllegalArgumentException e)
        {
            LOG.warn("scenario-directives.md refused, directive help served without text: {}",
                    e.getMessage());
            return null;
        }
    }


    /**
     * The catalogue for a guide text (empty text: the names only), in the engine's order: the
     * shebang first, then the directives as the parser dispatches them.
     */
    public static List<DirectiveInfo> build(String aDirectivesMarkdown)
    {
        DirectiveHelp help = aDirectivesMarkdown.isBlank() ? null : parse(aDirectivesMarkdown);
        List<String> names = new ArrayList<>();
        names.add(RuleTestCdt.SHEBANG);
        for (String keyword : RuleTestCdt.DIRECTIVES)
        {
            names.add("#" + keyword);
        }
        List<DirectiveInfo> out = new ArrayList<>();
        for (String name : names)
        {
            DirectiveHelp.Entry entry = help == null ? null : help.entry(name);
            out.add(new DirectiveInfo(name,
                    entry == null || entry.syntax().isEmpty() ? null : entry.syntax(),
                    entry == null || entry.summary().isEmpty() ? null : entry.summary(),
                    entry == null ? Map.of() : entry.sections()));
        }
        return out;
    }
}
