package net.cumba.corej.editor.git;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.error.Errors;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * The workspaces under {@code editor.workspace-root}: one directory per forge user id (§5.1.5,
 * review M1 — never the login), opened on first use and kept open; cloned on first login with the
 * user's own token (§5.1.6). The empty, server-owned directory every clone's {@code core.hooksPath}
 * points at is {@code editor.workspace.hooks-dir}, by default {@code .hooks-disabled/} under the
 * root (§5.8.3); a container image points it at a root-owned, read-only directory (security review
 * L4).
 */
@Service
public final class WorkspaceService
{

    static final String HOOKS_DIR = ".hooks-disabled";

    private final Path root;

    private final Path hooksDir;

    private final String repositoryUrl;

    private final int gitTimeoutSeconds;

    private final Map<Long, Workspace> open = new ConcurrentHashMap<>();

    private final Map<Long, Object> creation = new ConcurrentHashMap<>();

    /**
     * Serves workspaces under {@code editor.workspace-root}, cloned from the configured repository,
     * with the configured hooks directory and git timeout. The hooks directory is created when
     * missing.
     *
     * @throws IOException
     *             when the hooks directory cannot be created or listed, or is not empty
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    @Autowired
    public WorkspaceService(EditorProperties aProperties) throws IOException
    {
        this(aProperties.workspaceRootPath(), aProperties.coordinates().url(),
                hooksDirOf(aProperties), timeoutSeconds(aProperties));
    }


    WorkspaceService(Path aRoot, String aRepositoryUrl) throws IOException
    {
        this(aRoot, aRepositoryUrl, aRoot.resolve(HOOKS_DIR),
                Workspace.DEFAULT_GIT_TIMEOUT_SECONDS);
    }


    WorkspaceService(Path aRoot, String aRepositoryUrl, Path aHooksDir, int aGitTimeoutSeconds)
        throws IOException
    {
        root = aRoot;
        repositoryUrl = aRepositoryUrl;
        hooksDir = aHooksDir;
        gitTimeoutSeconds = aGitTimeoutSeconds;
        if (!Files.isDirectory(hooksDir))
        {
            Files.createDirectories(hooksDir);
        }
        try (Stream<Path> stale = Files.list(hooksDir))
        {
            if (stale.findAny().isPresent())
            {
                throw new IOException(hooksDir + " must stay EMPTY: it is every workspace's "
                        + "core.hooksPath, so anything in it would run as the server");
            }
        }
    }


    static Path hooksDirOf(EditorProperties aProperties)
    {
        String configured = aProperties.getWorkspace().getHooksDir();
        return configured == null || configured.isBlank()
                ? aProperties.workspaceRootPath().resolve(HOOKS_DIR)
                : Path.of(configured.strip()).toAbsolutePath().normalize();
    }


    /** The configured git timeout in JGit's unit (whole seconds, at least one). */
    static int timeoutSeconds(EditorProperties aProperties)
    {
        long seconds = aProperties.getWorkspace().getGitTimeout().toSeconds();
        return (int) Math.clamp(seconds, 1L, Integer.MAX_VALUE);
    }


    public Path root()
    {
        return root;
    }


    /** The transport timeout every workspace of this service uses, in seconds. */
    public int gitTimeoutSeconds()
    {
        return gitTimeoutSeconds;
    }


    Path hooksDir()
    {
        return hooksDir;
    }


    /** The workspace directory for a forge user id. */
    public Path directoryFor(long aUserId)
    {
        return root.resolve(Long.toString(aUserId));
    }


