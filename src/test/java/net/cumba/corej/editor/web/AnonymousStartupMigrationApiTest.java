package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import net.cumba.corej.editor.HomeStaysCleanExtension;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.testing.FakeForge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RV-P30 M1: with anonymous mode on, the shared store's first fetch happens while the application
 * STARTS (the anonymous snapshot), before the bean of the one-off migration of pre-store workspaces
 * is built — and a listener registered after that fetch was never told, so the migration never ran
 * on exactly the public instances the plan is about. Here the repository is anonymously readable
 * from the first moment, as on such an instance.
 */
@SpringBootTest
@Import(AnonymousStartupMigrationApiTest.PublicFromTheStart.class)
@ExtendWith(HomeStaysCleanExtension.class)
class AnonymousStartupMigrationApiTest
{

    /** A forge that serves the repository anonymously before the application starts. */
    @TestConfiguration
    static class PublicFromTheStart
    {

        @Bean
        @Primary
        FakeForge fakeForge()
        {
            FakeForge forge = new FakeForge();
            forge.setAnonymousVisibility(ForgeClient.Visibility.PUBLIC);
            return forge;
        }
    }

    private static Path root()
    {
        return ApiTestSupport.root().resolve("workspaces-anon-start");
    }


    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry aRegistry)
    {
        aRegistry.add("editor.repository.url", () -> ApiTestSupport.remote().url());
        aRegistry.add("editor.workspace-root", () -> root().toString());
        aRegistry.add("editor.forge.api-url", () -> "http://127.0.0.1:1/api/v1");
        aRegistry.add("editor.anonymous.enabled", () -> "true");
    }

    @Autowired
    private AnonymousClone anonymous;

    @Autowired
    private SharedStore store;

    @Test
    void theMigrationRunsAlthoughTheStoreWasFetchedBeforeItRegistered() throws Exception
    {
        assertTrue(anonymous.available(),
                "precondition: the start-up fetched the store for the anonymous snapshot");
        assertEquals(1L, store.state().orElseThrow().seq(), "precondition: one fetch, at start");
        // the pass runs in a thread of its own: wait for its marker, bounded
        Path marker = root().resolve(".p30-migrated");
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!Files.exists(marker) && System.nanoTime() < deadline)
        {
            Thread.sleep(20);
        }
        assertTrue(Files.exists(marker), "the one-off migration ran (its marker is written)");
        assertTrue(readMarker(marker).contains("0 deleted, 0 kept"), readMarker(marker));
    }


    private static String readMarker(Path aMarker) throws IOException
    {
        return Files.readString(aMarker);
    }
}
