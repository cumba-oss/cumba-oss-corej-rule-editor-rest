package net.cumba.corej.editor.session;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import net.cumba.corej.editor.config.EditorProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The ids of the sessions the session limits evicted (PLAN-feature-rule-editor-session-limits
 * SLM-C4): the evicted client's next request that reaches the authentication entry point answers
 * {@code 401 SESSION_EVICTED} instead of {@code UNAUTHENTICATED}, so the SPA can say why its
 * session ended. A tombstone is removed when it is answered, and expires after the longest session
 * lifetime (after that the session would have timed out anyway); the map is bounded, so it cannot
 * grow without end — beyond {@link #MAX_ENTRIES} the oldest tombstone is dropped, and its client
 * merely reads {@code UNAUTHENTICATED}.
 *
 * <p>
 * Called under {@link ActiveSessions}' lock: it never calls into a session.
 * </p>
 */
@Component
public final class EvictedSessions
{

    /** The most tombstones kept at once. */
    static final int MAX_ENTRIES = 10_000;

    /** Why a session was evicted. */
    public enum Reason
    {
        /** Its user opened a session beyond {@code editor.limits.max-sessions-per-user}. */
        USER_LIMIT,
        /** It was idle when an edit login met {@code editor.limits.max-edit-sessions}. */
        EDIT_LIMIT
    }


    /** One evicted session: its mode, why, and when. */
    public record Eviction(AccessMode mode, Reason reason, Instant at)
    {
    }

    private final Duration ttl;

    private final InstantSource clock;

    /** Insertion order = eviction order, so the first entry is the oldest. */
    private final Map<String, Eviction> byId = new LinkedHashMap<>();

    /**
     * The Spring constructor: tombstones live as long as the longest session —
     * {@code server.servlet.session.timeout} or the read-only one, whichever is longer.
     */
    @Autowired
    public EvictedSessions(EditorProperties aProperties,
            @Value("${server.servlet.session.timeout:8h}") Duration aSessionTimeout,
            InstantSource aClock)
    {
        this(longer(aSessionTimeout,
                aProperties.getLimits().effectiveReadOnlySessionTimeout(aSessionTimeout)), aClock);
    }


    /** Tombstones that live {@code aTtl}. */
    public EvictedSessions(Duration aTtl, InstantSource aClock)
    {
        ttl = aTtl;
        clock = aClock;
    }


    private static Duration longer(Duration aFirst, Duration aSecond)
    {
        return aFirst.compareTo(aSecond) >= 0 ? aFirst : aSecond;
    }


    /** Records that the session {@code aSessionId} was evicted. */
    public synchronized void add(String aSessionId, AccessMode aMode, Reason aReason)
    {
        Instant now = clock.instant();
        purge(now);
        byId.remove(aSessionId);
        byId.put(aSessionId, new Eviction(aMode, aReason, now));
        Iterator<String> oldest = byId.keySet().iterator();
        while (byId.size() > MAX_ENTRIES && oldest.hasNext())
        {
            oldest.next();
            oldest.remove();
        }
    }


    /**
     * Takes the tombstone of {@code aSessionId}: the eviction once, then empty (an expired one is
     * empty too).
     */
    public synchronized Optional<Eviction> take(String aSessionId)
    {
        if (aSessionId == null)
        {
            return Optional.empty();
        }
        Eviction e = byId.remove(aSessionId);
        return e == null || expired(e, clock.instant()) ? Optional.empty() : Optional.of(e);
    }


    /** Forgets {@code aSessionId}'s tombstone: its login was undone after all. */
    synchronized void forget(String aSessionId)
    {
        byId.remove(aSessionId);
    }


    /** How many tombstones are kept right now. */
    synchronized int size()
    {
        return byId.size();
    }


    private boolean expired(Eviction aEviction, Instant aNow)
    {
        return !aEviction.at().plus(ttl).isAfter(aNow);
    }


    /** Drops the expired tombstones: they are in eviction order, so the first live one ends it. */
    private void purge(Instant aNow)
    {
        Iterator<Eviction> it = byId.values().iterator();
        while (it.hasNext())
        {
            if (!expired(it.next(), aNow))
            {
                return;
            }
            it.remove();
        }
    }
}
