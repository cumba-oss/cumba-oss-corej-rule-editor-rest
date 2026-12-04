package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import net.cumba.corej.editor.error.EditorException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * The edit-mode GET {@code /api/templates/rule} on a null principal (RE7-P31, PACK P LOW batch):
 * the security filter answers an anonymous call 401 before the handler, and the handler itself
 * answers 401 too, never a 500 - so a later filter change cannot turn it into a server error. Red
 * first: the handler dereferenced the principal (NullPointerException, a 500).
 */
class TemplateControllerNullPrincipalTest
{

    @Test
    void aNullPrincipalIsUnauthenticated()
    {
        TemplateController c = new TemplateController(null, null);
        EditorException e = assertThrows(EditorException.class,
                () -> c.rule(null, "CORE-000001", null, null, null, new MockHttpServletRequest()));
        assertEquals(HttpStatus.UNAUTHORIZED, e.status());
        assertEquals("UNAUTHENTICATED", e.code());
    }
}
