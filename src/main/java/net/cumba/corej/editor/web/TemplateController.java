package net.cumba.corej.editor.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.cumba.corej.authoring.RuleFamily;
import net.cumba.corej.authoring.RuleTemplates;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.corpus.NamedIdIndex;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.git.CorpusSource;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.session.SessionView;
import net.cumba.corej.editor.web.dto.Dtos;
import org.jspecify.annotations.Nullable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The add-rule action's server half (PLAN-feature-rule-editor-add-rule-action 3.2 / 3.3): the
 * general template of the authoring API for a typed id — checked against its family's grammar, the
 * view and the client's open tabs, never minted — and the strip of the fields an author left empty,
 * so the client never re-implements either.
 */
@RestController
@RequestMapping("/api/templates")
@Tag(name = "templates", description = "The new-rule template and the strip of empty fields")
public class TemplateController
{

    private final Access access;

    private final NamedIdIndex named;

    /**
     * Creates the controller over the injected access gate and the named-id index.
     */
    public TemplateController(Access aAccess, NamedIdIndex aNamed)
    {
        access = aAccess;
        named = aNamed;
    }

    /** What a read of the view hands to the index, which is built outside the workspace lock. */
    private record Looked(CorpusSource headSnapshot, String head, List<String> familyIds)
    {
    }

    /**
     * {@code GET /api/templates/rule?id=&openIds=}: the check and docs texts of a new rule from the
     * general template, their paths and the scenario directory, and the warnings of the id check —
     * a letter code the family does not use, an id that differs from one of the family's checks
     * only by dashes ({@link RuleTemplates#idWarnings}), and an id named in a register, the
     * documentation or the test sources, which may be a retired or reserved one.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY} for a read-only session; 409 {@code TAG_VIEW} while the
     *             session looks at a tag; 400 {@code BAD_REQUEST} for an id its family's grammar
     *             refuses; 409 {@code RULE_EXISTS} for an id the view has (check, docs or
     *             scenarios) or the client holds open ({@code openIds}); and as {@link Access#read}
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping("/rule")
    @Operation(summary = "A new rule's check and docs from the general template, for a typed id")
    public Dtos.RuleTemplate rule(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestParam("id") String aId,
            @RequestParam(value = "openIds", required = false) @Nullable List<String> aOpenIds,
            HttpServletRequest aRequest)
        throws IOException
    {
        // the filter answers an anonymous call 401 first; should the path ever be served to one,
        // it is still a 401, never a 500 from a null principal (RE7-P31, PACK P LOW batch)
        if (aUser == null)
        {
            throw Errors.unauthenticated("no session");
        }
        aUser.requireEditMode();
        RefKey ref = SessionView.of(aRequest).ref();
        if (ref.kind() == RefKey.Kind.TAG)
        {
            throw Errors.tagView(ref.name());
        }
        String id = aId.strip();
        String problem = RuleTemplates.idProblem(id);
        if (problem != null)
        {
            throw Errors.badRequest(id + ": " + problem);
        }
        String family = RuleFamily.of(id);
        String checkPath = CorpusLayout.checkPath(family, id);
        String docsPath = CorpusLayout.docsPath(family, id);
        String scenarioDir = CorpusLayout.scenarioDir(family, id);
        if (aOpenIds != null && aOpenIds.stream().map(String::strip).anyMatch(id::equals))
        {
            throw Errors.ruleExists(id, "it is open in an unsaved tab");
        }
        Looked looked = access.read(aUser, aRequest, v ->
        {
            CorpusSource source = v.source();
            if (source.exists(checkPath))
            {
                throw Errors.ruleExists(id, checkPath);
            }
            if (source.exists(docsPath))
            {
                throw Errors.ruleExists(id, docsPath);
            }
            if (!source.list(scenarioDir).isEmpty())
            {
                throw Errors.ruleExists(id, scenarioDir);
            }
            List<String> familyIds = new ArrayList<>();
            for (CorpusSource.TreeEntry e : source.list(CorpusLayout.CHECKS + "/" + family))
            {
                if (!e.directory() && CorpusLayout.isCheckFile(e.name()))
                {
                    familyIds.add(
                            e.name().substring(0, e.name().length() - CorpusLayout.YAML.length()));
                }
            }
            return new Looked(v.headSnapshot(), v.head(), familyIds);
        });
        List<String> warnings = new ArrayList<>(RuleTemplates.idWarnings(id, looked.familyIds()));
        Optional<NamedIdIndex.Named> elsewhere = named.lookup(looked.headSnapshot(), looked.head(),
                id);
        elsewhere.ifPresent(n -> warnings.add("This id is named in " + n.files() + " corpus "
                + (n.files() == 1 ? "file" : "files") + " (first: " + n.first()
                + "); it may be a retired or reserved id. Check your id registry before using it."));
        return new Dtos.RuleTemplate(family, checkPath, RuleTemplates.general(id), docsPath,
                RuleTemplates.generalDocs(id), scenarioDir, warnings);
    }


    /**
     * {@code POST /api/templates/strip}: the text without the fields still empty — keys and list
     * items without a value, and what they leave empty — with the count removed; a text that is not
     * a YAML mapping comes back unchanged with 0.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             400 {@code BAD_REQUEST} when {@code text} is missing
     */
    @PostMapping("/strip")
    @Operation(summary = "Remove the fields a rule file still leaves empty")
    public Dtos.Stripped strip(@RequestBody Dtos.StripRequest aBody)
    {
        if (aBody.text() == null)
        {
            throw Errors.badRequest("text is required");
        }
        RuleTemplates.Stripped stripped = RuleTemplates.strip(aBody.text());
        return new Dtos.Stripped(stripped.text(), stripped.removed());
    }
}
