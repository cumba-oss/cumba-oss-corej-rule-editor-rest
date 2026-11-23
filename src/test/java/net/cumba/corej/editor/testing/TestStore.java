package net.cumba.corej.editor.testing;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import net.cumba.cdisc.metadata.store.MetadataStoreWriter;
import net.cumba.cdisc.metadata.store.StoreProvenance;
import net.cumba.cdisc.metadata.store.StoredClass;
import net.cumba.cdisc.metadata.store.StoredCodelist;
import net.cumba.cdisc.metadata.store.StoredCodetables;
import net.cumba.cdisc.metadata.store.StoredCtPackage;
import net.cumba.cdisc.metadata.store.StoredDataStructure;
import net.cumba.cdisc.metadata.store.StoredDataset;
import net.cumba.cdisc.metadata.store.StoredProduct;
import net.cumba.cdisc.metadata.store.StoredReferenceLists;
import net.cumba.cdisc.metadata.store.StoredTerm;
import net.cumba.cdisc.metadata.store.StoredVariable;
import net.cumba.cdisc.metadata.store.StoredVariableSet;
import net.cumba.cdisc.metadata.store.seed.StoreErrata;
import net.cumba.cdisc.metadata.store.seed.StoreReferenceLists;
import org.jspecify.annotations.Nullable;

/**
 * A miniature metadata store at the engine's format, written with the engine's own writer: SDTMIG
 * 3.4 with AE (Events), TS (Trial Design), DM (Special Purpose) and SUPPQUAL (Relationship) and
 * their variables, the SDTM 2.0 model with the Events class variables in {@code --} form, ADaMIG
 * 1.3 with the ADSL (its treatment variable in the Library's {@code TRTxxP} template spelling) and
 * BDS data structures, and one CT package holding the SEX codelist. ⛔ Fixture data, never CDISC
 * Library content from the pickle or the web API.
 */
public final class TestStore
{

    public static final String IG_KEY = "standards/sdtmig/3-4";

    public static final String MODEL_KEY = "models/sdtm/2-0";

    /** ADaMIG 1.3: no datasets, only the ADSL and BDS data structures (as the real product). */
    public static final String ADAM_KEY = "standards/adam/adamig-1-3";

    public static final String CT_PACKAGE = "sdtmct-2024-03-29";

    public static final String SEX_CODELIST = "C66731";

    private static Path written;

    private TestStore()
    {
    }


    /** The store file, written once per JVM under {@link TestDirs#parent()}. */
    public static synchronized Path file() throws IOException
    {
        if (written == null)
        {
            Path dir = TestDirs.create("test-store-");
            Path file = dir.resolve("metadata-store.zip");
            write(file);
            written = file;
        }
        return written;
    }


    /**
     * Writes the fixture store to {@code aFile} with the provenance reference {@code TestStore}.
     *
     * @throws IOException
     *             when the file cannot be written
     */
    public static void write(Path aFile) throws IOException
    {
        write(aFile, "TestStore");
    }

    /**
     * A reference-lists part (PLAN-feature-store-iso3166-countries): any seeded part with this
     * build's {@code store-reference-lists} line reads as current, so start-up leaves the store
     * alone on its account, as for a store this build seeded.
     */
    public static final StoredReferenceLists CURRENT_LISTS = StoredReferenceLists.seeded(List
            .of(new StoredReferenceLists.Entry(StoredReferenceLists.ISO3166_1_ALPHA3, "ISO 3166-1",
                    "alpha-3", "cldr-49", "TestStore", "Unicode-3.0", List.of("USA"))));

    /** This build's reference-lists provenance line for {@link #CURRENT_LISTS}. */
    public static final StoreProvenance CURRENT_LISTS_LINE = new StoreProvenance(
            StoreReferenceLists.PROVENANCE_SOURCE,
            StoreReferenceLists.shippedDigest() + " lists:ISO3166-1-ALPHA3@cldr-49", "");

    private static void withCurrentReferenceLists(MetadataStoreWriter aWriter)
    {
        aWriter.referenceLists(CURRENT_LISTS).addProvenance(CURRENT_LISTS_LINE);
    }


    /**
     * The same store with {@code aRef} as its provenance reference — tells two seeds apart
     * ({@code manifest().provenance().get(0).ref()}) — corrected under this build's errata
     * register, as every seed records it (R-N19 N19-M1).
     */
    public static void write(Path aFile, String aRef) throws IOException
    {
        writeUnderErrata(aFile, aRef, StoreErrata.shippedDigest());
    }


