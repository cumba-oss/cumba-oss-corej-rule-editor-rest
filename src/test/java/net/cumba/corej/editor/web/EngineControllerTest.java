package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import net.cumba.corej.editor.engine.EngineStore;
import net.cumba.corej.editor.testing.TestStore;
import net.cumba.corej.editor.web.dto.Dtos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code GET /api/engine/ct} without the MVC stack: which packages a C-code lookup answers. */
class EngineControllerTest
{

    @TempDir
    Path tmp;

    @Test
    void codelistLookupsAnswerTheNewestPackagesByDateAcrossStandards() throws IOException
    {
        // RS7: package ids were sorted as plain descending strings, so every sendct-* came before
        // every sdtmct-* and adamct-* whatever its date, and the stop-at-three cut-off could
        // answer one standard's packages only
        Path file = tmp.resolve("store.zip");
        TestStore.writeWithCtPackages(file, List.of("sdtmct-2023-12-15", "sdtmct-2025-03-28",
                "sendct-2024-09-27", "adamct-2025-06-27"));
        try (EngineStore store = new EngineStore(file))
        {
            Dtos.CodelistLookup answer = EngineController.lookup(store.store().orElseThrow(),
                    " " + TestStore.SEX_CODELIST + " ", null);
            assertEquals(TestStore.SEX_CODELIST, answer.query());
            assertEquals(List.of("adamct-2025-06-27", "sdtmct-2025-03-28", "sendct-2024-09-27"),
                    answer.hits().stream().map(Dtos.CodelistHit::ctPackage).toList(),
                    "newest by date first, three or more hits, then stop");
        }
    }


    @Test
    void packagesOrderByTheirDateNewestFirstThenByIdAndUndatedOnesLast()
    {
        assertEquals(
                List.of("adamct-2025-06-27", "sendct-2025-06-27", "sdtmct-2025-03-28",
                        "sdtmct-2024-09-27", "aaa-custom", "zzz-custom"),
                EngineController
                        .newestFirst(List.of("sdtmct-2024-09-27", "aaa-custom", "sendct-2025-06-27",
                                "zzz-custom", "sdtmct-2025-03-28", "adamct-2025-06-27")));
        assertTrue(EngineController.newestFirst(List.of()).isEmpty());
    }
}
