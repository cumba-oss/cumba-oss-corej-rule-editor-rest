package net.cumba.corej.editor.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.SequencedSet;
import java.util.Set;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.StoredClass;
import net.cumba.cdisc.metadata.store.StoredProduct;
import net.cumba.cdisc.metadata.store.StoredVariable;
import net.cumba.cdisc.metadata.store.standards.CatalogueDataset;
import net.cumba.cdisc.metadata.store.standards.StoreCatalogue;
import net.cumba.corej.authoring.RuleInsight.ScopeEntry;
import net.cumba.corej.authoring.RuleInsight.ScopeUniverse;
import org.jspecify.annotations.Nullable;

/**
 * The variable catalogue of a scope universe: for every in-scope dataset of every product the
 * variables the store declares — the dataset's own, its class's and the model class's ({@code --}
 * forms), an ADaM structure's variable sets — with label, type, core, role and codelists for the
 * tooltips (PLAN-rule-editor §5.4, O6). Which datasets are in scope is the engine's judgement
 * ({@code RuleInsight.scopeUniverse}); this class only reads the details of what it admitted, so
 * the catalogue can never admit a variable the engine's universe does not name.
 * <p>
 * A codelist is named by its submission value with its C-code beside it, {@code SEX (C66731)}
 * (PLAN-feature-codelist-names-not-ccodes CN-C1): the store publishes a variable's submission
 * values and ids as two lists in the same order, so a variable carrying both pairs them by
 * position. An id that arrives alone (a model variable publishes ids only) takes the submission
 * value another variable of the same catalogue paired it with; an id no variable pairs stays bare,
 * and two lists of unequal length pair nothing — both are listed as they come.
 */
final class VariableCatalogue
{

    private VariableCatalogue()
    {
    }


    static List<Analysis.Variable> build(MetadataStore aStore, ScopeUniverse aUniverse)
    {
        Map<String, Entry> entries = new LinkedHashMap<>();
        Map<String, List<ScopeEntry>> byProduct = new LinkedHashMap<>();
        Set<String> inScopeDatasets = new LinkedHashSet<>();
        for (ScopeEntry e : aUniverse.entries())
        {
            if (e.inScope())
            {
                byProduct.computeIfAbsent(e.productKey(), k -> new ArrayList<>()).add(e);
                inScopeDatasets.add(e.dataset().toUpperCase(Locale.ROOT));
            }
        }
        for (Map.Entry<String, List<ScopeEntry>> p : byProduct.entrySet())
        {
            Optional<StoredProduct> product = aStore.product(p.getKey());
            if (product.isEmpty())
            {
                continue;
            }
            Set<String> admitted = new LinkedHashSet<>();
            p.getValue().forEach(e -> admitted.add(e.dataset()));
            collect(aStore, product.get(), admitted, entries);
        }
        // every name the engine's universe lists is in the catalogue, detail or not
        for (String name : aUniverse.variableNames())
        {
            entries.computeIfAbsent(name, n -> new Entry(n, n.startsWith("--")));
        }
        Set<String> datasetNames = new LinkedHashSet<>();
        for (Entry e : entries.values())
        {
            if (!e.classLevel)
            {
                datasetNames.add(e.name);
            }
        }
        // every pairing the catalogue's variables publish, first one wins
        Map<String, String> pairs = new LinkedHashMap<>();
        for (Entry e : entries.values())
        {
            e.codelistIds.forEach((id, sv) ->
            {
                if (sv != null)
                {
                    pairs.putIfAbsent(id, sv);
                }
            });
        }
        List<Analysis.Variable> out = new ArrayList<>(entries.size());
        for (Entry e : entries.values())
        {
            List<String> concrete = e.classLevel ? concreteOf(e.name, datasetNames, inScopeDatasets)
                    : List.of();
            out.add(new Analysis.Variable(e.name, e.label, e.type, e.core, e.role,
                    codelists(e, pairs), new ArrayList<>(e.datasets), new ArrayList<>(e.products),
                    e.classLevel, concrete));
        }
        return out;
    }


    /**
     * The entry's codelists: each id as {@code <submission value> (<id>)} where the entry or,
     * failing that, another variable of the catalogue pairs it, else the bare id; then every
     * submission value no listed pair already names.
     */
    private static List<String> codelists(Entry aEntry, Map<String, String> aPairs)
    {
        List<String> out = new ArrayList<>();
        Set<String> named = new LinkedHashSet<>();
        aEntry.codelistIds.forEach((id, sv) ->
        {
            String value = sv != null ? sv : aPairs.get(id);
            if (value == null)
            {
                out.add(id);
            }
            else
            {
                out.add(value + " (" + id + ")");
                named.add(value);
            }
        });
        for (String sv : aEntry.unpairedSubmissionValues)
        {
            if (!named.contains(sv))
            {
                out.add(sv);
            }
        }
        return out;
    }


