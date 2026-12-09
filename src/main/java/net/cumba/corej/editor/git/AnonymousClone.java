package net.cumba.corej.editor.git;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.temporal.ChronoUnit;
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
import org.springframework.beans.factory.annotation.Autowired;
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
 * Every refresh first re-probes anonymous visibility, and acts on the probe's three answers
 * (PLAN-feature-rule-editor-anonymous-read-ui.md ANR-C9): {@code PUBLIC} refreshes the snapshot;
 * {@code NOT_PUBLIC} — the repository turned private, or moved — switches the mode off at once,
 * since such a repository must stop being served; {@code UNKNOWN} — the forge did not answer (down,
 * throttling, unreachable) — keeps the mode and the snapshot it serves, fetches nothing, and warns
 * on every refresh with how long the probe has gone unanswered, so a forge hiccup never ends the
 * mode. The scheduled refresh keeps probing while the configuration says on, so a mode a
 * {@code NOT_PUBLIC} answer switched off comes back by itself once the repository is public again
 * (ANR-Q4 (a)).
 * </p>
 *
 * <p>
 * A probe reads the ref advertisement; it is never a fetch. The store is fetched for this mode only
 * after a {@code PUBLIC} answer, so a private repository is never fetched on a schedule — only its
 * users' own tokens fetch it. What is served moves ONLY in a refresh, after its own probe answered
 * {@code PUBLIC} — never because an authenticated user's fetch moved the store — so an anonymous
 * reader never sees a commit the store received after the repository turned private. An anonymous
 * refresh fetches without credentials.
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

    private final InstantSource clock;

    private volatile boolean enabled;

    /** When the probe stopped answering; null while it answers. Guarded by {@code this}. */
    private @Nullable Instant unansweredSince;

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
    @Autowired
    public AnonymousClone(EditorProperties aProperties, ForgeClient aForge, SharedStore aStore,
            RefTrees aTrees)
    {
        this(aProperties, aForge, aStore, aTrees, InstantSource.system());
    }


    /** As the public constructor, with the clock that times an unanswered probe. */
    AnonymousClone(EditorProperties aProperties, ForgeClient aForge, SharedStore aStore,
            RefTrees aTrees, InstantSource aClock)
    {
        clock = aClock;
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


    /**
     * Whether the configuration asks for the mode ({@code editor.anonymous.enabled}), whatever the
     * probe says right now: with {@link #available()} false it tells "switched off for now" from
     * "not offered" (ANR-C8, {@code 401 ANONYMOUS_READ_OFF}).
     */
    public boolean configured()
    {
        return configured;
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
     * ten minutes) after the previous one ended, for as long as the configuration says on — also
     * while a {@code NOT_PUBLIC} answer has the mode off, so it comes back by itself once the
     * repository is public again (ANR-Q4 (a)). While it is off a refresh only probes: a private
     * repository is never fetched on a schedule, only its users' own tokens fetch it. A no-op while
     * {@code editor.anonymous.enabled} is false.
     */
    @Scheduled(fixedDelayString = "${editor.shared-store.refresh-interval:PT10M}",
            initialDelayString = "${editor.shared-store.refresh-interval:PT10M}")
    public void scheduledRefresh()
    {
        if (configured)
        {
            refresh();
        }
    }


    /**
     * Re-probes visibility and acts on the answer: {@code PUBLIC} refreshes the shared store
     * without credentials and moves the snapshot to the default branch's commit (switching the mode
     * on again after a {@code NOT_PUBLIC} answer had it off); {@code NOT_PUBLIC} switches the mode
     * off and drops the snapshot; {@code UNKNOWN} changes nothing, fetches nothing, and warns with
     * how long the probe has gone unanswered. Never throws: a failed fetch logs and keeps the
     * previous snapshot. A no-op while {@code editor.anonymous.enabled} is false: the configuration
     * decides whether the mode exists, a caller never switches it on.
     */
    public synchronized void refresh()
    {
        if (!configured)
        {
            return;
        }
        ForgeClient.Visibility visibility = forge.anonymousVisibility(repository);
        if (visibility == ForgeClient.Visibility.UNKNOWN)
        {
            unanswered();
            return;
        }
        unansweredSince = null;
        if (visibility == ForgeClient.Visibility.NOT_PUBLIC)
        {
            if (enabled)
            {
                LOG.log(System.Logger.Level.WARNING,
                        "anonymous read disabled: {0} is not anonymously readable (the repository "
                                + "may have turned private, moved or been renamed); it is served "
                                + "again once a refresh finds it public",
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
            if (!enabled)
            {
                LOG.log(System.Logger.Level.INFO,
                        "anonymous read enabled again: {0} is anonymously readable",
                        repository.url());
            }
            enabled = true;
        }
        catch (IOException | GitAPIException | RuntimeException e)
        {
            LOG.log(System.Logger.Level.WARNING, "anonymous clone refresh failed: " + e, e);
        }
    }


    /**
     * The probe got no answer: the mode and its snapshot stay as they are, and every such refresh
     * says so with how long the probe has gone unanswered.
     */
    private void unanswered()
    {
        Instant now = clock.instant();
        Instant since = unansweredSince;
        if (since == null)
        {
            since = now;
            unansweredSince = now;
        }
        Duration unanswered = Duration.between(since, now).truncatedTo(ChronoUnit.SECONDS);
        Snapshot served = snapshot;
        LOG.log(System.Logger.Level.WARNING,
                "anonymous read: the visibility probe of {0} got no answer (unanswered for {1}); "
                        + "{2} until it answers",
                repository.url(), unanswered,
                enabled && served != null
                        ? "the mode stays on, serving " + served.branch() + " at "
                                + served.commit().abbreviate(12).name()
                        : "nothing changes and nothing is fetched");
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
