package net.cumba.corej.editor.git;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.cumba.corej.editor.config.EditorProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The retention sweep (§5.1.5): a workspace untouched for {@code editor.workspace.retention-days}
 * and holding nothing uncommitted or unpushed is deleted; disk use is reported in the log. A
 * workspace with work in it is never deleted, however old — unpushed commits on the default branch
 * included (made outside the API, which refuses them there; RS-Q4). 0 days disables the sweep; a
 * negative value is refused at startup (it would expire every clean, pushed workspace on each
 * sweep).
 *
 * <p>
 * The check and the deletion happen in ONE hold of the workspace's lock (security review L10): a
 * save between "nothing in it" and the delete cannot be lost. A workspace whose lock is held right
 * now is in use and kept for the next sweep; a request that obtained it before the deletion finds
 * it retired and reopens (a fresh clone — there was nothing in the old one).
 * </p>
 */
@Component
public final class WorkspaceRetention
{

    private static final System.Logger LOG = System.getLogger(WorkspaceRetention.class.getName());

    private final WorkspaceService workspaces;

    private final Duration retention;

    /**
     * A sweep over the injected workspaces with the retention of
     * {@code editor.workspace.retention-days}.
     *
     * @throws IllegalArgumentException
     *             when the configured retention is negative
     */
    @Autowired
    public WorkspaceRetention(WorkspaceService aWorkspaces, EditorProperties aProperties)
    {
        this(aWorkspaces, Duration.ofDays(aProperties.getWorkspace().getRetentionDays()));
    }


    WorkspaceRetention(WorkspaceService aWorkspaces, Duration aRetention)
    {
        if (aRetention.isNegative())
        {
            throw new IllegalArgumentException("editor.workspace.retention-days must be 0 (off) "
                    + "or more, not " + aRetention.toDays());
        }
        workspaces = aWorkspaces;
        retention = aRetention;
    }

    /**
     * One sweep's outcome.
     *
     * @param deleted
     *            user ids whose workspace was removed
     * @param kept
     *            user ids whose workspace stays (in use, or holding work)
     * @param bytesInUse
     *            disk use of the kept workspaces
     */
    public record Report(List<Long> deleted, List<Long> kept, long bytesInUse)
    {

        public Report
        {
            deleted = List.copyOf(deleted);
            kept = List.copyOf(kept);
        }
    }

    /**
     * The periodic {@link #sweep(Instant)} as of now, every
     * {@code editor.workspace.retention-interval} (default six hours) after the previous one ended;
     * it logs the outcome, and an I/O failure of the sweep is logged, never thrown.
     */
    @Scheduled(fixedDelayString = "${editor.workspace.retention-interval:PT6H}",
            initialDelayString = "${editor.workspace.retention-interval:PT6H}")
    public void scheduledSweep()
    {
        try
        {
            Report r = sweep(Instant.now());
            LOG.log(System.Logger.Level.INFO,
                    "workspace retention: {0} deleted, {1} kept, {2} MiB in use",
                    r.deleted().size(), r.kept().size(), r.bytesInUse() / (1024 * 1024));
        }
        catch (IOException e)
        {
            LOG.log(System.Logger.Level.WARNING, "workspace retention sweep failed", e);
        }
    }


    /** Runs one sweep as of {@code aNow}. */
    public Report sweep(Instant aNow) throws IOException
    {
        List<Long> deleted = new ArrayList<>();
        List<Long> kept = new ArrayList<>();
        long bytes = 0;
        for (long id : workspaces.userIdsOnDisk())
        {
            if (!retention.isZero() && deleteIfExpired(id, aNow))
            {
                deleted.add(id);
            }
            else
            {
                kept.add(id);
                bytes += size(workspaces.directoryFor(id));
            }
        }
        return new Report(deleted, kept, bytes);
    }


    /** Checks and deletes under one lock hold; a workspace in use right now is kept. */
    @SuppressWarnings("PMD.CloseResource") // owned by the WorkspaceService
    private boolean deleteIfExpired(long aUserId, Instant aNow) throws IOException
    {
        Workspace ws = workspaces.openQuietly(aUserId);
        if (!ws.lock().tryLock())
        {
            return false; // a request holds it: in use, not expired
        }
        try
        {
            if (!expired(ws, aNow))
            {
                return false;
            }
            workspaces.delete(aUserId);
            return true;
        }
        finally
        {
            ws.lock().unlock();
        }
    }


    private boolean expired(Workspace aWorkspace, Instant aNow) throws IOException
    {
        if (aWorkspace.lastUsed().plus(retention).isAfter(aNow) || !aWorkspace.status().isClean())
        {
            return false;
        }
        for (BranchInfo b : aWorkspace.branches())
        {
            UnpushedInfo u = b.unpushed();
            if (u != null && u.unpushed())
            {
                return false;
            }
        }
        return true;
    }


    static long size(Path aDir) throws IOException
    {
        if (!Files.isDirectory(aDir))
        {
            return 0;
        }
        try (Stream<Path> walk = Files.walk(aDir))
        {
            long total = 0;
            for (Path p : walk.toList())
            {
                if (Files.isRegularFile(p))
                {
                    total += Files.size(p);
                }
            }
            return total;
        }
    }
}