    /**
     * The same store recording {@code aErrata} as the errata register it was corrected under (the
     * provenance line {@code errata-register} every seed appends), or none when {@code null}.
     */
    public static void writeUnderErrata(Path aFile, String aRef, @Nullable String aErrata)
        throws IOException
    {
        MetadataStoreWriter writer = new MetadataStoreWriter().addProduct(ig()).addProduct(model())
                .addProduct(adam()).addCtPackage(ct()).publishedCtPackages(List.of(CT_PACKAGE))
                .productCatalogue(List.of(IG_KEY, MODEL_KEY, ADAM_KEY))
                .addProvenance(new StoreProvenance("fixture", aRef, "2026-10-06T00:00:00Z"));
        withCurrentReferenceLists(writer);
        if (aErrata != null)
        {
            writer.addProvenance(new StoreProvenance("errata-register", aErrata, ""));
        }
        writer.write(aFile);
    }


    /**
     * The same store, under this build's errata register, with {@code aLists} as its
     * reference-lists part and {@code aLine} as its {@code store-reference-lists} provenance line
     * (none when {@code null}) — PLAN-feature-store-iso3166-countries LOW-3.
     */
    public static void writeUnderReferenceLists(Path aFile, String aRef,
            StoredReferenceLists aLists, @Nullable StoreProvenance aLine)
        throws IOException
    {
        MetadataStoreWriter writer = new MetadataStoreWriter().addProduct(ig()).addProduct(model())
                .addProduct(adam()).addCtPackage(ct()).publishedCtPackages(List.of(CT_PACKAGE))
                .productCatalogue(List.of(IG_KEY, MODEL_KEY, ADAM_KEY))
                .addProvenance(new StoreProvenance("fixture", aRef, "2026-10-06T00:00:00Z"))
                .referenceLists(aLists);
        if (aLine != null)
        {
            writer.addProvenance(aLine);
        }
        writer.addProvenance(
                new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""));
        writer.write(aFile);
    }


    /**
     * The same store holding the IG only (with the CT package), under this build's errata register:
     * a seed whose source no longer offers the model and ADaMIG (SL-C13).
     */
    public static void writeIgOnly(Path aFile, String aRef) throws IOException
    {
        new MetadataStoreWriter().addProduct(ig()).addCtPackage(ct())
                .publishedCtPackages(List.of(CT_PACKAGE)).productCatalogue(List.of(IG_KEY))
                .addProvenance(new StoreProvenance("fixture", aRef, "2026-10-06T00:00:00Z"))
                .referenceLists(CURRENT_LISTS).addProvenance(CURRENT_LISTS_LINE)
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(aFile);
    }


    /**
     * A store holding the SDTM model only (with the CT package), under this build's errata
     * register: a seed whose source no longer offers the IG of {@link #writeIgOnly} (O21 L7, a loss
     * at a count of 1).
     */
    public static void writeModelOnly(Path aFile, String aRef) throws IOException
    {
        new MetadataStoreWriter().addProduct(model()).addCtPackage(ct())
                .publishedCtPackages(List.of(CT_PACKAGE)).productCatalogue(List.of(MODEL_KEY))
                .addProvenance(new StoreProvenance("fixture", aRef, "2026-10-06T00:00:00Z"))
                .referenceLists(CURRENT_LISTS).addProvenance(CURRENT_LISTS_LINE)
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(aFile);
    }


    /** The same store with {@code aCodetables} as its codetables part (G-350). */
    public static void writeWithCodetables(Path aFile, StoredCodetables aCodetables)
        throws IOException
    {
        new MetadataStoreWriter().addProduct(ig()).addProduct(model()).addProduct(adam())
                .addCtPackage(ct()).publishedCtPackages(List.of(CT_PACKAGE))
                .productCatalogue(List.of(IG_KEY, MODEL_KEY, ADAM_KEY))
                .addProvenance(new StoreProvenance("fixture", "TestStore", "2026-10-06T00:00:00Z"))
                .referenceLists(CURRENT_LISTS).addProvenance(CURRENT_LISTS_LINE)
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .codetables(aCodetables).write(aFile);
    }


    /**
     * {@code PLAN-engine-corpus-unowned-gaps} UG-4: a store whose codetables part a NEWER build's
     * reader wrote ({@code readerRevision} {@code aRevision}) — written seeded, then the part's
     * bytes and their manifest hash replaced, as the store module's compatibility test does.
     *
     * @param aFile
     *            the target
     * @param aRevision
     *            the part's reader revision, above this build's
     * @throws IOException
     *             on a write failure
     */
    public static void writeWithNewerCodetables(Path aFile, int aRevision) throws IOException
    {
        writeWithCodetables(aFile, net.cumba.cdisc.metadata.store.CodetableFixtures.seeded());
        byte[] part = ("{\"readerRevision\":" + aRevision + "}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.util.Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(aFile.toFile()))
        {
            for (java.util.Enumeration<? extends java.util.zip.ZipEntry> e = zip.entries(); e
                    .hasMoreElements();)
            {
                java.util.zip.ZipEntry entry = e.nextElement();
                entries.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
            }
        }
        entries.put("ct/codetables.json", part);
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode manifest = (com.fasterxml.jackson.databind.node.ObjectNode) mapper
                .readTree(entries.get("manifest.json"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.get("partHashes"))
                .put("ct/codetables.json", sha256(part));
        entries.put("manifest.json", mapper.writeValueAsBytes(manifest));
        try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(aFile);
                java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out))
        {
            for (java.util.Map.Entry<String, byte[]> entry : entries.entrySet())
            {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
    }


    private static String sha256(byte[] aBytes)
    {
        try
        {
            return java.util.HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(aBytes));
        }
        catch (java.security.NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }


    /**
     * The same store with the SEX codelist in each of {@code aCtPackages} (all published) instead
     * of the one {@link #CT_PACKAGE} — for orderings across CT packages and standards.
     */
    public static void writeWithCtPackages(Path aFile, List<String> aCtPackages) throws IOException
    {
        MetadataStoreWriter w = new MetadataStoreWriter().addProduct(ig()).addProduct(model())
                .addProduct(adam());
        for (String id : aCtPackages)
        {
            w.addCtPackage(new StoredCtPackage(id, ct().codelists()));
        }
        w.publishedCtPackages(aCtPackages).productCatalogue(List.of(IG_KEY, MODEL_KEY, ADAM_KEY))
                .addProvenance(new StoreProvenance("fixture", "TestStore", "2026-10-06T00:00:00Z"))
                .write(aFile);
    }


    static StoredVariable var(String aName, String aLabel, String aCore, String aRole, String aType)
    {
        return StoredVariable.builder().name(aName).label(aLabel).core(aCore).role(aRole)
                .simpleDatatype(aType).build();
    }


    static StoredProduct ig()
    {
        StoredDataset ae = new StoredDataset("AE", "Adverse Events", "1", null, List.of(
                var("STUDYID", "Study Identifier", "Req", "Identifier", "Char"),
                var("DOMAIN", "Domain Abbreviation", "Req", "Identifier", "Char"),
                var("USUBJID", "Unique Subject Identifier", "Req", "Identifier", "Char"),
                var("AESEQ", "Sequence Number", "Req", "Identifier", "Num"),
                var("AETERM", "Reported Term for the Adverse Event", "Req", "Topic", "Char"),
                var("AEDECOD", "Dictionary-Derived Term", "Req", "Synonym Qualifier", "Char"),
                var("AESTDTC", "Start Date/Time of Adverse Event", "Exp", "Timing", "Char")),
                "One record per adverse event per subject", null);
        StoredDataset ts = new StoredDataset("TS", "Trial Summary", "1", null, List.of(
                var("STUDYID", "Study Identifier", "Req", "Identifier", "Char"),
                var("DOMAIN", "Domain Abbreviation", "Req", "Identifier", "Char"),
                var("TSSEQ", "Sequence Number", "Req", "Identifier", "Num"),
                var("TSPARMCD", "Trial Summary Parameter Short Name", "Req", "Topic", "Char"),
                var("TSPARM", "Trial Summary Parameter", "Req", "Synonym Qualifier", "Char"),
                var("TSVAL", "Parameter Value", "Exp", "Record Qualifier", "Char")),
                "One record per trial summary parameter value", null);
        StoredVariable sex = StoredVariable.builder().name("SEX").label("Sex").core("Req")
                .role("Record Qualifier").simpleDatatype("Char")
                .codelistSubmissionValues(List.of("SEX")).codelistIds(List.of(SEX_CODELIST))
                .build();
        StoredDataset dm = new StoredDataset("DM", "Demographics", "1", null,
                List.of(var("STUDYID", "Study Identifier", "Req", "Identifier", "Char"),
                        var("USUBJID", "Unique Subject Identifier", "Req", "Identifier", "Char"),
                        var("RFSTDTC", "Subject Reference Start Date/Time", "Exp",
                                "Record Qualifier", "Char"),
                        sex),
                "One record per subject", null);
        StoredDataset suppqual = new StoredDataset("SUPPQUAL",
                "Supplemental Qualifiers for [domain name]", "1", null,
                List.of(var("STUDYID", "Study Identifier", "Req", "Identifier", "Char"),
                        var("RDOMAIN", "Related Domain Abbreviation", "Req", "Identifier", "Char"),
                        var("USUBJID", "Unique Subject Identifier", "Req", "Identifier", "Char"),
                        var("QNAM", "Qualifier Variable Name", "Req", "Topic", "Char"),
                        var("QVAL", "Data Value", "Req", "Result Qualifier", "Char")),
                "One record per IDVAR, IDVARVAL, and QNAM value per subject", null);
        StoredClass events = new StoredClass("Events", "Events", "1", List.of(), List.of(ae), null,
                List.of(), List.of(), List.of());
        StoredClass relationship = new StoredClass("Relationship", "Relationship", "4", List.of(),
                List.of(suppqual), null, List.of(), List.of(), List.of());
        StoredClass trialDesign = new StoredClass("Trial Design", "Trial Design", "2", List.of(),
                List.of(ts), null, List.of(), List.of(), List.of());
        StoredClass special = new StoredClass("Special Purpose", "Special Purpose", "3", List.of(),
                List.of(dm), null, List.of(), List.of(), List.of());
        return StoredProduct.builder().key(IG_KEY).name("SDTMIG v3.4").label("SDTMIG v3.4")
                .version("3.4").modelHref("/mdr/sdtm/2-0")
                .classes(List.of(events, trialDesign, special, relationship)).datasets(List.of())
                .dataStructures(List.of()).domains(List.of()).build();
    }


    static StoredProduct adam()
    {
        StoredDataStructure adsl = new StoredDataStructure("ADSL", "Subject-Level Analysis Dataset",
                "1", "SUBJECT LEVEL ANALYSIS DATASET", null, List.of(
                        new StoredVariableSet("Identifier", "Identifier", "1",
                                List.of(var("STUDYID", "Study Identifier", "Req", null, "Char"),
                                        var("USUBJID", "Unique Subject Identifier", "Req", null,
                                                "Char")),
                                null),
                        // the Library's template spelling, never a concrete TRT01P
                        new StoredVariableSet(
                                "Treatment", "Treatment", "2", List.of(var("TRTxxP",
                                        "Planned Treatment for Period xx", "Cond", null, "Char")),
                                null)),
                null);
        StoredDataStructure bds = new StoredDataStructure(
                "BDS", "Basic Data Structure", "2", "BASIC DATA STRUCTURE", null, List
                        .of(new StoredVariableSet("Analysis Parameter", "Analysis Parameter", "1",
                                List.of(var("PARAMCD", "Parameter Code", "Req", null, "Char"),
                                        var("AVAL", "Analysis Value", "Cond", null, "Num")),
                                null)),
                null);
        return StoredProduct.builder().key(ADAM_KEY).name("ADaMIG v1.3").label("ADaMIG v1.3")
                .version("1.3").classes(List.of()).datasets(List.of())
                .dataStructures(List.of(adsl, bds)).domains(List.of()).build();
    }


    static StoredProduct model()
    {
        StoredClass events = new StoredClass("Events", "Events", "1",
                List.of(var("--TERM", "Reported Term for the Event", "Req", "Topic", "Char"),
                        var("--DECOD", "Dictionary-Derived Term", "Req", "Synonym Qualifier",
                                "Char"),
                        var("--STDTC", "Start Date/Time of Event", "Exp", "Timing", "Char")),
                List.of(), null, List.of(), List.of(), List.of());
        return StoredProduct.builder().key(MODEL_KEY).name("SDTM v2.0").label("SDTM v2.0")
                .version("2.0").classes(List.of(events)).datasets(List.of())
                .dataStructures(List.of()).domains(List.of()).build();
    }


    static StoredCtPackage ct()
    {
        StoredCodelist sex = new StoredCodelist("SEX", SEX_CODELIST, "Sex", "Sex",
                "The assemblage of physical properties or qualities by which male is"
                        + " distinguished from female.",
                List.of(), Boolean.FALSE,
                List.of(new StoredTerm("F", "C16576", "Female",
                        "A person who belongs to the sex" + " that normally produces ova.",
                        List.of()),
                        new StoredTerm("M", "C20197", "Male",
                                "A person who belongs to the sex"
                                        + " that normally produces sperm.",
                                List.of()),
                        new StoredTerm("U", "C17998", "Unknown", "Not known.", List.of())));
        return new StoredCtPackage(CT_PACKAGE, List.of(sex));
    }
}
