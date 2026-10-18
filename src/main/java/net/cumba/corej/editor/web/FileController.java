package net.cumba.corej.editor.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.git.PathPolicy;
import net.cumba.corej.editor.git.Workspace;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.web.dto.Dtos;
import org.jspecify.annotations.Nullable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Files under the allow-list (§5.8.2): one directory level, a file's content with its blob id, and
 * the write that Save performs — refused in read-only mode (403), on the default branch (409), and
 * when {@code {branch, head, blob}} no longer hold (409 {@code STALE}).
 */
@RestController
@RequestMapping("/api/files")
@Tag(name = "files", description = "Read and write files under rules-src and the scenario tree")
public class FileController
{

    private final Access access;

    /**
     * Creates the controller over the injected access gate.
     */
    public FileController(Access aAccess)
    {
        access = aAccess;
    }


    /**
     * {@code GET /api/files?path=}: the entries of one directory level, sorted by name (empty for a
     * directory that does not exist), with the branch and HEAD.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             400 {@code BAD_PATH} for a path outside the editable trees; 401 without a session
     *             on an instance serving no anonymous reads; 503 {@code WORKSPACE_BUSY} when the
     *             workspace lock did not come free in time
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping
    @Operation(summary = "List one directory level under the editable trees")
    public Dtos.Directory list(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestParam("path") String aPath, HttpServletRequest aRequest)
        throws IOException
    {
        String path = PathPolicy.check(aPath);
        return access.read(aUser, aRequest,
                v -> new Dtos.Directory(path, v.source().list(path), v.branch(), v.head()));
    }


    /**
     * {@code GET /api/files/content?path=}: a file's content decoded as UTF-8, with its blob id,
     * the branch and HEAD, from the session's working tree or the anonymous snapshot.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             400 {@code BAD_PATH} for a path outside the editable trees; 404 {@code NOT_FOUND}
     *             when no regular file is there; 401 without a session on an instance serving no
     *             anonymous reads; 503 {@code WORKSPACE_BUSY} when the workspace lock did not come
     *             free in time
     * @throws IOException
     *             when the corpus cannot be read
     */
    @GetMapping("/content")
    @Operation(summary = "A file's content (UTF-8) with its blob id, branch and HEAD")
    public Dtos.FileContent read(@AuthenticationPrincipal @Nullable SessionUser aUser,
            @RequestParam("path") String aPath, HttpServletRequest aRequest)
        throws IOException
    {
        String path = PathPolicy.check(aPath);
        return access.read(aUser, aRequest, v ->
        {
            byte[] bytes = v.source().read(path).orElseThrow(() -> Errors.notFound(path));
            return new Dtos.FileContent(path, new String(bytes, StandardCharsets.UTF_8),
                    Workspace.blobId(bytes), v.branch(), v.head());
        });
    }


    /**
     * {@code PUT /api/files/content}: Save. Writes {@code content} (UTF-8) to {@code path} in the
     * session's workspace when {@code branch} and {@code head} are still the workspace's and
     * {@code blob} is still the file's ({@code null}: no file expected); answers the path, the new
     * blob id, the branch and HEAD.
     *
     * @throws net.cumba.corej.editor.error.EditorException
     *             403 {@code READ_ONLY} for a read-only session; 400 {@code BAD_REQUEST} when
     *             {@code path} or {@code content} is missing; 400 {@code BAD_PATH} for a path
     *             outside the editable trees; 409 {@code STALE} when branch, HEAD or blob moved on;
     *             409 {@code DEFAULT_BRANCH} on the default branch; 503 {@code WORKSPACE_BUSY}
     * @throws IOException
     *             when the file cannot be written
     */
    @PutMapping("/content")
    @Operation(summary = "Save: write a file's content if the client's blob is still current")
    public Dtos.Written write(@AuthenticationPrincipal SessionUser aUser,
            @RequestBody Dtos.WriteFile aBody, HttpServletRequest aRequest)
        throws IOException
    {
        aUser.requireEditMode();
        if (aBody.path() == null || aBody.content() == null)
        {
            throw Errors.badRequest("path and content are required");
        }
        String path = PathPolicy.check(aBody.path());
        return access.workspace(aUser, aRequest, (ws, c) ->
        {
            ws.requireExpected(aBody.branch(), aBody.head());
            String blob = ws.write(path, aBody.content().getBytes(StandardCharsets.UTF_8),
                    aBody.blob());
            return new Dtos.Written(path, blob, ws.currentBranch(), ws.head().name());
        });
    }
}
