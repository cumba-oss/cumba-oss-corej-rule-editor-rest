package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.cumba.corej.authoring.PackageStandardsMap;
import net.cumba.corej.core.model.StandardRef;
import net.cumba.corej.editor.testing.PackageFixtures;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.junit.jupiter.api.Test;

/**
 * PLAN-feature-rule-editor-packaging PK-C4 / RV-Q42-Q43 M4: the structured edit of
 * {@code package-standards.json} keeps the house format — the corpus's own file prints back byte
 * for byte, a no-op is the same text, an edit changes only its entry's lines — keeps {@code _about}
 * / {@code _note} and the key order, and refuses what the packaging cannot load.
 */
class PackageStandardsFileTest
{

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The corpus's file (the fixture holds a verbatim copy). */
    private static String corpus()
    {
        return PackageFixtures.fixture().get(PackageFixtures.STANDARDS);
    }


    private static Map<String, List<String>> adamigCompanions()
    {
        Map<String, List<String>> c = new LinkedHashMap<>();
        c.put("1-0", List.of("sdtmig/3-1-2"));
        c.put("1-1", List.of("sdtmig/3-2"));
        c.put("1-2", List.of("sdtmig/3-3"));
        c.put("1-3", List.of("sdtmig/3-4"));
        return c;
    }


    @Test
    void theCorpusFilePrintsBackByteForByte() throws IOException
    {
        String text = corpus();
        assertEquals(text, PackageStandardsFile.print(JSON.readTree(text)));
    }


    @Test
    void aNoOpIsTheSameTextWhateverItsFormat() throws IOException
    {
        PackageStandardsFile.Edited same = PackageStandardsFile.withEntry(corpus(), "ADaMIG",
                List.of("adam/adamig-{version}"), adamigCompanions());
        assertFalse(same.changed());
        assertEquals(corpus(), same.text());
        // a hand-formatted file that is not in the house format is left as it is, too
        String compact = RemoteRepo.INITIAL_FILES.get(PackageFixtures.STANDARDS);
        PackageStandardsFile.Edited untouched = PackageStandardsFile.withEntry(compact, "SDTMIG",
                List.of("sdtmig/{version}"), Map.of());
        assertFalse(untouched.changed());
        assertEquals(compact, untouched.text());
    }


    @Test
    void anEditChangesOnlyItsEntrysLinesAndKeepsTheNote() throws IOException
    {
        String older = PackageFixtures.olderStandards(corpus());
        PackageStandardsFile.Edited readded = PackageStandardsFile.withEntry(older, "ADaMIG",
                List.of("adam/adamig-{version}"), adamigCompanions());
        assertTrue(readded.changed());
        assertEquals(corpus(), readded.text(), "the row and the comma before it, nothing else");

        PackageStandardsFile.Edited dropped = PackageStandardsFile.withEntry(corpus(), "ADaMIG",
                List.of("adam/adamig-{version}"), Map.of());
        PackageStandardsFile.Entry adamig = PackageStandardsFile.entries(dropped.text())
                .get("ADaMIG");
        assertEquals(Map.of(), adamig.companionByVersion(), "an empty table removes the key");
        assertTrue(adamig.note().startsWith("companionByVersion is the table"), adamig.note());
        assertFalse(dropped.text().contains("\"1-3\": [\"sdtmig/3-4\"]"));
        assertTrue(dropped.text().contains("\"_about\": [\n    \"Which CDISC Library"));
        assertEquals(List.copyOf(PackageStandardsFile.entries(corpus()).keySet()),
                List.copyOf(PackageStandardsFile.entries(dropped.text()).keySet()),
                "the key order is kept");
    }


    @Test
    void aNewStandardIsAppendedAndLoads() throws IOException
    {
        PackageStandardsFile.Edited added = PackageStandardsFile.withEntry(corpus(), "SDTMIG-AP",
                List.of("sdtmig/ap-{version}"), Map.of());
        String tail = "    }\n  }\n}\n";
        assertEquals(corpus().substring(0, corpus().length() - tail.length()) + "    },\n"
                + "    \"SDTMIG-AP\": {\n      \"primary\": [\"sdtmig/ap-{version}\"]\n    }\n  }\n}\n",
                added.text());
        assertEquals(List.of(new StandardRef("sdtmig/ap-1-0", StandardRef.Role.PRIMARY)),
                PackageStandardsMap.parse(added.text(), "test").forPackage("SDTMIG-AP", "1.0"));
    }


    @Test
    void aBranchWithoutTheFileGetsOneHoldingOnlyTheEntry() throws IOException
    {
        PackageStandardsFile.Edited created = PackageStandardsFile.withEntry(null, "SDTMIG",
                List.of("sdtmig/{version}"), Map.of());
        assertTrue(created.changed());
        assertEquals(
                "{\n  \"standards\": {\n    \"SDTMIG\": {\n"
                        + "      \"primary\": [\"sdtmig/{version}\"]\n    }\n  }\n}\n",
                created.text());
    }


    @Test
    void theEntriesAreReadInFileOrderWithoutCommentKeys() throws IOException
    {
        Map<String, PackageStandardsFile.Entry> entries = PackageStandardsFile.entries(corpus());
        assertEquals("SDTMIG", entries.keySet().iterator().next());
        assertEquals(List.of("1-0", "1-1", "1-2", "1-3"),
                List.copyOf(entries.get("ADaMIG").companionByVersion().keySet()));
        assertNull(entries.get("SDTMIG").note());
        assertTrue(entries.keySet().stream().noneMatch(k -> k.startsWith("_")));
    }


    @Test
    void whatThePackagingCannotLoadIsRefused()
    {
        assertTrue(PackageStandardsFile.problems("SDTMIG", List.of("sdtmig/{version}"), Map.of())
                .isEmpty());
        assertTrue(PackageStandardsFile.problems("TIG-ADAM", List.of("tig/{version}/adam"),
                Map.of("1-0", List.of("tig/{version}/sdtm"))).isEmpty());
        assertEquals(1,
                PackageStandardsFile.problems("_about", List.of("sdtmig/x"), Map.of()).size());
        assertEquals(1, PackageStandardsFile.problems("SDTMIG", List.of(), Map.of()).size());
        assertEquals(1, PackageStandardsFile
                .problems("SDTMIG", List.of("sdtmig-{version}"), Map.of()).size(),
                "the flat form resolves to nothing: the slash form only");
        assertEquals(1,
                PackageStandardsFile.problems("SDTMIG", List.of("sdtmig/\"x"), Map.of()).size());
        assertEquals(1, PackageStandardsFile.problems("ADaMIG", List.of("adam/adamig-{version}"),
                Map.of("1.3", List.of("sdtmig/3-4"))).size(), "a version key in dash form");
        assertEquals(1, PackageStandardsFile
                .problems("ADaMIG", List.of("adam/adamig-{version}"), Map.of("1-3", List.of()))
                .size());
        assertThrows(IOException.class, () -> PackageStandardsFile.entries("["));
        assertThrows(IOException.class, () -> PackageStandardsFile.entries("{}"));
        assertThrows(IOException.class, () -> PackageStandardsFile.withEntry("{\"standards\": []}",
                "SDTMIG", List.of("sdtmig/{version}"), Map.of()));
        assertThrows(IOException.class,
                () -> PackageStandardsFile.withEntry("{\"standards\": {\"SDTMIG\": 1}}", "SDTMIG",
                        List.of("sdtmig/{version}"), Map.of()));
    }
}
