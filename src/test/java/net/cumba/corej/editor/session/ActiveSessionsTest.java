package net.cumba.corej.editor.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

/** The per-user count of live sessions: from the login until the session ends, however it ends. */
class ActiveSessionsTest
{

    @Test
    void aSessionCountsFromItsLoginUntilItEnds()
    {
        ActiveSessions sessions = new ActiveSessions();
        assertTrue(sessions.away(7), "nobody is logged in");
        MockHttpSession first = new MockHttpSession();
        MockHttpSession second = new MockHttpSession();
        sessions.opened(first, 7);
        assertFalse(sessions.away(7));
        sessions.opened(second, 7);
        assertEquals(2, sessions.live(7), "two tabs that logged in separately");
        assertTrue(sessions.away(8), "another user is not counted with them");
        first.invalidate();
        assertEquals(1, sessions.live(7));
        assertFalse(sessions.away(7), "one session is still live");
        second.invalidate();
        assertEquals(0, sessions.live(7));
        assertTrue(sessions.away(7));
    }


    @Test
    void aSessionThatLogsInAgainCountsOnceAndForItsNewUser()
    {
        ActiveSessions sessions = new ActiveSessions();
        MockHttpSession session = new MockHttpSession();
        sessions.opened(session, 7);
        sessions.opened(session, 7);
        assertEquals(1, sessions.live(7), "the same session, logged in again: still one");
        sessions.opened(session, 8);
        assertTrue(sessions.away(7), "it stopped counting for the first user");
        assertEquals(1, sessions.live(8));
        session.removeAttribute(ActiveSessions.ATTRIBUTE);
        assertTrue(sessions.away(8), "unbound: no longer live");
        session.invalidate();
        assertEquals(0, sessions.live(8),
                "and the end of the session does not count it down twice");
    }
}
