package net.cumba.corej.editor.git;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import net.cumba.corej.editor.config.EditorProperties;
import org.eclipse.jgit.lib.ObjectId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The tree of a branch or tag, as readers get it (PLAN-bugfix-rule-editor-no-storage-for-readonly
 * 3.2): a {@link SnapshotSource} at the ref's commit over the {@link SharedStore} — a tree READ,
 * not files, so a ref under review costs no disk at all, and one source serves every reader of a
 * commit.
 *
 * <p>
 * There is no registry of refs and nothing to swap. A request reads the store's {@link StoreState}
 * once, resolves {@code commit = state.ref(key)} and asks {@link #source} for that commit; a fetch
 * publishes a new state, the next request resolves the new commit, and a request in flight keeps
 * the source it took (the store never drops an object). The memo holds a pointer and an id per
 * commit and is not capped — the refs are bounded by the state; entries nobody read for
 * {@code editor.shared-store.source-idle} are dropped by the retention sweep and made again on the
 * next read.
 * </p>
 */
@Component
public final class RefTrees
{

    /** A memoised source and when it was last handed out. */
    private static final class Entry
    {

        private final SnapshotSource source;

        private volatile Instant lastUsed;

        Entry(SnapshotSource aSource, Instant aNow)
        {
            source = aSource;
            lastUsed = aNow;
        }
    }

    private final Map<ObjectId, Entry> sources = new ConcurrentHashMap<>();

    private final Function<ObjectId, SnapshotSource> factory;

    private final Duration idle;

    private final InstantSource clock;

    /**
     * The trees of the injected store; a source idle for {@code editor.shared-store.source-idle} is
     * evictable.
     */
    @Autowired
    public RefTrees(SharedStore aStore, EditorProperties aProperties)
    {
        this(commit -> new SnapshotSource(aStore.repository(), commit),
                aProperties.getSharedStore().getSourceIdle(), InstantSource.system());
    }


    RefTrees(Function<ObjectId, SnapshotSource> aFactory, Duration aIdle, InstantSource aClock)
    {
        factory = aFactory;
        idle = aIdle;
        clock = aClock;
    }


    /**
     * The tree of a commit the caller resolved from a {@link StoreState}: the same source for every
     * caller of the same commit, made on the first call — once, however many arrive together.
     */
    public SnapshotSource source(ObjectId aCommit)
    {
        Instant now = clock.instant();
        Entry entry = sources.computeIfAbsent(aCommit.copy(),
                commit -> new Entry(factory.apply(commit), now));
        entry.lastUsed = now;
        return entry.source;
    }


    /** The commits a source is held for right now. */
    public Set<ObjectId> commits()
    {
        return Set.copyOf(sources.keySet());
    }


    /**
     * Drops the sources nobody asked for within the idle time; a request that still holds one keeps
     * reading it. Answers how many went.
     */
    public int evictIdle()
    {
        Instant cutoff = clock.instant().minus(idle);
        AtomicInteger evicted = new AtomicInteger();
        // the map's own conditional removal: an entry replaced meanwhile is not the one judged
        sources.entrySet().removeIf(e ->
        {
            boolean idleNow = e.getValue().lastUsed.isBefore(cutoff);
            if (idleNow)
            {
                evicted.incrementAndGet();
            }
            return idleNow;
        });
        return evicted.get();
    }
}