    /**
     * The user's workspace, cloned with the session's credentials when it does not exist yet.
     * Nothing is written to an existing workspace here — the commit identity and the last-use
     * marker are {@link Workspace#markUsedBy written under its lock} by the caller (review drift:
     * this used to write {@code .git/config} and the marker before the lock, racing a push's config
     * save).
     *
     * @throws EditorException
     *             502 when the clone cannot be created
     */
    @SuppressWarnings("PMD.CloseResource") // kept open in the map, closed by closeAll / delete
    public Workspace workspace(long aUserId, String aDefaultBranch,
            @Nullable CredentialsProvider aCredentials)
    {
        Workspace ws = open.get(aUserId);
        if (ws == null)
        {
            // one clone at a time per user, without blocking the other users' map access
            synchronized (creation.computeIfAbsent(aUserId, id -> new Object()))
            {
                ws = open.computeIfAbsent(aUserId,
                        id -> openOrCreate(id, aDefaultBranch, aCredentials));
            }
        }
        return ws;
    }


    private Workspace openOrCreate(long aUserId, String aDefaultBranch,
            @Nullable CredentialsProvider aCredentials)
    {
        Path dir = directoryFor(aUserId);
        try
        {
            if (Workspace.exists(dir))
            {
                return Workspace.open(dir, hooksDir, gitTimeoutSeconds);
            }
            return Workspace.create(dir, repositoryUrl, aDefaultBranch, aCredentials, hooksDir,
                    gitTimeoutSeconds);
        }
        catch (IOException e)
        {
            EditorException ex = Errors
                    .forgeUnavailable("preparing the workspace failed: " + e.getMessage());
            ex.initCause(e);
            throw ex;
        }
    }


    /** The open workspace of a user, if any (no clone, no touch). */
    public @Nullable Workspace peek(long aUserId)
    {
        return open.get(aUserId);
    }


    /** Every workspace directory on disk, by user id. */
    public List<Long> userIdsOnDisk() throws IOException
    {
        List<Long> ids = new ArrayList<>();
        if (!Files.isDirectory(root))
        {
            return ids;
        }
        try (Stream<Path> dirs = Files.list(root))
        {
            for (Path d : dirs.toList())
            {
                String name = d.getFileName().toString();
                if (Files.isDirectory(d) && name.chars().allMatch(Character::isDigit))
                {
                    ids.add(Long.parseLong(name));
                }
            }
        }
        return ids;
    }


    /** Opens a workspace from disk without marking it used (the retention sweep's read). */
    public Workspace openQuietly(long aUserId) throws IOException
    {
        Workspace ws = open.get(aUserId);
        if (ws != null)
        {
            return ws;
        }
        synchronized (creation.computeIfAbsent(aUserId, id -> new Object()))
        {
            try
            {
                return open.computeIfAbsent(aUserId, id ->
                {
                    try
                    {
                        return Workspace.open(directoryFor(id), hooksDir, gitTimeoutSeconds);
                    }
                    catch (IOException e)
                    {
                        throw new UncheckedIOException(e);
                    }
                });
            }
            catch (UncheckedIOException e)
            {
                throw new IOException(
                        "opening the workspace of user " + aUserId + " failed: " + e.getMessage(),
                        e);
            }
        }
    }


    /**
     * Closes and deletes a workspace (retention). The caller holds the workspace's lock (security
     * review L10: checked and deleted in one lock hold); a request that obtained the workspace
     * before and waits for the lock finds it {@link Workspace#isRetired() retired}.
     */
    @SuppressWarnings("PMD.CloseResource") // this IS the close
    public void delete(long aUserId) throws IOException
    {
        synchronized (creation.computeIfAbsent(aUserId, id -> new Object()))
        {
            Workspace ws = open.remove(aUserId);
            if (ws != null)
            {
                ws.retire();
                ws.close();
            }
            deleteTree(directoryFor(aUserId));
        }
    }


    static void deleteTree(Path aDir) throws IOException
    {
        if (!Files.exists(aDir))
        {
            return;
        }
        try (Stream<Path> walk = Files.walk(aDir))
        {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList())
            {
                Files.delete(p);
            }
        }
    }


    /**
     * Closes every open workspace and forgets them, at shutdown; the directories stay on disk.
     */
    @PreDestroy
    public void closeAll()
    {
        open.values().forEach(Workspace::close);
        open.clear();
    }
}
