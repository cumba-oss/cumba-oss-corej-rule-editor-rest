package net.cumba.corej.editor.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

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
}
