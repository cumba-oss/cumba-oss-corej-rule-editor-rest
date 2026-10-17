package net.cumba.corej.editor.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.cumba.corej.authoring.FunctionHelp;
import net.cumba.corej.core.expr.eval.ExprCompiler;
import net.cumba.corej.core.expr.eval.FunctionDescriptor;
import net.cumba.corej.core.expr.eval.FunctionRegistry;
import net.cumba.corej.core.expr.eval.MetadataAttribute;
import net.cumba.corej.core.expr.eval.MetadataLevel;
import net.cumba.corej.core.expr.eval.Parameter;
import net.cumba.corej.core.expr.typed.ExprType;
import net.cumba.corej.core.expr.typed.StageAChecker;
import org.jspecify.annotations.Nullable;

/**
 * The functions of the rule language for completion and tooltips (PLAN-rule-editor §5.4): every
 * {@code FunctionRegistry} descriptor (the signature — the engine's truth) joined with the help
 * text of the branch's {@code rule-guide/reference/functions.md} through the engine's own
 * {@code FunctionHelp} parser (authoring plan P4). A function the guide does not describe is still
 * listed with its signature; a guide entry for a function the engine lacks is dropped.
 * <p>
 * The metadata accessors ({@code var_*}, {@code ds_*}, {@code label_template}) are compiled by
 * {@code ExprCompiler} and not registered in {@code FunctionRegistry} (PI-C2: registering them
 * would reroute compilation), so they are listed from {@link MetadataAttribute} — their {@code x}
 * and {@code level} positional only, {@code dataset=} where
 * {@link ExprCompiler#takesDatasetKeyword} allows it, {@code stem=} on {@code label_template}
 * (PLAN-bugfix-pre-release-backlog RE2).
 */
public final class FunctionCatalogue
{

    /**
     * One function.
     *
     * @param name
     *            the registry name
     * @param kind
     *            {@code VALUE} | {@code BOOLEAN}
     * @param signature
     *            {@code name(p1, p2?, ...rest)} from the registry
     * @param parameters
     *            the registry parameters, described where the guide describes them
     * @param returnType
     *            the guide's return type, or {@code null}
     * @param summary
     *            the guide's one-line summary, or {@code null}
     * @param sections
     *            the guide's further sections (examples, notes), or empty
     */
    public record FunctionInfo(String name, String kind, String signature,
            List<FunctionParameter> parameters, @Nullable String returnType,
            @Nullable String summary, Map<String, String> sections)
    {

        public FunctionInfo
        {
            parameters = List.copyOf(parameters);
            sections = Map.copyOf(sections);
        }
    }


    /**
     * One parameter: the registry's facts plus the guide's description. {@code positionalOnly}: the
     * parameter has no {@code name=} spelling (an accessor's {@code x} and {@code level}).
     */
    public record FunctionParameter(String name, String type, boolean required, boolean collector,
            boolean positionalOnly, @Nullable String description)
    {
    }

    private static final Set<String> CALLABLE_NAMES = callableNames0();

    private FunctionCatalogue()
    {
    }


    /**
     * Every name a rule can call: the registry's functions and the metadata accessors — the same
     * names {@link #build} lists.
     */
    public static Set<String> callableNames()
    {
        // already immutable (Set.copyOf); the wrapper tells SpotBugs so (MS_EXPOSE_REP)
        return Collections.unmodifiableSet(CALLABLE_NAMES);
    }


    private static Set<String> callableNames0()
    {
        Set<String> names = new LinkedHashSet<>();
        for (FunctionDescriptor d : FunctionRegistry.all())
        {
            names.add(d.name());
        }
        for (MetadataAttribute a : MetadataAttribute.values())
        {
            names.add(a.functionName());
        }
        return Set.copyOf(names);
    }


    /** The catalogue for a guide text (empty text: signatures only). */
    public static List<FunctionInfo> build(String aFunctionsMarkdown)
    {
        FunctionHelp help = aFunctionsMarkdown.isBlank() ? null
                : FunctionHelp.parse(aFunctionsMarkdown);
        List<FunctionInfo> out = new ArrayList<>();
        for (FunctionDescriptor d : FunctionRegistry.all())
        {
            FunctionHelp.Entry entry = help == null ? null : help.entry(d.name());
            List<FunctionParameter> parameters = new ArrayList<>();
            for (Parameter p : d.parameters())
            {
                parameters.add(new FunctionParameter(p.name(), String.valueOf(p.type()),
                        p.required(), p.collector(), false, describe(entry, p.name())));
            }
            out.add(info(d.name(), d.kind().name(), signature(d), parameters, entry));
        }
        for (MetadataAttribute a : MetadataAttribute.values())
        {
            if (FunctionRegistry.descriptor(a.functionName()) == null)
            {
                out.add(accessor(a, help == null ? null : help.entry(a.functionName())));
            }
        }
        out.sort((a, b) -> a.name().compareTo(b.name()));
        return out;
    }


