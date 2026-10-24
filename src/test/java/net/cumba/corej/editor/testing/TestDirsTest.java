package net.cumba.corej.editor.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The scratch directories land under {@code <basedir>/target}, whatever the working directory: the
 * Pitest minions run in the module directory, where a directory relative to the working directory
 * would land in the checkout.
 */
class TestDirsTest
{

    @Test
    void scratchDirectoriesLandUnderTheModulesTargetDirectory() throws IOException
    {
        String basedir = System.getProperty("projectBasedir");
        assertNotNull(basedir, "Surefire and the Pitest minions pass -DprojectBasedir");
        Path target = Path.of(basedir, "target").toAbsolutePath();

        Path dir = TestDirs.create("test-dirs-");

        assertTrue(Files.isDirectory(dir), "the directory is created");
        assertEquals(target.resolve("test-cwd"), dir.getParent(),
                "a scratch directory belongs under <basedir>/target/test-cwd");
        Files.delete(dir);
    }
}
