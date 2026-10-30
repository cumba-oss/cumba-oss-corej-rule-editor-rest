package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.cumba.corej.authoring.RuleInsight.ScopeEntry;
import net.cumba.corej.authoring.RuleInsight.ScopeUniverse;
import net.cumba.corej.core.metadata.store.MetadataStore;
import net.cumba.corej.core.metadata.store.Presence;
import net.cumba.corej.core.metadata.store.StoreManifest;
import net.cumba.corej.core.metadata.store.StoredClass;
import net.cumba.corej.core.metadata.store.StoredCtPackage;
import net.cumba.corej.core.metadata.store.StoredDataStructure;
import net.cumba.corej.core.metadata.store.StoredDataset;
import net.cumba.corej.core.metadata.store.StoredProduct;
import net.cumba.corej.core.metadata.store.StoredVariable;
import net.cumba.corej.core.metadata.store.StoredVariableSet;
import org.junit.jupiter.api.Test;

/**
 * The catalogue reads the details of every dataset the universe admits from the store (§5.4, O6):
 * the dataset's own variables, its class's, the model class's ({@code --} forms, found through the
 * product's {@code modelHref}), the variable sets of its data structure, and an ADaM product's data
 * structures when the product has no datasets — over a small store of records, no file.
 */
class VariableCatalogueTest
{

    static final String IG = "standards/ig/1-0";

    static final String MODEL = "models/model/1-0";

    static final String ADAM = "standards/adam/1-0";

    static final String DIRECT = "standards/direct/1-0";

    /** A store answering {@link #product} from a map; nothing else is asked of it. */
    record MapStore(Map<String, StoredProduct> products) implements MetadataStore
    {

        @Override
        public Optional<StoredProduct> product(String aKey)
        {
            return Optional.ofNullable(products.get(aKey));
        }


        @Override
        public Optional<StoredCtPackage> ctPackage(String aId)
        {
            throw new UnsupportedOperationException(aId);
        }


        @Override
        public List<String> publishedCtPackages()
        {
            throw new UnsupportedOperationException();
        }


        @Override
        public Presence presence(String aCtPackageId)
        {
            throw new UnsupportedOperationException(aCtPackageId);
        }


        @Override
        public List<String> productCatalogue()
        {
            throw new UnsupportedOperationException();
        }


        @Override
        public StoreManifest manifest()
        {
            throw new UnsupportedOperationException();
        }


        @Override
        public void close()
        {
            // nothing held
        }
    }

    static StoredVariable var(String aName, String aLabel, String aType)
    {
        return StoredVariable.builder().name(aName).label(aLabel).simpleDatatype(aType).build();
    }


    static StoredDataset dataset(String aName, String aStructure, StoredVariable... aVariables)
    {
        return new StoredDataset(aName, aName + " label", "1", aStructure, List.of(aVariables),
                null, null);
    }


    static StoredClass cls(String aName, List<StoredVariable> aClassVariables,
            StoredDataset... aDatasets)
    {
        return new StoredClass(aName, aName, "1", aClassVariables, List.of(aDatasets), null,
                List.of(), List.of(), List.of());
    }


    static StoredDataStructure structure(String aName, StoredVariable... aVariables)
    {
        return new StoredDataStructure(aName, aName, "1", null, null,
                List.of(new StoredVariableSet("set", "set", "1", List.of(aVariables), null)), null);
    }


    static StoredProduct product(String aKey, String aModelHref, List<StoredClass> aClasses,
            List<StoredDataset> aDatasets, List<StoredDataStructure> aStructures)
    {
        return new StoredProduct(aKey, aKey, aKey, "1", aModelHref, null, null, null, null,
                aClasses, aDatasets, aStructures, List.of());
    }


