package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.web.dto.Dtos;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * PLAN-feature-rule-editor-packaging PK-C7 / RV-Q42-Q43 M6: the edit-mode standards write on a null
 * principal answers 401, never a 500 from a dereferenced principal — the security filter answers an
 * anonymous call 401 before the handler, and the handler says so itself, so a later filter change
 * cannot turn it into a server error. The reads (listing, export) are the anonymous viewer's by
 * design and are covered through the API ({@code PackageControllerTest},
 * {@code PackageExportTest}).
 */
class PackageControllerNullPrincipalTest
{

    @Test
    void aNullPrincipalCannotWriteTheStandards()
    {
        PackageController c = new PackageController(null, null, null, null, null);
        EditorException e = assertThrows(EditorException.class,
                () -> c.writeStandards(null,
                        new Dtos.WriteStandards("b", "h", null, "SDTMIG",
                                List.of("sdtmig/{version}"), null, null),
                        new MockHttpServletRequest()));
        assertEquals(HttpStatus.UNAUTHORIZED, e.status());
        assertEquals("UNAUTHENTICATED", e.code());
    }
}
