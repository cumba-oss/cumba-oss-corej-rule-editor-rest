package net.cumba.corej.editor.git;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.session.ActiveSessions;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The retention sweep (§5.1.5; PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4, RO-Q4, RO-Q5
 * (c)). An author's workspace that nobody used is deleted, by one of TWO retentions, both read once
 * at start-up and both measured from the last use:
 * <ul>
 * <li>{@code editor.workspace.retention-clean} (one day) for a workspace with nothing uncommitted
 * and nothing unpushed — such a workspace is a copy of what the forge has, and comes back with the
 * next write;</li>
 * <li>{@code editor.workspace.retention-with-work} (seven days) for a workspace holding uncommitted
 * or unpushed work. ⛔ <b>That work is deleted with the workspace and is lost</b> — no backup, no
 * restore (owner ruling RO-Q5 (c)). The user's tombstone names the branches with commits that were
 * never on the forge and the number of uncommitted files, the same is logged, and the user's next
 * login shows it.</li>
 * </ul>
 * Zero disables that retention; a negative value is refused at start-up. "Unpushed" is
 * {@link Workspace#unpushed}: what was never on the forge — unpushed commits on the default branch
 * included (made outside the API, which refuses them there; RS-Q4).
 *
 * <p>
 * Upgrades: nothing is deleted before the one-off {@link LegacyWorkspaceMigration} ran (it touches
 * every workspace it keeps, so the seven days of a workspace with work start at the upgrade), and
 * an installation that still sets the deprecated {@code retention-days: 0} — "never delete" — keeps
 * that meaning for workspaces with work until {@code retention-with-work} is set.
 * </p>
 *
 * <p>
 * A workspace whose user has a live session is never deleted, whatever its age: nobody loses the
 * workspace under their open tabs. The check and the deletion happen in ONE hold of the workspace's
 * lock (security review L10): a save between "expired" and the delete cannot be lost. A workspace
 * whose lock is held right now is in use and kept for the next sweep; a request that obtained it
 * before the deletion finds it retired. Every deletion writes the user's {@link EvictionTombstones
 * tombstone} BEFORE the directory goes. Disk use is reported in the log.
 * </p>
 */
@Component
public final class WorkspaceRetention
{

    private static final System.Logger LOG = System.getLogger(WorkspaceRetention.class.getName());

    private final WorkspaceService workspaces;

    private final Duration retentionClean;

    private final Duration retentionWithWork;

    private final ActiveSessions sessions;

    private final EvictionTombstones tombstones;

    private final @Nullable SharedStore store;

    private final @Nullable RefTrees trees;

    private final int warnPacks;

    /** Whether the one-off migration of pre-store workspaces ran: before it, nothing is deleted. */
    private final BooleanSupplier migrated;

    /**
     * A sweep over the injected workspaces with the retentions of
     * {@code editor.workspace.retention-clean} and {@code editor.workspace.retention-with-work},
     * read here, once. An installation that still sets the deprecated
     * {@code editor.workspace.retention-days} is told the new key in the log.
     */
    @Autowired
    public WorkspaceRetention(WorkspaceService aWorkspaces, EditorProperties aProperties,
            ActiveSessions aSessions, EvictionTombstones aTombstones, SharedStore aStore,
            RefTrees aTrees, LegacyWorkspaceMigration aMigration)
    {
        this(aWorkspaces, aProperties.getWorkspace().getRetentionClean(),
                aProperties.getWorkspace().getRetentionWithWork(), aSessions, aTombstones, aStore,
                aTrees, aProperties.getSharedStore().getWarnPacks(), aMigration::ran);
        Integer days = aProperties.getWorkspace().getRetentionDays();
        if (days != null)
        {
            LOG.log(System.Logger.Level.WARNING,
                    "editor.workspace.retention-days is deprecated: set "
                            + "editor.workspace.retention-clean (an ISO-8601 duration, e.g. P{0}D) "
                            + "instead; the old key is honoured for this release only. {1}",
                    days,
                    retentionWithWork.isZero()
                            ? "A workspace with unsaved work is never deleted: retention-days 0 "
                                    + "meant \"never\" and keeps meaning it for unsaved work until "
                                    + "editor.workspace.retention-with-work is set"
                            : "Note editor.workspace.retention-with-work (" + retentionWithWork
                                    + "): a workspace with unsaved work is deleted after that "
                                    + "long without use");
        }
    }


    WorkspaceRetention(WorkspaceService aWorkspaces, Duration aRetentionClean,
            Duration aRetentionWithWork, ActiveSessions aSessions, EvictionTombstones aTombstones)
    {
        this(aWorkspaces, aRetentionClean, aRetentionWithWork, aSessions, aTombstones, null, null,
                0, () -> true);
    }


    WorkspaceRetention(WorkspaceService aWorkspaces, Duration aRetentionClean,
            Duration aRetentionWithWork, ActiveSessions aSessions, EvictionTombstones aTombstones,
            @Nullable SharedStore aStore, @Nullable RefTrees aTrees, int aWarnPacks,
            BooleanSupplier aMigrated)
    {
        if (aRetentionClean.isNegative() || aRetentionWithWork.isNegative())
        {
            throw new IllegalArgumentException("editor.workspace.retention-clean and "
                    + "retention-with-work must be 0 (off) or more, not " + aRetentionClean
                    + " and " + aRetentionWithWork);
        }
        workspaces = aWorkspaces;
        retentionClean = aRetentionClean;
        retentionWithWork = aRetentionWithWork;
        sessions = aSessions;
        tombstones = aTombstones;
        store = aStore;
        trees = aTrees;
        warnPacks = aWarnPacks;
        migrated = aMigrated;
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
        sweepSharedStore();
    }


