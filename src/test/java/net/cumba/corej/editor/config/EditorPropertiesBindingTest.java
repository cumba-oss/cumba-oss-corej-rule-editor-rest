package net.cumba.corej.editor.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Three scalar properties are bound through their setters alone (DC-ed-9: they have no getter;
 * every read goes through the derived accessor). Spring Boot's JavaBean binder binds a setter-only
 * property; this test is red if that ever stops working.
 */
class EditorPropertiesBindingTest
{

    @Test
    void setterOnlyPropertiesAreBoundAndReadThroughTheirDerivedAccessors()
    {
        MapConfigurationPropertySource source = new MapConfigurationPropertySource(
                Map.of("editor.workspace-root", "/srv/editor/../workspaces",
                        "editor.repository.default-branch", " trunk ",
                        "editor.limits.max-request-bytes", "12345"));

        EditorProperties p = new Binder(source).bind("editor", EditorProperties.class).get();

        assertEquals(Path.of("/srv/workspaces").toAbsolutePath(), p.workspaceRootPath());
        assertEquals(Optional.of("trunk"), p.getRepository().configuredDefaultBranch());
        assertEquals(12345L, p.getLimits().effectiveMaxRequestBytes());
    }


    /**
     * PLAN-bugfix-rule-editor-no-storage-for-readonly 3.6: every documented workspace and
     * shared-store setting binds from the ENVIRONMENT name the deploy repository uses (dots and
     * dashes as underscores, Spring's relaxed binding), and {@code EDITOR_SHARED_STORE_*} does not
     * collide with {@code EDITOR_STORE_*}, which is the metadata-store seeding (RO-F20).
     */
    @Test
    void theWorkspaceAndSharedStoreSettingsBindFromTheirEnvironmentNames()
    {
        Map<String, Object> environment = Map.ofEntries(
                Map.entry("EDITOR_WORKSPACE_MAX_COUNT", "7"),
                Map.entry("EDITOR_WORKSPACE_MAX_BYTES", "123456789012"),
                Map.entry("EDITOR_WORKSPACE_EVICT_IDLE", "PT2H"),
                Map.entry("EDITOR_WORKSPACE_RETENTION_CLEAN", "P2D"),
                Map.entry("EDITOR_WORKSPACE_RETENTION_WITH_WORK", "P14D"),
                Map.entry("EDITOR_WORKSPACE_RETENTION_INTERVAL", "PT3H"),
                Map.entry("EDITOR_SHARED_STORE_MAX_AGE", "PT2M"),
                Map.entry("EDITOR_SHARED_STORE_MIN_FETCH_INTERVAL", "PT45S"),
                Map.entry("EDITOR_SHARED_STORE_REFRESH_INTERVAL", "PT20M"),
                Map.entry("EDITOR_SHARED_STORE_REPROBE_INTERVAL", "PT7M"),
                Map.entry("EDITOR_SHARED_STORE_PROBE_GRACE", "PT40M"),
                Map.entry("EDITOR_SHARED_STORE_SOURCE_IDLE", "PT3H"),
                Map.entry("EDITOR_SHARED_STORE_WARN_PACKS", "300"),
                Map.entry("EDITOR_STORE_SEED_TYPE", "NONE"));
        EditorProperties p = new Binder(
                ConfigurationPropertySources.from(new SystemEnvironmentPropertySource(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)))
                                .bind("editor", EditorProperties.class).get();

        EditorProperties.Workspace w = p.getWorkspace();
        assertEquals(7, w.getMaxCount());
        assertEquals(123456789012L, w.getMaxBytes());
        assertEquals(Duration.ofHours(2), w.getEvictIdle());
        assertEquals(Duration.ofDays(2), w.getRetentionClean());
        assertEquals(Duration.ofDays(14), w.getRetentionWithWork());
        assertEquals(Duration.ofHours(3), w.getRetentionInterval());
        assertNull(w.getRetentionDays(), "the deprecated alias stays unset");
        EditorProperties.SharedStoreSettings s = p.getSharedStore();
        assertEquals(Duration.ofMinutes(2), s.getMaxAge());
        assertEquals(Duration.ofSeconds(45), s.getMinFetchInterval());
        assertEquals(Duration.ofMinutes(20), s.getRefreshInterval());
        assertEquals(Duration.ofMinutes(7), s.getReprobeInterval());
        assertEquals(Duration.ofMinutes(40), s.getProbeGrace());
        assertEquals(Duration.ofHours(3), s.getSourceIdle());
        assertEquals(300, s.getWarnPacks());
        // the metadata-store seeding is its own namespace, bound from its own names
        assertEquals(EditorProperties.SeedType.NONE, p.getStore().getSeed().getType());
    }


    @Test
    void theDeprecatedRetentionDaysBindsAndIsTheCleanRetention()
    {
        EditorProperties p = new Binder(
                new MapConfigurationPropertySource(Map.of("editor.workspace.retention-days", "30")))
                        .bind("editor", EditorProperties.class).get();
        assertEquals(30, p.getWorkspace().getRetentionDays());
        assertEquals(Duration.ofDays(30), p.getWorkspace().getRetentionClean());
        assertEquals(Duration.ofDays(7), p.getWorkspace().getRetentionWithWork(),
                "the retention of unsaved work is not what the old key meant");
    }
}
