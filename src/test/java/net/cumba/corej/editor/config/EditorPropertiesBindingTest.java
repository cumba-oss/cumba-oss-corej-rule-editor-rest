package net.cumba.corej.editor.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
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


    /**
     * Owner 2026-12-04 (Q43 (a)): the anonymous export timeout binds from its environment name
     * beside the anonymous run timeout, and the two stay apart.
     */
    @Test
    void theAnonymousExportTimeoutBindsFromItsEnvironmentName()
    {
        Map<String, Object> environment = Map.of("EDITOR_RUN_ANONYMOUS_EXPORT_TIMEOUT", "PT90S",
                "EDITOR_RUN_ANONYMOUS_TIMEOUT", "PT15S");
        EditorProperties.Run r = new Binder(
                ConfigurationPropertySources.from(new SystemEnvironmentPropertySource(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)))
                                .bind("editor", EditorProperties.class).get().getRun();

        assertEquals(Duration.ofSeconds(90), r.getAnonymousExportTimeout());
        assertEquals(Duration.ofSeconds(15), r.getAnonymousTimeout());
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


    /**
     * PLAN-feature-rule-editor-session-limits P1 (SLM-C5): the five session settings bind from the
     * environment names the compose stacks pass.
     */
    @Test
    void theSessionLimitsBindFromTheirEnvironmentNames()
    {
        Map<String, Object> environment = Map.ofEntries(
                Map.entry("EDITOR_LIMITS_MAX_EDIT_SESSIONS", "20"),
                Map.entry("EDITOR_LIMITS_MAX_READ_ONLY_SESSIONS", "100"),
                Map.entry("EDITOR_LIMITS_MAX_SESSIONS_PER_USER", "3"),
                Map.entry("EDITOR_LIMITS_READ_ONLY_SESSION_TIMEOUT", "PT1H"),
                Map.entry("EDITOR_LIMITS_EVICT_IDLE_SESSION", "PT30M"));
        EditorProperties.Limits l = new Binder(
                ConfigurationPropertySources.from(new SystemEnvironmentPropertySource(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)))
                                .bind("editor", EditorProperties.class).get().getLimits();

        assertEquals(20, l.getMaxEditSessions());
        assertEquals(100, l.getMaxReadOnlySessions());
        assertEquals(3, l.getMaxSessionsPerUser());
        assertEquals(Duration.ofHours(1), l.getReadOnlySessionTimeout());
        assertEquals(Duration.ofHours(1), l.effectiveReadOnlySessionTimeout(Duration.ofHours(8)));
        assertEquals(Duration.ofMinutes(30), l.getEvictIdleSession());
    }


    /**
     * SL-Q2 (a): unlimited until configured; SLM-C5: an unset or {@code 0} read-only timeout
     * follows {@code server.servlet.session.timeout}, whatever that is, so a read-only session
     * never outlives an edit session.
     */
    @Test
    void theSessionLimitsDefaultToNoLimitAndTheServerTimeout()
    {
        EditorProperties.Limits unset = new EditorProperties().getLimits();
        assertEquals(0, unset.getMaxEditSessions());
        assertEquals(0, unset.getMaxReadOnlySessions());
        assertEquals(0, unset.getMaxSessionsPerUser());
        assertEquals(Duration.ofMinutes(15), unset.getEvictIdleSession());
        assertEquals(Duration.ofHours(8),
                unset.effectiveReadOnlySessionTimeout(Duration.ofHours(8)));
        assertEquals(Duration.ofHours(2),
                unset.effectiveReadOnlySessionTimeout(Duration.ofHours(2)),
                "a lowered server timeout lowers the read-only one too");

        EditorProperties.Limits zero = new Binder(new MapConfigurationPropertySource(
                Map.of("editor.limits.read-only-session-timeout", "0")))
                        .bind("editor", EditorProperties.class).get().getLimits();
        assertEquals(Duration.ZERO, zero.getReadOnlySessionTimeout());
        assertEquals(Duration.ofHours(3),
                zero.effectiveReadOnlySessionTimeout(Duration.ofHours(3)));
    }


    /** SLM-C5: a negative session setting fails the binding, and with it the start. */
    @ParameterizedTest
    @ValueSource(strings =
    {
            "max-edit-sessions=-1", "max-read-only-sessions=-1", "max-sessions-per-user=-2",
            "read-only-session-timeout=-PT1M", "evict-idle-session=-PT1S"
    })
    void aNegativeSessionSettingRefusesTheStart(String aSetting)
    {
        String[] kv = aSetting.split("=", 2);
        BindException refused = assertThrows(BindException.class,
                () -> new Binder(
                        new MapConfigurationPropertySource(Map.of("editor.limits." + kv[0], kv[1])))
                                .bind("editor", EditorProperties.class));
        Throwable cause = refused;
        while (cause.getCause() != null)
        {
            cause = cause.getCause();
        }
        assertTrue(
                cause instanceof IllegalArgumentException
                        && cause.getMessage().contains("editor.limits." + kv[0]),
                "the refusal names the key: " + cause);
    }
}