    /**
     * {@code --TERM} stands for every in-scope dataset variable {@code XXTERM} whose prefix
     * {@code XX} is an in-scope dataset (REST review #7: by suffix and length alone,
     * {@code --ENDTC} listed {@code RFENDTC} — DM's reference date, not a domain's
     * {@code --ENDTC}).
     *
     * @param aInScopeDatasets
     *            the in-scope dataset names, upper-cased
     */
    static List<String> concreteOf(String aClassName, Collection<String> aDatasetNames,
            Set<String> aInScopeDatasets)
    {
        String suffix = aClassName.substring(2);
        List<String> out = new ArrayList<>();
        for (String name : aDatasetNames)
        {
            if (name.length() == suffix.length() + 2 && name.endsWith(suffix)
                    && !name.startsWith("--")
                    && aInScopeDatasets.contains(name.substring(0, 2).toUpperCase(Locale.ROOT)))
            {
                out.add(name);
            }
        }
        return out;
    }


    private static void collect(MetadataStore aStore, StoredProduct aProduct, Set<String> aAdmitted,
            Map<String, Entry> aEntries)
    {
        // the store serves the datasets an IG files, each with its stored records (the class that
        // files it, the store's one IG -> model link, the data structure it names; an ADaM IG's
        // structures when it files no dataset); this class only lists their details
        for (CatalogueDataset d : new StoreCatalogue(aStore).datasets(aProduct))
        {
            if (!aAdmitted.contains(d.name()))
            {
                continue;
            }
            for (StoredVariable v : d.variables())
            {
                add(aEntries, v, false, d.name(), d.productKey());
            }
            StoredClass owner = d.owner();
            if (owner != null)
            {
                String className = owner.name() == null ? d.name() : owner.name();
                for (StoredVariable v : d.classVariables())
                {
                    add(aEntries, v, true, className, d.productKey());
                }
                StoredProduct model = d.model();
                if (model != null)
                {
                    for (StoredVariable v : d.modelClassVariables())
                    {
                        add(aEntries, v, true, className, model.key());
                    }
                }
            }
            for (StoredVariable v : d.structureVariables())
            {
                add(aEntries, v, false, d.name(), d.productKey());
            }
        }
    }


    private static void add(Map<String, Entry> aEntries, StoredVariable aVariable,
            boolean aClassLevel, String aDataset, String aProduct)
    {
        String name = aVariable.name();
        if (name == null || name.isBlank())
        {
            return;
        }
        Entry e = aEntries.computeIfAbsent(name, n -> new Entry(n, aClassLevel));
        if (e.label == null)
        {
            e.label = aVariable.label();
        }
        if (e.type == null)
        {
            e.type = aVariable.simpleDatatype();
        }
        if (e.core == null)
        {
            e.core = aVariable.core();
        }
        if (e.role == null)
        {
            e.role = aVariable.role();
        }
        addCodelists(e, aVariable.codelistSubmissionValues(), aVariable.codelistIds());
        e.datasets.add(aDataset);
        e.products.add(aProduct);
    }


    /**
     * Records a variable's codelists on its entry: the two lists pair by position when they are of
     * equal length; otherwise the ids are recorded unpaired and the submission values apart.
     */
    private static void addCodelists(Entry aEntry, @Nullable List<String> aSubmissionValues,
            @Nullable List<String> aIds)
    {
        List<String> ids = aIds == null ? List.of() : aIds;
        List<String> svs = aSubmissionValues == null ? List.of() : aSubmissionValues;
        boolean paired = ids.size() == svs.size();
        for (int i = 0; i < ids.size(); i++)
        {
            String id = ids.get(i);
            String sv = paired ? svs.get(i) : null;
            if (sv == null)
            {
                aEntry.codelistIds.putIfAbsent(id, null);
            }
            else if (aEntry.codelistIds.get(id) == null)
            {
                aEntry.codelistIds.put(id, sv);
            }
        }
        if (!paired)
        {
            aEntry.unpairedSubmissionValues.addAll(svs);
        }
    }

    private static final class Entry
    {

        final String name;

        final boolean classLevel;

        @Nullable
        String label;

        @Nullable
        String type;

        @Nullable
        String core;

        @Nullable
        String role;

        /** Codelist id to the submission value it pairs with, {@code null} while unpaired. */
        final SequencedMap<String, @Nullable String> codelistIds = new LinkedHashMap<>();

        final SequencedSet<String> unpairedSubmissionValues = new LinkedHashSet<>();

        final SequencedSet<String> datasets = new LinkedHashSet<>();

        final SequencedSet<String> products = new LinkedHashSet<>();

        Entry(String aName, boolean aClassLevel)
        {
            name = aName;
            classLevel = aClassLevel;
        }
    }
}
