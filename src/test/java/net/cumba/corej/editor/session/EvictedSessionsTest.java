package net.cumba.corej.editor.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.session.EvictedSessions.Reason;
import org.junit.jupiter.api.Test;

/**
 * The eviction tombstones (PLAN-feature-rule-editor-session-limits SLM-C4): answered once, expired
 * after the longest session lifetime, bounded.
 */
class EvictedSessionsTest
{

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.ofEpochSecond(1000));

    private final InstantSource clock = now::get;

    @Test
    void aTombstoneIsAnsweredOnce()
    {
        EvictedSessions evicted = new EvictedSessions(Duration.ofHours(8), clock);
        evicted.add("abc", AccessMode.EDIT, Reason.EDIT_LIMIT);
        assertEquals(Optional
                .of(new EvictedSessions.Eviction(AccessMode.EDIT, Reason.EDIT_LIMIT, now.get())),
                evicted.take("abc"));
        assertEquals(Optional.empty(), evicted.take("abc"));
        assertEquals(Optional.empty(), evicted.take("other"));
        assertEquals(Optional.empty(), evicted.take(null), "a request without a session id");
    }


    @Test
    void aTombstoneExpiresWithTheSessionLifetime()
    {
        EvictedSessions evicted = new EvictedSessions(Duration.ofHours(8), clock);
        evicted.add("old", AccessMode.READ_ONLY, Reason.USER_LIMIT);
        now.set(now.get().plus(Duration.ofHours(8)));
        assertEquals(Optional.empty(), evicted.take("old"), "the session would have timed out");

        evicted.add("a", AccessMode.EDIT, Reason.EDIT_LIMIT);
        now.set(now.get().plus(Duration.ofHours(9)));
        evicted.add("b", AccessMode.EDIT, Reason.EDIT_LIMIT);
        assertEquals(1, evicted.size(), "an addition purges the expired ones");
    }


    @Test
    void theMapIsBounded()
    {
        EvictedSessions evicted = new EvictedSessions(Duration.ofHours(8), clock);
        for (int i = 0; i <= EvictedSessions.MAX_ENTRIES; i++)
        {
            evicted.add("s" + i, AccessMode.EDIT, Reason.EDIT_LIMIT);
        }
        assertEquals(EvictedSessions.MAX_ENTRIES, evicted.size());
        assertEquals(Optional.empty(), evicted.take("s0"), "the oldest was dropped");
        assertTrue(evicted.take("s" + EvictedSessions.MAX_ENTRIES).isPresent());
    }


    /** The Spring constructor keeps a tombstone as long as the longer of the two lifetimes. */
    @Test
    void theLifetimeIsTheLongerSessionTimeout()
    {
        EditorProperties properties = new EditorProperties();
        properties.getLimits().setReadOnlySessionTimeout(Duration.ofHours(12));
        EvictedSessions evicted = new EvictedSessions(properties, Duration.ofHours(8), clock);
        evicted.add("ro", AccessMode.READ_ONLY, Reason.USER_LIMIT);
        now.set(now.get().plus(Duration.ofHours(10)));
        assertTrue(evicted.take("ro").isPresent(), "a read-only session may live 12 h");
    }
}
