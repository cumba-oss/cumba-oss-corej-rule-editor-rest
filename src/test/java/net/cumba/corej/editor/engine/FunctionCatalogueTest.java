package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import net.cumba.corej.core.expr.eval.FunctionDescriptor;
import net.cumba.corej.core.expr.eval.FunctionRegistry;
import net.cumba.corej.core.expr.eval.MetadataAttribute;
import net.cumba.corej.core.expr.eval.MetadataLevel;
import net.cumba.corej.editor.engine.FunctionCatalogue.FunctionInfo;
import net.cumba.corej.editor.engine.FunctionCatalogue.FunctionParameter;
import org.junit.jupiter.api.Test;

/**
 * The catalogue lists the metadata accessors beside the registry functions
 * (PLAN-bugfix-pre-release-backlog RE2): the accessors are compiled by {@code ExprCompiler}, not
 * registered in {@code FunctionRegistry} (PI-C2), so completion and the "uses function" search knew
 * none of them.
 */
class FunctionCatalogueTest
{

    private static final String GUIDE = """
            # Functions

            ## Variable metadata

            ### var_label

            `var_label([x,] [level])` → **value**

            The variable's label; available at every level

            | parameter | type | required | description |
            |---|---|---|---|
            | `x` | string, or a per-row expression | no | The variable's name |
            | `level` | level | no | Which metadata to read |

            **Example**

            ```yaml
            expression: 'var_label() =~ /^[a-z]/'
            ```
            """;

    private static Map<String, FunctionInfo> byName(List<FunctionInfo> aList)
    {
        return aList.stream().collect(Collectors.toMap(FunctionInfo::name, Function.identity()));
    }


    private static FunctionParameter parameter(FunctionInfo aInfo, String aName)
    {
        return aInfo.parameters().stream().filter(p -> p.name().equals(aName)).findFirst()
                .orElseThrow(() -> new AssertionError(
                        aInfo.name() + " has no " + aName + ": " + aInfo.parameters()));
    }


    @Test
    void everyMetadataAccessorIsListedBesideTheRegistry()
    {
        Map<String, FunctionInfo> all = byName(FunctionCatalogue.build(""));
        Set<String> accessors = new HashSet<>();
        for (MetadataAttribute a : MetadataAttribute.values())
        {
            assertTrue(all.containsKey(a.functionName()), "listed: " + a.functionName());
            if (FunctionRegistry.descriptor(a.functionName()) == null)
            {
                accessors.add(a.functionName());
            }
        }
        // a floor, so an emptied enum (or a filter that drops them all) cannot pass vacuously
        assertTrue(accessors.size() >= 30, "accessors: " + accessors.size());
        for (FunctionDescriptor d : FunctionRegistry.all())
        {
            assertTrue(all.containsKey(d.name()), "registry function kept: " + d.name());
        }
        assertEquals(FunctionRegistry.all().size() + accessors.size(), all.size(),
                "one entry per name");
        assertEquals("BOOLEAN", all.get("var_has_method").kind());
        assertEquals("VALUE", all.get("var_label").kind());
        assertEquals("VALUE", all.get("var_vlm_origin_types").kind(), "a list accessor is a value");
    }


    @Test
    void accessorParametersArePositionalExceptTheKeywords()
    {
        Map<String, FunctionInfo> all = byName(FunctionCatalogue.build(""));
        FunctionInfo label = all.get("var_label");
        assertEquals(List.of("x", "level", "dataset"),
                label.parameters().stream().map(FunctionParameter::name).toList());
        FunctionParameter x = parameter(label, "x");
        assertTrue(x.positionalOnly());
        assertFalse(x.required());
        FunctionParameter level = parameter(label, "level");
        assertTrue(level.positionalOnly());
        assertFalse(level.required(), "var_label has a DATA level");
        FunctionParameter dataset = parameter(label, "dataset");
        assertFalse(dataset.positionalOnly());
        assertFalse(dataset.required());
        assertEquals("var_label([x,] [level])", label.signature());

        FunctionInfo method = all.get("var_has_method");
        assertTrue(parameter(method, "level").required(), "no DATA level: the level is required");
        assertEquals(List.of("x", "level"),
                method.parameters().stream().map(FunctionParameter::name).toList(),
                "dataset= only where ExprCompiler.takesDatasetKeyword");
        assertEquals("var_has_method([x,] level)", method.signature());

        FunctionInfo template = all.get("label_template");
        FunctionParameter stem = parameter(template, "stem");
        assertFalse(stem.positionalOnly());
        assertFalse(stem.required());
        assertTrue(parameter(template, "level").required());

        // the registry's parameters stay what they were: usable by name
        for (FunctionDescriptor d : FunctionRegistry.all())
        {
            for (FunctionParameter p : all.get(d.name()).parameters())
            {
                assertFalse(p.positionalOnly(), d.name() + "." + p.name());
            }
        }
    }


