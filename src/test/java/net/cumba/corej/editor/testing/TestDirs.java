package net.cumba.corej.editor.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Where the tests' per-JVM scratch directories go: {@code <basedir>/target/test-cwd}, resolved from
 * the {@code projectBasedir} system property that Surefire and the Pitest minions both pass, so
 * {@code mvn clean} wipes them. They must not hang off the working directory: Surefire runs in
 * {@code target/test-cwd}, but the Pitest minions and an IDE run in the module directory, and a
 * directory created there lands in the checkout. Without the property (an IDE run that does not set
 * it) they go to the JVM temp directory, never the working directory.
 */
public final class TestDirs
{

    private TestDirs()
    {
    }


    /**
     * The parent of the scratch directories, created when absent.
     *
     * @return {@code <basedir>/target/test-cwd}, or the JVM temp directory without
     *         {@code projectBasedir}
     * @throws IOException
     *             when the directory cannot be created
     */
    public static Path parent() throws IOException
    {
        String basedir = System.getProperty("projectBasedir");
        Path dir = basedir == null || basedir.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir"))
                : Path.of(basedir, "target", "test-cwd");
        return Files.createDirectories(dir.toAbsolutePath());
    }


    /**
     * A new scratch directory under {@link #parent()}.
     *
     * @param aPrefix
     *            the directory name's prefix
     * @return the new directory
     * @throws IOException
     *             when it cannot be created
     */
    public static Path create(String aPrefix) throws IOException
    {
        return Files.createTempDirectory(parent(), aPrefix);
    }
}
