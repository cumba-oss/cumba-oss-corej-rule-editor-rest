package net.cumba.corej.editor.git;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.config.RepositoryCoordinates;
import net.cumba.corej.editor.forge.ForgeClient;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The optional anonymous read mode (§5.1.6, RE-Q12): the default branch of a PUBLIC repository,
 * served read-only to unauthenticated users. Since PLAN-bugfix-rule-editor-no-storage-for-readonly
 * it is the anonymous face of the {@link SharedStore} — the default branch's tree, read through
 * {@link RefTrees} — and no longer a clone of its own (the former
 * {@code <workspace-root>/.anonymous.git} is deleted at start-up).
 *
 * <p>
 * Every refresh first re-probes anonymous visibility, and the mode switches itself off when the
 * probe fails: a repository turned private must stop being served. What is served moves ONLY in a
 * refresh, after its own probe succeeded — never because an authenticated user's fetch moved the
 * store — so an anonymous reader never sees a commit the store received after the repository turned
 * private. An anonymous refresh fetches without credentials.
 * </p>
 */
@Component
public class AnonymousClone
{

    /** The clone this mode owned before the shared store; removed at start-up when found. */
    static final String LEGACY_DIR = ".anonymous.git";

    private static final System.Logger LOG = System.getLogger(AnonymousClone.class.getName());

    private final boolean configured;

    private final RepositoryCoordinates repository;

    private final Optional<String> configuredDefaultBranch;

    private final Path legacyDir;

    private final ForgeClient forge;

    private final int gitTimeoutSeconds;

    private final SharedStore store;

    private final RefTrees trees;

    private final Duration minFetchInterval;

    private final boolean deprecatedIntervalSet;

    private volatile boolean enabled;

    private volatile @Nullable Snapshot snapshot;

    /** The served state: a branch at a commit, read through a snapshot. */
    public record Snapshot(String branch, ObjectId commit, SnapshotSource source)
    {
    }

    /**
     * Reads the settings: whether the mode is configured ({@code editor.anonymous.enabled}), the
     * repository and its configured default branch, the git timeout, and how fresh a fetch another
     * trigger made may be to serve as this mode's refresh
     * ({@code editor.shared-store.min-fetch-interval}). Touches neither the disk nor the network;
     * the first refresh runs after construction.
     *
     * @throws IllegalArgumentException
     *             when the configured repository URL is refused
     */
    public AnonymousClone(EditorProperties aProperties, ForgeClient aForge, SharedStore aStore,
            RefTrees aTrees)
    {
        configured = aProperties.getAnonymous().isEnabled();
        repository = aProperties.coordinates();
        configuredDefaultBranch = aProperties.getRepository().configuredDefaultBranch();
        legacyDir = aProperties.workspaceRootPath().resolve(LEGACY_DIR);
        forge = aForge;
        gitTimeoutSeconds = WorkspaceService.timeoutSeconds(aProperties);
        store = aStore;
        trees = aTrees;
        minFetchInterval = aProperties.getSharedStore().getMinFetchInterval();
        deprecatedIntervalSet = aProperties.getAnonymous().getRefreshInterval() != null;
    }


    @PostConstruct
    void start()
    {
        reclaimLegacyClone();
        if (deprecatedIntervalSet)
        {
            LOG.log(System.Logger.Level.WARNING,
                    "editor.anonymous.refresh-interval is deprecated: set "
                            + "editor.shared-store.refresh-interval (the old key is honoured for "
                            + "one more release, unless the new one is set)");
        }
        enabled = configured;
        if (enabled)
        {
            refresh();
        }
    }


    /** The shared store replaced the mode's own clone: reclaim it, whatever the mode is now. */
    private void reclaimLegacyClone()
    {
        if (!Files.isDirectory(legacyDir))
        {
            return;
        }
        try
        {
            WorkspaceService.deleteTree(legacyDir);
            LOG.log(System.Logger.Level.INFO,
                    "removed {0}: anonymous reads are served from the shared store", legacyDir);
        }
        catch (IOException e)
        {
            LOG.log(System.Logger.Level.WARNING,
                    "could not remove the obsolete " + legacyDir + ": delete it by hand", e);
        }
    }


    /** Whether anonymous reads are served right now. */
    public boolean available()
    {
        return enabled && snapshot != null;
    }


    /** The current snapshot, when available. */
    public Optional<Snapshot> snapshot()
    {
        return enabled ? Optional.ofNullable(snapshot) : Optional.empty();
    }


    /**
     * The periodic {@link #refresh()}, every {@code editor.shared-store.refresh-interval} (default
     * ten minutes) after the previous one ended; a no-op while the mode is off, so a mode a failed
     * probe switched off stays off — and a private repository is never fetched on a schedule: only
     * its users' own tokens fetch it.
     */
    @Scheduled(fixedDelayString = "${editor.shared-store.refresh-interval:PT10M}",
            initialDelayString = "${editor.shared-store.refresh-interval:PT10M}")
    public void scheduledRefresh()
    {
        if (enabled)
        {
            refresh();
        }
    }


    /**
     * Re-probes visibility, then refreshes the shared store without credentials and moves the
     * snapshot to the default branch's commit. Never throws: a failure logs, keeps the previous
     * snapshot, and — for a failed visibility probe — disables the mode. A no-op while
     * {@code editor.anonymous.enabled} is false: the configuration decides whether the mode exists,
     * a caller never switches it on.
     */
    public synchronized void refresh()
    {
        if (!configured)
        {
            return;
        }
        if (!forge.anonymouslyReadable(repository))
        {
            if (enabled)
            {
                LOG.log(System.Logger.Level.WARNING,
                        "anonymous read disabled: {0} is not "
                                + "anonymously readable (the repository may have turned private)",
                        repository.url());
            }
            enabled = false;
            snapshot = null;
            return;
        }
        try
        {
            String branch = resolveDefaultBranch();
            StoreState state = store.refresh(null, minFetchInterval);
            ObjectId commit = state.heads().get(branch);
            if (commit == null)
            {
                throw new IOException("the remote has no branch '" + branch + "'");
            }
            snapshot = new Snapshot(branch, commit, trees.source(commit));
            enabled = true;
        }
        catch (IOException | GitAPIException | RuntimeException e)
        {
            LOG.log(System.Logger.Level.WARNING, "anonymous clone refresh failed: " + e, e);
        }
    }


    /** The configured default branch, else the remote's HEAD symref. */
    private String resolveDefaultBranch() throws GitAPIException
    {
        if (configuredDefaultBranch.isPresent())
        {
            return configuredDefaultBranch.get();
        }
        Map<String, Ref> refs = Git.lsRemoteRepository().setRemote(repository.url())
                .setTimeout(gitTimeoutSeconds).callAsMap();
        Ref head = refs.get(Constants.HEAD);
        if (head != null && head.isSymbolic()
                && head.getTarget().getName().startsWith(Constants.R_HEADS))
        {
            return head.getTarget().getName().substring(Constants.R_HEADS.length());
        }
        throw new IllegalStateException("the remote does not advertise a default branch; "
                + "set editor.repository.default-branch");
    }
}