    private static FunctionInfo info(String aName, String aKind, String aSignature,
            List<FunctionParameter> aParameters, FunctionHelp.@Nullable Entry aEntry)
    {
        return new FunctionInfo(aName, aKind, aSignature, aParameters,
                aEntry == null ? null : aEntry.returnType(),
                aEntry == null ? null : aEntry.summary(),
                aEntry == null ? Map.of() : aEntry.sections());
    }


    private static @Nullable String describe(FunctionHelp.@Nullable Entry aEntry, String aName)
    {
        String description = null;
        if (aEntry != null)
        {
            for (FunctionHelp.Parameter hp : aEntry.parameters())
            {
                if (hp.name().equals(aName))
                {
                    description = hp.description();
                }
            }
        }
        return description;
    }


    /**
     * A metadata accessor: {@code x} (optional, positional), {@code level} (positional; required
     * unless the attribute has a DATA level, the default), {@code dataset=} and {@code stem=} where
     * the compiler takes them; the guide's signature, else the guide's form built from the scope
     * and the levels ({@link #fallbackArguments}).
     */
    static FunctionInfo accessor(MetadataAttribute aAttribute, FunctionHelp.@Nullable Entry aEntry)
    {
        String name = aAttribute.functionName();
        boolean levelRequired = !aAttribute.supports(MetadataLevel.DATA);
        List<FunctionParameter> parameters = new ArrayList<>();
        parameters.add(new FunctionParameter("x", String.valueOf(ExprType.Primitive.STRING), false,
                false, true, describe(aEntry, "x")));
        parameters.add(
                new FunctionParameter("level", String.valueOf(ExprType.Primitive.METADATA_LEVEL),
                        levelRequired, false, true, describe(aEntry, "level")));
        if (ExprCompiler.takesDatasetKeyword(aAttribute))
        {
            parameters.add(new FunctionParameter("dataset",
                    String.valueOf(ExprType.Primitive.DATASET_REFERENCE), false, false, false,
                    describe(aEntry, "dataset")));
        }
        if (aAttribute == MetadataAttribute.LABEL_TEMPLATE)
        {
            parameters.add(new FunctionParameter("stem", String.valueOf(ExprType.Primitive.STRING),
                    false, false, false, describe(aEntry, "stem")));
        }
        String kind = StageAChecker.accessorType(aAttribute) == ExprType.Primitive.BOOLEAN
                ? "BOOLEAN"
                : "VALUE";
        String signature = aEntry != null && !aEntry.signature().isEmpty() ? aEntry.signature()
                : name + fallbackArguments(aAttribute, levelRequired);
        return info(name, kind, signature, parameters, aEntry);
    }


    /**
     * The guide's argument form: a level-less accessor needs its level; a VARIABLE accessor's one
     * argument is the variable's name, a DATASET accessor's one argument is the level
     * ({@code NameSlots.accessorNamePosition}), so there the name comes only with a level.
     */
    private static String fallbackArguments(MetadataAttribute aAttribute, boolean aLevelRequired)
    {
        String arguments = "([x,] [level])";
        if (aLevelRequired)
        {
            arguments = "([x,] level)";
        }
        else if (aAttribute.scope() == MetadataAttribute.Scope.DATASET)
        {
            arguments = "([[x,] level])";
        }
        return arguments;
    }


    static String signature(FunctionDescriptor aDescriptor)
    {
        StringBuilder sb = new StringBuilder(aDescriptor.name()).append('(');
        boolean first = true;
        for (Parameter p : aDescriptor.parameters())
        {
            if (!first)
            {
                sb.append(", ");
            }
            first = false;
            if (p.collector())
            {
                sb.append("...");
            }
            sb.append(p.name());
            if (!p.required())
            {
                sb.append('?');
            }
        }
        return sb.append(')').toString();
    }
}
