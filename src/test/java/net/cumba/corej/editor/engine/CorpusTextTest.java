package net.cumba.corej.editor.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.util.Map;
import net.cumba.corej.editor.testing.MapSource;
import org.junit.jupiter.api.Test;

/** The corpus's declared rule-language level (PLAN-rule-authoring-api §3.2). */
class CorpusTextTest
{

    @Test
    void theLanguageLevelIsTheFilesNumberAndNoneWithoutOne() throws IOException
    {
        assertEquals(3,
                CorpusText.languageLevel(new MapSource(Map.of(CorpusText.LANGUAGE_LEVEL, " 3\n"))));
        assertNull(CorpusText.languageLevel(new MapSource(Map.of())),
                "a branch predating the level file declares none");
        assertNull(CorpusText.languageLevel(new MapSource(Map.of(CorpusText.LANGUAGE_LEVEL, "\n"))),
                "an empty file declares none");
        assertNull(
                CorpusText.languageLevel(new MapSource(Map.of(CorpusText.LANGUAGE_LEVEL, "two\n"))),
                "a malformed file reads as none");
    }
}
