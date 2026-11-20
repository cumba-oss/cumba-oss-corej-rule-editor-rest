package net.cumba.corej.editor.git;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import net.cumba.corej.editor.session.ActiveSessions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The one-off clean-up of the workspaces from before the shared store
 * (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.5): every login used to clone the whole
 * repository into a directory of its own, read-only users included, and a read-only user's
 * workspace whose reviewed branch the forge deleted since was never reclaimed. Once, right after
 * the shared store's FIRST successful fetch — so the "was on the forge" rule has the store to judge
 * by; for a private repository that is the first login after the upgrade — every workspace that is
 * clean and whose every branch was on the forge is deleted. Editors' clean workspaces go too (who
 * owned a workspace was never recorded); they come back with the next write.
 *
 * <p>
 * "Was on the forge" is {@link Workspace#unpushed}, plus one arm only this migration has: a branch
 * whose reflog holds no local {@code commit}, {@code merge}, {@code rebase}, {@code cherry-pick} or
 * {@code reset} entry only ever held fetched commits — a read-only user could never commit — so it
 * was on the forge even when it was squash- or rebase-merged and deleted there before the store
 * existed.
 * </p>
 *
 * <p>
 * A workspace holding work is kept, logged with its user id and what it holds, and TOUCHED: from
 * then on it falls under the retention of workspaces with work, counted from this pass — never from
 * a last use before the upgrade. One whose user has a live session, or that is in use right now, is
 * kept as well — the ordinary retention takes it later. Nothing that held no work leaves a
 * tombstone. The marker file {@code <workspace-root>/.p30-migrated} records that the migration ran;
 * it runs off the request thread, since deleting hundreds of half-gigabyte trees must not hold up a
 * login.
 * </p>
 */
@Component
public final class LegacyWorkspaceMigration
{

    /** The marker under the workspace root: the migration ran, it never runs again. */
    static final String MARKER = ".p30-migrated";

    private static final System.Logger LOG = System
            .getLogger(LegacyWorkspaceMigration.class.getName());

    /**
     * What the migration did.
     *
     * @param deleted
     *            user ids whose workspace was removed
     * @param kept
     *            user ids whose workspace stays (holding work, or in use)
     */
    public record Report(List<Long> deleted, List<Long> kept)
    {

        public Report
        {
            deleted = List.copyOf(deleted);
            kept = List.copyOf(kept);
        }
    }

    private final WorkspaceService workspaces;

    private final ActiveSessions sessions;

    private final Path marker;

    /**
     * Registers the migration with the shared store, to run in a thread of its own after the
     * store's first successful fetch — unless the marker says it ran already.
     */
    @Autowired
    public LegacyWorkspaceMigration(WorkspaceService aWorkspaces, SharedStore aStore,
            ActiveSessions aSessions)
    {
        this(aWorkspaces, aStore, aSessions, aTask ->
        {
            Thread t = new Thread(aTask, "legacy-workspace-migration");
            t.setDaemon(true);
            t.start();
        });
    }


    LegacyWorkspaceMigration(WorkspaceService aWorkspaces, SharedStore aStore,
            ActiveSessions aSessions, Executor aExecutor)
    {
        workspaces = aWorkspaces;
        sessions = aSessions;
        marker = aWorkspaces.root().resolve(MARKER);
        if (!Files.exists(marker))
        {
            aStore.onFirstFetch(() -> aExecutor.execute(this::runOnce));
        }
    }


    /** Runs the migration unless it ran before, and records that it ran. Never throws. */
    synchronized void runOnce()
    {
        if (Files.exists(marker))
        {
            return;
        }
        try
        {
            Report r = migrate();
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, "legacy workspaces migrated " + Instant.now() + ": "
                    + r.deleted().size() + " deleted, " + r.kept().size() + " kept\n");
            LOG.log(System.Logger.Level.INFO,
                    "workspaces from before the shared store: {0} deleted (clean, everything in "
                            + "them was on the forge), {1} kept",
                    r.deleted().size(), r.kept().size());
        }
        catch (IOException | RuntimeException e)
        {
            // no marker: the next start tries again
            LOG.log(System.Logger.Level.WARNING,
                    "the migration of the workspaces from before the shared store failed", e);
        }
    }


    /**
     * Whether the migration ran (the marker exists). Until then the retention sweep deletes
     * nothing: a kept workspace's retention starts when THIS pass touched it, never at a last use
     * from before the upgrade.
     */
    public boolean ran()
    {
        return Files.exists(marker);
    }


    /** One pass over the workspaces on disk; a workspace that cannot be judged is kept. */
    Report migrate() throws IOException
    {
        List<Long> deleted = new ArrayList<>();
        List<Long> kept = new ArrayList<>();
        for (long id : workspaces.userIdsOnDisk())
        {
            boolean gone = false;
            try
            {
                gone = migrated(id);
            }
            catch (IOException | RuntimeException e)
            {
                // one workspace that cannot be opened or read must not stop the pass
                LOG.log(System.Logger.Level.WARNING,
                        "workspace of user " + id + " kept: it could not be judged", e);
            }
            (gone ? deleted : kept).add(id);
        }
        return new Report(deleted, kept);
    }


    /**
     * Checks and deletes under one hold of the workspace's lock; false when it stays. A workspace
     * that stays is TOUCHED: its retention — seven days for one holding work — starts now, at the
     * upgrade, so no work older than the rule is deleted without that notice.
     */
    @SuppressWarnings("PMD.CloseResource") // owned by the WorkspaceService
    private boolean migrated(long aUserId) throws IOException
    {
        Workspace ws = workspaces.openQuietly(aUserId);
        if (!ws.lock().tryLock())
        {
            return false; // a request holds it: in use, and that request marks it used
        }
        try
        {
            if (ws.isRetired())
            {
                return false;
            }
            // asked under the lock: a login between an earlier look and the delete would lose
            if (!sessions.away(aUserId))
            {
                LOG.log(System.Logger.Level.INFO,
                        "workspace of user {0} kept: its user has a live session", aUserId);
                ws.touch();
                return false;
            }
            Workspace.Work work = ws.work(true);
            if (!work.none())
            {
                LOG.log(System.Logger.Level.INFO,
                        "workspace of user {0} kept: it holds {1} uncommitted file(s) and commits "
                                + "that were never on the forge on {2}; its retention starts now",
                        aUserId, work.uncommitted(), work.unpushedBranches());
                ws.touch();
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
}