    @Test
    void aDatasetAccessorsFallbackSignatureTakesTheNameOnlyWithALevel()
    {
        // one argument of a DATASET-scope accessor is its level (NameSlots.accessorNamePosition),
        // so the name needs the level beside it: the guide's `ds_label([[x,] level])`
        Map<String, FunctionInfo> all = byName(FunctionCatalogue.build(""));
        assertEquals("ds_label([[x,] level])", all.get("ds_label").signature());
        assertEquals("ds_name([[x,] level])", all.get("ds_name").signature());
        assertEquals("ds_structure([x,] level)", all.get("ds_structure").signature(),
                "no DATA level: the level is required");
        for (MetadataAttribute a : MetadataAttribute.values())
        {
            if (a.scope() == MetadataAttribute.Scope.DATASET && a.supports(MetadataLevel.DATA)
                    && FunctionRegistry.descriptor(a.functionName()) == null)
            {
                assertEquals(a.functionName() + "([[x,] level])",
                        all.get(a.functionName()).signature());
            }
        }
    }


    @Test
    void theGuideJoinsTheAccessorsHelp()
    {
        Map<String, FunctionInfo> all = byName(FunctionCatalogue.build(GUIDE));
        FunctionInfo label = all.get("var_label");
        assertEquals("The variable's label; available at every level", label.summary());
        assertEquals("value", label.returnType());
        assertEquals("var_label([x,] [level])", label.signature(), "the guide's signature");
        assertEquals("The variable's name", parameter(label, "x").description());
        assertEquals("Which metadata to read", parameter(label, "level").description());
        assertNull(parameter(label, "dataset").description(), "the guide has no dataset= row");
        assertNotNull(label.sections().get("Example"));
        assertNull(all.get("var_role").summary(), "an accessor the guide lacks keeps its facts");
        assertEquals("var_role([x,] level)", all.get("var_role").signature());
    }


    @Test
    void theCatalogueIsSortedByName()
    {
        List<String> names = FunctionCatalogue.build("").stream().map(FunctionInfo::name).toList();
        assertEquals(names.stream().sorted().toList(), names,
                "registry functions and accessors interleaved by name");
    }


    @Test
    void aRegistrySignatureMarksCollectorsAndOptionalParameters()
    {
        Map<String, FunctionInfo> all = byName(FunctionCatalogue.build(""));
        assertEquals("printf(format, ...args?)", all.get("printf").signature());
        assertEquals("lpad(x, width, fill?)", all.get("lpad").signature());
    }


    @Test
    void theGuidesOwnAccessorSignatureWins()
    {
        // a guide signature that is not the fallback form is the one shown
        Map<String, FunctionInfo> all = byName(FunctionCatalogue
                .build(GUIDE.replace("`var_label([x,] [level])`", "`var_label(x)`")));
        assertEquals("var_label(x)", all.get("var_label").signature());
    }


    @Test
    void theCallableNamesAreTheRegistryAndTheAccessors()
    {
        Set<String> names = FunctionCatalogue.callableNames();
        assertTrue(names.contains("var_label"));
        assertTrue(names.contains("ds_label"));
        assertTrue(names.contains("label_template"));
        assertTrue(names.contains("ds_exists"));
        assertEquals(FunctionCatalogue.build("").stream().map(FunctionInfo::name)
                .collect(Collectors.toSet()), names);
    }
}