    /**
     * The shared store's part of the sweep: drops the commit trees nobody read for
     * {@code editor.shared-store.source-idle} from memory, and reports what the store costs on
     * disk. The store only ever grows — it keeps everything ever fetched, one pack per non-empty
     * fetch — so its pack count is logged, with a warning above
     * {@code editor.shared-store.warn-packs}. Never throws.
     */
    void sweepSharedStore()
    {
        if (trees != null)
        {
            trees.evictIdle();
        }
        if (store == null)
        {
            return;
        }
        try
        {
            SharedStore.Report r = store.report();
            LOG.log(System.Logger.Level.INFO, "shared store: {0} MiB in {1} pack files",
                    r.bytes() / (1024 * 1024), r.packs());
            if (warnPacks > 0 && r.packs() > warnPacks)
            {
                LOG.log(System.Logger.Level.WARNING,
                        "the shared store holds {0} pack files, more than "
                                + "editor.shared-store.warn-packs ({1}). It keeps everything ever "
                                + "fetched and is never repacked: do NOT run git gc on it and do "
                                + "NOT delete it while a workspace exists (workspaces borrow its "
                                + "objects)",
                        r.packs(), warnPacks);
            }
        }
        catch (IOException e)
        {
            LOG.log(System.Logger.Level.WARNING, "measuring the shared store failed", e);
        }
    }


    /**
     * Runs one sweep as of {@code aNow}. Before the one-off migration of the workspaces from before
     * the shared store ran, nothing is deleted: that pass starts the retention of what it keeps, so
     * no last use from before the upgrade decides. A workspace that cannot be opened or read is
     * kept and logged; it never stops the sweep.
     */
    public Report sweep(Instant aNow) throws IOException
    {
        List<Long> deleted = new ArrayList<>();
        List<Long> kept = new ArrayList<>();
        long bytes = 0;
        boolean deleting = migrated.getAsBoolean();
        for (long id : workspaces.userIdsOnDisk())
        {
            boolean gone = false;
            try
            {
                gone = deleting && deleteIfExpired(id, aNow);
            }
            catch (IOException | RuntimeException e)
            {
                LOG.log(System.Logger.Level.WARNING,
                        "workspace of user " + id + " kept: the retention could not judge it", e);
            }
            if (gone)
            {
                deleted.add(id);
            }
            else
            {
                kept.add(id);
                long size = size(workspaces.directoryFor(id));
                bytes += size;
                // the byte budget of the workspace cap follows what is really there, per
                // workspace: one created while this sweep runs keeps its own figure
                workspaces.measured(id, size);
            }
        }
        return new Report(deleted, kept, bytes);
    }


    /** Checks and deletes under one lock hold; a workspace in use right now is kept. */
    @SuppressWarnings("PMD.CloseResource") // owned by the WorkspaceService
    private boolean deleteIfExpired(long aUserId, Instant aNow) throws IOException
    {
        Instant lastUsed = Workspace.lastUsed(workspaces.directoryFor(aUserId));
        // not yet old enough for either retention: kept without opening it (looking for work
        // walks the whole tree), and so is a workspace whose user is logged in
        if (!sessions.away(aUserId) || !(expired(lastUsed, retentionClean, aNow)
                || expired(lastUsed, retentionWithWork, aNow)))
        {
            return false;
        }
        Workspace ws = workspaces.openQuietly(aUserId);
        if (!ws.lock().tryLock())
        {
            return false; // a request holds it: in use, not expired
        }
        try
        {
            if (ws.isRetired() || !sessions.away(aUserId))
            {
                return false;
            }
            // read again under the lock: a request may have used it meanwhile
            Instant used = ws.lastUsed();
            Workspace.Work work = ws.work();
            Duration retention = work.none() ? retentionClean : retentionWithWork;
            if (!expired(used, retention, aNow))
            {
                return false;
            }
            String reason = "deleted after " + words(retention) + " without use";
            // the marker first: sessions are not persisted, this is what tells the user
            tombstones.record(aUserId, new EvictionTombstones.Tombstone(ws.currentBranch(),
                    ws.head().name(), aNow, reason, work.unpushedBranches(), work.uncommitted()));
            if (work.none())
            {
                LOG.log(System.Logger.Level.INFO, "workspace of user {0} {1} (it held no work)",
                        aUserId, reason);
            }
            else
            {
                LOG.log(System.Logger.Level.INFO,
                        "workspace of user {0} {1}; LOST with it: commits that were never on the "
                                + "forge on {2}, and {3} uncommitted file(s)",
                        aUserId, reason, work.unpushedBranches(), work.uncommitted());
            }
            workspaces.delete(aUserId);
            return true;
        }
        finally
        {
            ws.lock().unlock();
        }
    }


    /** Whether a workspace last used at {@code aLastUsed} is past a retention; zero is "never". */
    private static boolean expired(Instant aLastUsed, Duration aRetention, Instant aNow)
    {
        return !aRetention.isZero() && !aLastUsed.plus(aRetention).isAfter(aNow);
    }


    /** A retention in words for the user: whole days where it is whole days. */
    public static String words(Duration aRetention)
    {
        long days = aRetention.toDays();
        if (days > 0 && aRetention.equals(Duration.ofDays(days)))
        {
            return days == 1 ? "1 day" : days + " days";
        }
        long hours = aRetention.toHours();
        if (hours > 0 && aRetention.equals(Duration.ofHours(hours)))
        {
            return hours == 1 ? "1 hour" : hours + " hours";
        }
        long minutes = Math.max(1, aRetention.toMinutes());
        return minutes == 1 ? "1 minute" : minutes + " minutes";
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