    static MapStore store()
    {
        StoredVariable aeterm = StoredVariable.builder().name("AETERM").label("Reported Term")
                .simpleDatatype("Char").core("Req").role("Topic")
                .codelistSubmissionValues(List.of("TERMS")).codelistIds(List.of("C1")).build();
        StoredProduct ig = product(IG, "/mdr/model/1-0",
                List.of(cls("Events", List.of(var("--CLS", "Class Variable", "Char")),
                        dataset("AE", null, aeterm),
                        dataset("OUT", null, var("OUTV", "Out", "Num"))),
                        // a class without a name: its datasets' class variables name the dataset
                        cls(null, List.of(var("--NUL", "Nameless Class Variable", "Num")),
                                dataset("XX", null, var("XXV", "XX Variable", "Num")))),
                // product-level datasets, one outside every class; nameless ones are skipped
                List.of(dataset(null, null, var("NULLV", "Nameless", "Char")),
                        dataset(" ", null, var("BLANKV", "Blank", "Char")),
                        dataset("TOP", "bds", var("TOPV", "Top Variable", "Char"))),
                List.of(structure("OTHER", var("OTHERV", "Other Structure", "Char")),
                        structure("BDS", var("BDSV", "BDS Variable", "Num"))));
        StoredProduct model = product(MODEL, null,
                List.of(cls("Interventions", List.of(var("--TRT", "Treatment", "Char"))),
                        cls("Events", List.of(var("--TERM", "Reported Term (model)", "Char")))),
                List.of(), List.of());
        // an ADaM product: no datasets, its data structures are the datasets
        StoredProduct adam = product(ADAM, null, List.of(), List.of(),
                List.of(structure(null, var("NOPE", "Nameless Structure", "Char")),
                        structure("ADSL", var("TRTP", "Planned Treatment", "Char"))));
        // a model reference that already is a store key
        StoredProduct direct = product(DIRECT, MODEL,
                List.of(cls("Events", List.of(), dataset("CM", null, var("CMTRT", "CM", "Char")))),
                List.of(), List.of());
        return new MapStore(Map.of(IG, ig, MODEL, model, ADAM, adam, DIRECT, direct));
    }


    static ScopeEntry in(String aProduct, String aDataset)
    {
        return new ScopeEntry(aProduct, aDataset, null, null, true, null);
    }


    static Analysis.Variable variable(String aName, String aLabel, String aType, String aDataset,
            String aProduct, boolean aClassLevel, List<String> aConcrete)
    {
        return new Analysis.Variable(aName, aLabel, aType, null, null, List.of(), List.of(aDataset),
                List.of(aProduct), aClassLevel, aConcrete);
    }


    @Test
    void everyAdmittedDatasetBringsItsOwnItsClassesItsModelsAndItsStructuresVariables()
    {
        ScopeUniverse universe = new ScopeUniverse(
                List.of(in(IG, "TOP"), in(IG, "AE"), in(IG, "XX"),
                        new ScopeEntry(IG, "OUT", "EVENTS", null, false, "not in scope"),
                        in(ADAM, "ADSL")),
                List.of("AETERM", "--TERM", "ZZONLY", "--ONLY"), List.of());
        List<Analysis.Variable> catalogue = VariableCatalogue.build(store(), universe);
        assertEquals(List.of(
                // TOP: a product-level dataset (no class), its structure matched ignoring case
                variable("TOPV", "Top Variable", "Char", "TOP", IG, false, List.of()),
                variable("BDSV", "BDS Variable", "Num", "TOP", IG, false, List.of()),
                // AE: its own, its class's (under the class name) and the model class's
                new Analysis.Variable("AETERM", "Reported Term", "Char", "Req", "Topic",
                        List.of("TERMS", "C1"), List.of("AE"), List.of(IG), false, List.of()),
                variable("--CLS", "Class Variable", "Char", "Events", IG, true, List.of()),
                variable("--TERM", "Reported Term (model)", "Char", "Events", MODEL, true,
                        List.of("AETERM")),
                // XX: a nameless class names its class variables by the dataset
                variable("XXV", "XX Variable", "Num", "XX", IG, false, List.of()),
                variable("--NUL", "Nameless Class Variable", "Num", "XX", IG, true, List.of()),
                // ADaM: the admitted structure, the nameless one never
                variable("TRTP", "Planned Treatment", "Char", "ADSL", ADAM, false, List.of()),
                // the universe's names the store has no detail for, a -- one class-level; ZZ is
                // no in-scope dataset, so --ONLY stands for nothing
                new Analysis.Variable("ZZONLY", null, null, null, null, List.of(), List.of(),
                        List.of(), false, List.of()),
                new Analysis.Variable("--ONLY", null, null, null, null, List.of(), List.of(),
                        List.of(), true, List.of())),
                catalogue);
    }


    @Test
    void aModelReferenceThatIsAStoreKeyIsReadAsIs()
    {
        ScopeUniverse universe = new ScopeUniverse(List.of(in(DIRECT, "CM")), List.of(), List.of());
        assertEquals(List.of(variable("CMTRT", "CM", "Char", "CM", DIRECT, false, List.of()),
                variable("--TERM", "Reported Term (model)", "Char", "Events", MODEL, true,
                        List.of())),
                VariableCatalogue.build(store(), universe));
    }
}
