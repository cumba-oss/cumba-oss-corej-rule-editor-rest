package net.cumba.corej.editor.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.session.EvictedSessions.Reason;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpSession;

/**
 * The registry of live logged-in sessions and the session limits (PLAN-bugfix-rule-editor-no-
 * storage-for-readonly 3.4; PLAN-feature-rule-editor-session-limits P2): a session counts from its
 * login until it ends, however it ends; admission decides the caps in one critical section, evicts
 * only for an admitted login and never invalidates under the registry's lock. Every scenario ends
 * with the per-user and per-mode counts equal to the entries.
 */
class ActiveSessionsTest
{

    private static final long NOW = 1_000_000_000_000L;

    private static final long ACTIVE = NOW - Duration.ofMinutes(1).toMillis();

    private static final long IDLE = NOW - Duration.ofMinutes(20).toMillis();

    /** A bound for every latch wait: a hang fails the test, it never parks the build. */
    private static final long WAIT_SECONDS = 10;

    private final InstantSource clock = InstantSource.fixed(Instant.ofEpochMilli(NOW));

    private final EvictedSessions evicted = new EvictedSessions(Duration.ofHours(8), clock);

    private ActiveSessions caps(int aMaxEdit, int aMaxReadOnly, int aMaxPerUser)
    {
        return new ActiveSessions(aMaxEdit, aMaxReadOnly, aMaxPerUser, Duration.ofMinutes(15),
                evicted, clock);
    }


    /** A login the way {@code LoginService} makes it: admit, establish, then evict. */
    private static TomcatLikeSession login(ActiveSessions aSessions, long aUser, AccessMode aMode,
            long aLastAccess)
    {
        TomcatLikeSession session = new TomcatLikeSession(aLastAccess);
        ActiveSessions.Admission admission = aSessions.admit(aUser, aMode, null);
        admission.establish(session);
        admission.evictVictims();
        return session;
    }


    /** A re-login on an existing session: admit, rotate the id, establish, then evict. */
    private static void relogin(ActiveSessions aSessions, TomcatLikeSession aSession, long aUser,
            AccessMode aMode)
    {
        ActiveSessions.Admission admission = aSessions.admit(aUser, aMode, aSession);
        aSession.changeId();
        admission.establish(aSession);
        admission.evictVictims();
    }


    private static void assertSessionsFull(Runnable aLogin)
    {
        EditorException refused = assertThrows(EditorException.class, aLogin::run);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.status());
        assertEquals("SESSIONS_FULL", refused.code());
    }


    /** The per-user and per-mode counts equal the entries (design 1: one structure). */
    private static void assertConsistent(ActiveSessions aSessions, long... aUsers)
    {
        int perUser = 0;
        for (long u : aUsers)
        {
            perUser += aSessions.live(u);
        }
        assertEquals(aSessions.size(), perUser, "the per-user counts are the entries");
        assertEquals(aSessions.size(),
                aSessions.live(AccessMode.EDIT) + aSessions.live(AccessMode.READ_ONLY),
                "the per-mode counts are the entries");
    }


    @Test
    void aSessionCountsFromItsLoginUntilItEnds()
    {
        ActiveSessions sessions = new ActiveSessions();
        assertTrue(sessions.away(7), "nobody is logged in");
        MockHttpSession first = new MockHttpSession();
        MockHttpSession second = new MockHttpSession();
        sessions.opened(first, 7, AccessMode.EDIT);
        assertFalse(sessions.away(7));
        sessions.opened(second, 7, AccessMode.EDIT);
        assertEquals(2, sessions.live(7));
        assertTrue(sessions.away(8), "another user is not counted with them");

        first.invalidate(); // logout, or the idle timeout
        assertFalse(sessions.away(7), "one session is still live");

        second.invalidate();
        assertTrue(sessions.away(7));
        assertConsistent(sessions, 7, 8);
    }


    @Test
    void aSessionThatLogsInAgainCountsOnceForItsLastUser()
    {
        ActiveSessions sessions = new ActiveSessions();
        MockHttpSession session = new MockHttpSession();
        sessions.opened(session, 7, AccessMode.EDIT);
        sessions.opened(session, 7, AccessMode.EDIT);
        assertEquals(1, sessions.live(7), "the same session is counted once");
        sessions.opened(session, 8, AccessMode.EDIT);
        assertTrue(sessions.away(7), "it stopped counting for the first user");
        assertEquals(1, sessions.live(8));
        session.removeAttribute(ActiveSessions.ATTRIBUTE);
        assertTrue(sessions.away(8), "unbound: no longer live");
        assertConsistent(sessions, 7, 8);
    }


    /** SLM-C2: an author with only a read-only session open is still present. */
    @Test
    void awayCountsBothModes()
    {
        ActiveSessions sessions = caps(0, 0, 0);
        TomcatLikeSession reading = login(sessions, 7, AccessMode.READ_ONLY, ACTIVE);
        assertFalse(sessions.away(7));
        assertEquals(1, sessions.live(AccessMode.READ_ONLY));
        assertEquals(0, sessions.live(AccessMode.EDIT));
        reading.invalidate();
        assertTrue(sessions.away(7));
        assertConsistent(sessions, 7);
    }


    /** No caps (SL-Q2 (a)): every login is admitted and nothing is evicted. */
    @Test
    void withoutCapsEveryLoginIsAdmitted()
    {
        ActiveSessions sessions = caps(0, 0, 0);
        List<TomcatLikeSession> all = new ArrayList<>();
        for (int i = 0; i < 20; i++)
        {
            all.add(login(sessions, 7, i % 2 == 0 ? AccessMode.EDIT : AccessMode.READ_ONLY, IDLE));
        }
        assertEquals(20, sessions.live(7));
        assertTrue(all.stream().allMatch(TomcatLikeSession::isValid));
        assertConsistent(sessions, 7);
    }


    /**
     * SL-Q3 (c): at the read-only cap a read-only login is refused, whatever the others' idling.
     */
    @Test
    void theReadOnlyCapRefuses()
    {
        ActiveSessions sessions = caps(0, 2, 0);
        TomcatLikeSession a = login(sessions, 1, AccessMode.READ_ONLY, IDLE);
        TomcatLikeSession b = login(sessions, 2, AccessMode.READ_ONLY, IDLE);
        assertSessionsFull(() -> sessions.admit(3, AccessMode.READ_ONLY, null));
        assertTrue(a.isValid() && b.isValid(), "nobody was evicted for a read-only login");
        assertEquals(0, evicted.size());
        login(sessions, 3, AccessMode.EDIT, ACTIVE); // the edit cap is a separate one
        assertConsistent(sessions, 1, 2, 3);
    }


    /** The mode split: a full read-only cap does not refuse an edit login, nor the other way. */
    @Test
    void theCapsAreSeparatePerMode()
    {
        ActiveSessions sessions = caps(1, 1, 0);
        login(sessions, 1, AccessMode.READ_ONLY, ACTIVE);
        login(sessions, 2, AccessMode.EDIT, ACTIVE);
        assertEquals(1, sessions.live(AccessMode.READ_ONLY));
        assertEquals(1, sessions.live(AccessMode.EDIT));
        assertSessionsFull(() -> sessions.admit(3, AccessMode.READ_ONLY, null));
        assertSessionsFull(() -> sessions.admit(3, AccessMode.EDIT, null));
        assertConsistent(sessions, 1, 2, 3);
    }


    /**
     * SL-Q3 (c): at the edit cap an edit login evicts the least recently used IDLE edit session —
     * never a read-only one, never an active one — and is refused when none is idle.
     */
    @Test
    void theEditCapEvictsOnlyAnIdleEditSession()
    {
        ActiveSessions sessions = caps(2, 0, 0);
        TomcatLikeSession reader = login(sessions, 9, AccessMode.READ_ONLY, IDLE - 60_000);
        TomcatLikeSession active = login(sessions, 1, AccessMode.EDIT, ACTIVE);
        TomcatLikeSession alsoActive = login(sessions, 2, AccessMode.EDIT, NOW);
        assertSessionsFull(() -> sessions.admit(3, AccessMode.EDIT, null));
        assertTrue(active.isValid() && alsoActive.isValid() && reader.isValid(),
                "an active author is never thrown out by another");

        active.accessedAt(IDLE);
        String idleId = active.getId();
        TomcatLikeSession third = login(sessions, 3, AccessMode.EDIT, NOW);
        assertFalse(active.isValid(), "the idle edit session was evicted");
        assertTrue(alsoActive.isValid() && reader.isValid() && third.isValid());
        assertTrue(sessions.away(1), "its author is away now, as after a timeout");
        assertEquals(2, sessions.live(AccessMode.EDIT));
        assertEquals(Optional.of(new EvictedSessions.Eviction(AccessMode.EDIT, Reason.EDIT_LIMIT,
                Instant.ofEpochMilli(NOW))), evicted.take(idleId));
        assertConsistent(sessions, 1, 2, 3, 9);
    }


    /** The least recently used idle one goes first. */
    @Test
    void theEditCapEvictsTheLeastRecentlyUsedIdleSession()
    {
        ActiveSessions sessions = caps(2, 0, 0);
        TomcatLikeSession newer = login(sessions, 1, AccessMode.EDIT, IDLE);
        TomcatLikeSession older = login(sessions, 2, AccessMode.EDIT, IDLE - 60_000);
        login(sessions, 3, AccessMode.EDIT, NOW);
        assertFalse(older.isValid());
        assertTrue(newer.isValid());
        assertConsistent(sessions, 1, 2, 3);
    }


    /** SL-Q3's refinement: the per-user cap evicts that user's own least recently used session. */
    @Test
    void thePerUserCapEvictsTheUsersOwnLeastRecentlyUsedSession()
    {
        ActiveSessions sessions = caps(0, 0, 2);
        TomcatLikeSession oldest = login(sessions, 7, AccessMode.READ_ONLY, ACTIVE - 60_000);
        TomcatLikeSession newer = login(sessions, 7, AccessMode.EDIT, ACTIVE);
        TomcatLikeSession other = login(sessions, 8, AccessMode.EDIT, IDLE - 60_000);
        String oldestId = oldest.getId();

        TomcatLikeSession third = login(sessions, 7, AccessMode.EDIT, NOW);
        assertFalse(oldest.isValid(), "the user's own LRU session, in either mode, even active");
        assertTrue(newer.isValid() && third.isValid() && other.isValid(),
                "another user's session is never a per-user victim");
        assertEquals(2, sessions.live(7));
        EvictedSessions.Eviction tombstone = evicted.take(oldestId).orElseThrow();
        assertEquals(Reason.USER_LIMIT, tombstone.reason());
        assertEquals(AccessMode.READ_ONLY, tombstone.mode());
        assertEquals(Optional.empty(), evicted.take(oldestId), "answered once");
        assertConsistent(sessions, 7, 8);
    }


    /**
     * RV-Q42-Q43 M4: a refused login evicts nothing. U holds two edit sessions at a per-user cap of
     * 2 and asks for a read-only one while the read-only cap is full: (ii) would evict one of U's
     * sessions, (iii) refuses — U keeps both.
     */
    @Test
    void aRefusedLoginEvictsNothing()
    {
        ActiveSessions sessions = caps(0, 1, 2);
        TomcatLikeSession first = login(sessions, 7, AccessMode.EDIT, IDLE);
        TomcatLikeSession second = login(sessions, 7, AccessMode.EDIT, IDLE);
        login(sessions, 8, AccessMode.READ_ONLY, IDLE);
        assertSessionsFull(() -> sessions.admit(7, AccessMode.READ_ONLY, null));
        assertTrue(first.isValid() && second.isValid(), "U keeps both edit sessions");
        assertEquals(2, sessions.live(7));
        assertEquals(0, evicted.size(), "no tombstone was written");
        assertConsistent(sessions, 7, 8);
    }


    /**
     * Design 2 (iii): a same-mode victim of the per-user cap counts as freed for the server-wide
     * cap, so a user replacing their own idle edit session at a full edit cap is admitted.
     */
    @Test
    void aSameModePerUserVictimFreesTheModeSlot()
    {
        ActiveSessions sessions = caps(2, 0, 1);
        TomcatLikeSession mine = login(sessions, 7, AccessMode.EDIT, ACTIVE);
        TomcatLikeSession theirs = login(sessions, 8, AccessMode.EDIT, NOW);
        login(sessions, 7, AccessMode.EDIT, NOW);
        assertFalse(mine.isValid());
        assertTrue(theirs.isValid(), "the other author is not touched");
        assertEquals(2, sessions.live(AccessMode.EDIT));
        assertConsistent(sessions, 7, 8);
    }


    /** RV-Q42-Q43 M3: re-login in the same session, then logout — no slot leaks. */
    @Test
    void reloginThenLogoutLeavesNothing()
    {
        ActiveSessions sessions = caps(0, 0, 0);
        TomcatLikeSession session = login(sessions, 7, AccessMode.EDIT, ACTIVE);
        relogin(sessions, session, 7, AccessMode.EDIT);
        assertEquals(1, sessions.live(7), "the re-login replaced its own slot");
        assertConsistent(sessions, 7);

        session.invalidate(); // logout
        assertEquals(0, sessions.live(7));
        assertEquals(0, sessions.live(AccessMode.EDIT));
        assertTrue(sessions.away(7));
        assertEquals(0, sessions.size(), "no orphaned entry");
    }


    /** SLM-C3: a re-login by the same user in the same mode is never refused, never doubles. */
    @Test
    void aSameUserSameModeReloginIsNeverRefused()
    {
        ActiveSessions sessions = caps(1, 1, 1);
        TomcatLikeSession session = login(sessions, 7, AccessMode.READ_ONLY, ACTIVE);
        relogin(sessions, session, 7, AccessMode.READ_ONLY);
        relogin(sessions, session, 7, AccessMode.READ_ONLY);
        assertTrue(session.isValid());
        assertEquals(1, sessions.live(AccessMode.READ_ONLY));
        assertEquals(0, evicted.size());
        assertConsistent(sessions, 7);
    }


    /**
     * RV-Q42-Q43 M2: a re-login with a push token after a read-only login is a new edit login —
     * admitted only if the edit cap allows; refused, the read-only slot stays.
     */
    @Test
    void anEditReloginOnAReadOnlySessionMeetsTheEditCap()
    {
        ActiveSessions sessions = caps(1, 0, 0);
        TomcatLikeSession author = login(sessions, 8, AccessMode.EDIT, NOW);
        TomcatLikeSession session = login(sessions, 7, AccessMode.READ_ONLY, ACTIVE);
        assertSessionsFull(() -> sessions.admit(7, AccessMode.EDIT, session));
        assertTrue(session.isValid() && author.isValid());
        assertEquals(1, sessions.live(AccessMode.READ_ONLY), "the read-only slot is kept");
        assertEquals(1, sessions.live(AccessMode.EDIT));

        author.invalidate();
        relogin(sessions, session, 7, AccessMode.EDIT);
        assertEquals(0, sessions.live(AccessMode.READ_ONLY), "its read-only slot was released");
        assertEquals(1, sessions.live(AccessMode.EDIT));
        assertConsistent(sessions, 7, 8);
    }


    /**
     * RV-Q42-Q43 M2: another user's re-login on a reused session counts against THAT user's cap.
     */
    @Test
    void anotherUsersReloginOnAReusedSessionCountsForThatUser()
    {
        ActiveSessions sessions = caps(0, 0, 1);
        TomcatLikeSession vsOwn = login(sessions, 8, AccessMode.EDIT, ACTIVE);
        TomcatLikeSession shared = login(sessions, 7, AccessMode.EDIT, NOW);
        relogin(sessions, shared, 8, AccessMode.EDIT);
        assertFalse(vsOwn.isValid(), "user 8 was at their cap: their own other session went");
        assertTrue(shared.isValid());
        assertTrue(sessions.away(7), "the reused session stopped counting for user 7");
        assertEquals(1, sessions.live(8));
        assertConsistent(sessions, 7, 8);
    }


    /** Logout, the idle timeout and an invalidation each free a slot. */
    @Test
    void anEndedSessionFreesItsSlot()
    {
        ActiveSessions sessions = caps(0, 1, 0);
        TomcatLikeSession first = login(sessions, 1, AccessMode.READ_ONLY, ACTIVE);
        assertSessionsFull(() -> sessions.admit(2, AccessMode.READ_ONLY, null));
        first.invalidate(); // the container's expiry is an invalidation under the monitor
        TomcatLikeSession second = login(sessions, 2, AccessMode.READ_ONLY, ACTIVE);
        second.removeAttribute(ActiveSessions.ATTRIBUTE);
        login(sessions, 3, AccessMode.READ_ONLY, ACTIVE);
        assertEquals(1, sessions.live(AccessMode.READ_ONLY));
        assertConsistent(sessions, 1, 2, 3);
    }


    /**
     * RV-Q42-Q43 H1: a session whose last access cannot be read is being expired — it is skipped:
     * neither counted nor chosen.
     */
    @Test
    void aDyingSessionIsSkipped()
    {
        ActiveSessions sessions = caps(1, 0, 0);
        TomcatLikeSession dying = login(sessions, 1, AccessMode.EDIT, IDLE - 60_000);
        dying.lastAccessHook = () ->
        {
            throw new IllegalStateException("being expired");
        };
        TomcatLikeSession idle = login(sessions, 2, AccessMode.EDIT, IDLE);
        // the dying one is not counted, so the second login fit; the third evicts the idle one
        TomcatLikeSession third = login(sessions, 3, AccessMode.EDIT, NOW);
        assertFalse(idle.isValid(), "the readable idle session was the victim");
        assertTrue(dying.isValid(), "the dying one was never chosen");
        assertTrue(sessions.away(1), "an invalid session is dropped: a dead session is away");
        assertTrue(third.isValid());
        assertConsistent(sessions, 1, 2, 3);
    }


    /**
     * T2 lane 1 MEDIUM-2: a re-login on a session another login's admission has just chosen as its
     * victim is answered SESSION_EVICTED — not admitted as a new login that ends yet another one.
     */
    @Test
    void aReloginOnASessionBeingEvictedIsTold()
    {
        ActiveSessions sessions = caps(0, 0, 1);
        TomcatLikeSession first = login(sessions, 7, AccessMode.EDIT, ACTIVE);
        ActiveSessions.Admission second = sessions.admit(7, AccessMode.EDIT, null);
        EditorException told = assertThrows(EditorException.class,
                () -> sessions.admit(7, AccessMode.EDIT, first));
        assertEquals(HttpStatus.UNAUTHORIZED, told.status());
        assertEquals("SESSION_EVICTED", told.code());
        assertEquals("USER_LIMIT", told.details().get("reason"));
        TomcatLikeSession other = new TomcatLikeSession(NOW);
        second.establish(other);
        second.evictVictims();
        assertFalse(first.isValid());
        assertTrue(other.isValid());
        assertEquals(1, sessions.live(7));
        assertConsistent(sessions, 7);
    }


    /**
     * T2 lane 1 MEDIUM-2: Tomcat's setAttribute is not atomic with expire(): a session expired
     * between the slot's binding and its storing never unbinds it. The admission notices and does
     * not count it — else the user stays present (their workspace never evicted) until a restart.
     */
    @Test
    void aSessionExpiredWhileItsSlotIsBoundIsNotCounted()
    {
        ActiveSessions sessions = caps(0, 0, 0);
        TomcatLikeSession session = new TomcatLikeSession(NOW);
        session.afterBindHook = session::invalidate;
        ActiveSessions.Admission admission = sessions.admit(7, AccessMode.EDIT, null);
        admission.establish(session);
        admission.evictVictims();
        assertFalse(session.isValid());
        assertTrue(sessions.away(7), "the dead session's slot is not counted");
        assertEquals(0, sessions.size());
    }


    /**
     * The per-user cap's own refusal: every other session of the user is itself still logging in
     * (reserved, never a victim) — 503 SESSIONS_FULL scoped to the user (T2 lane 2 L1).
     */
    @Test
    void aUserWhoseOtherSessionIsStillLoggingInIsRefused()
    {
        ActiveSessions sessions = caps(0, 0, 1);
        sessions.admit(7, AccessMode.EDIT, null); // reserved, not established yet
        EditorException refused = assertThrows(EditorException.class,
                () -> sessions.admit(7, AccessMode.READ_ONLY, null));
        assertEquals("SESSIONS_FULL", refused.code());
        assertEquals("USER", refused.details().get("scope"));
        assertEquals(1, refused.details().get("limit"));
        assertEquals(1, sessions.live(7), "nothing changed");
    }


    /** T2 lane 1 LOW-1: a released admission restores a victim only where its cap has room. */
    @Test
    void aReleaseNeverExceedsACap()
    {
        ActiveSessions sessions = caps(0, 1, 1);
        TomcatLikeSession reading = login(sessions, 7, AccessMode.READ_ONLY, ACTIVE);
        String readingId = reading.getId();
        ActiveSessions.Admission edit = sessions.admit(7, AccessMode.EDIT, null);
        assertEquals(1, edit.victimCount(), "the user's read-only session is its per-user victim");
        TomcatLikeSession other = login(sessions, 8, AccessMode.READ_ONLY, NOW); // took the slot

        edit.release(); // the edit login failed after its admission
        assertFalse(reading.isValid(), "no room to restore it: it is ended as planned");
        assertEquals(1, sessions.live(AccessMode.READ_ONLY), "the read-only cap holds");
        assertTrue(other.isValid());
        assertEquals(Reason.USER_LIMIT, evicted.take(readingId).orElseThrow().reason());
        assertConsistent(sessions, 7, 8);
    }


    /** T2 lane 1 NIT-1: a victim that ended by itself before its eviction is told it expired. */
    @Test
    void aVictimThatEndsByItselfLosesItsTombstone()
    {
        ActiveSessions sessions = caps(1, 0, 0);
        TomcatLikeSession idle = login(sessions, 1, AccessMode.EDIT, IDLE);
        String idleId = idle.getId();
        ActiveSessions.Admission admission = sessions.admit(2, AccessMode.EDIT, null);
        idle.invalidate(); // its own timeout, between the admission and the eviction
        admission.establish(new TomcatLikeSession(NOW));
        admission.evictVictims();
        assertEquals(Optional.empty(), evicted.take(idleId));
        assertConsistent(sessions, 1, 2);
    }


    /** The reservation is undone when the login fails after the admission. */
    @Test
    void aReleasedAdmissionRestoresEverything()
    {
        ActiveSessions sessions = caps(1, 0, 0);
        TomcatLikeSession idle = login(sessions, 1, AccessMode.EDIT, IDLE);
        String idleId = idle.getId();
        ActiveSessions.Admission admission = sessions.admit(2, AccessMode.EDIT, null);
        assertEquals(1, admission.victimCount());
        assertTrue(sessions.away(1), "the victim's entry was removed under the lock");

        admission.release(); // the login failed before establishing the session
        assertTrue(idle.isValid(), "nothing was invalidated");
        assertFalse(sessions.away(1), "the victim counts again");
        assertTrue(sessions.away(2), "the reserved slot is free");
        assertEquals(Optional.empty(), evicted.take(idleId), "its tombstone was removed");
        assertConsistent(sessions, 1, 2);
    }


    /**
     * SLM-C3: N concurrent read-only logins at a cap of K admit exactly K — the whole admission is
     * one critical section.
     */
    @Test
    void concurrentLoginsAdmitExactlyTheCap() throws InterruptedException
    {
        int threads = 16;
        int cap = 5;
        ActiveSessions sessions = caps(0, cap, 0);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger admitted = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        List<Thread> all = new ArrayList<>();
        for (int i = 0; i < threads; i++)
        {
            long user = i;
            Thread t = Thread.ofPlatform().daemon().start(() ->
            {
                try
                {
                    if (!start.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    {
                        return;
                    }
                    sessions.admit(user, AccessMode.READ_ONLY, null);
                    admitted.incrementAndGet();
                }
                catch (EditorException e)
                {
                    refused.incrementAndGet();
                }
                catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                }
            });
            all.add(t);
        }
        start.countDown();
        for (Thread t : all)
        {
            t.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        }
        assertEquals(cap, admitted.get());
        assertEquals(threads - cap, refused.get());
        assertEquals(cap, sessions.live(AccessMode.READ_ONLY));
    }


    /**
     * SLM-C3, the decisive interleaving forced by a latch: login A is stopped INSIDE its admission
     * (in the last-access read of an existing session, under the registry's lock) while login B
     * asks for the last slot. B must wait for A's decision and be refused; without the one critical
     * section both would see a free slot and both be admitted.
     */
    @Test
    void aLoginInsideItsAdmissionHoldsOffTheNext() throws InterruptedException
    {
        ActiveSessions sessions = caps(0, 2, 0);
        TomcatLikeSession existing = login(sessions, 9, AccessMode.READ_ONLY, ACTIVE);
        CountDownLatch aInside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> aThread = new AtomicReference<>();
        existing.lastAccessHook = () ->
        {
            if (Thread.currentThread() == aThread.get())
            {
                aInside.countDown();
                awaitQuietly(release);
            }
        };
        AtomicReference<Object> aResult = new AtomicReference<>();
        AtomicReference<Object> bResult = new AtomicReference<>();
        Thread a = Thread.ofPlatform().daemon().unstarted(() -> aResult.set(attempt(sessions, 1)));
        aThread.set(a);
        a.start();
        assertTrue(aInside.await(WAIT_SECONDS, TimeUnit.SECONDS), "A reached its decision");
        Thread b = Thread.ofPlatform().daemon().start(() -> bResult.set(attempt(sessions, 2)));
        awaitState(b, Thread.State.BLOCKED); // B waits on the registry's lock
        release.countDown();
        a.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        b.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertEquals("admitted", aResult.get());
        assertEquals("SESSIONS_FULL", bResult.get());
        assertEquals(2, sessions.live(AccessMode.READ_ONLY));
    }


    /**
     * RV-Q42-Q43 H1, forced by a latch: the container expires the victim session while holding its
     * monitor (thread X) and its unbinding waits for the registry's lock, while an edit login
     * (thread T) chooses that very session as its victim inside the lock. The victim is invalidated
     * only after the lock is released: no deadlock, and the login is admitted.
     */
    @Test
    void anExpiryHoldingTheVictimsMonitorDoesNotDeadlockTheAdmission() throws InterruptedException
    {
        ActiveSessions sessions = caps(1, 0, 0);
        TomcatLikeSession victim = login(sessions, 1, AccessMode.EDIT, IDLE);
        CountDownLatch xHoldsMonitor = new CountDownLatch(1);
        CountDownLatch tInsideLock = new CountDownLatch(1);
        AtomicReference<Thread> xThread = new AtomicReference<>();
        AtomicReference<Thread> tThread = new AtomicReference<>();
        victim.lastAccessHook = () ->
        {
            if (Thread.currentThread() == tThread.get())
            {
                tInsideLock.countDown();
                // hold the registry's lock until the expirer waits for it
                awaitState(xThread.get(), Thread.State.BLOCKED);
            }
        };
        Thread x = Thread.ofPlatform().daemon().unstarted(() ->
        {
            synchronized (victim)
            {
                xHoldsMonitor.countDown();
                awaitQuietly(tInsideLock);
                try
                {
                    victim.invalidate(); // re-entrant: unbinds under the monitor
                }
                catch (IllegalStateException ignored)
                {
                    // not expected on this path, but harmless
                }
            }
        });
        xThread.set(x);
        x.start();
        assertTrue(xHoldsMonitor.await(WAIT_SECONDS, TimeUnit.SECONDS));
        AtomicReference<Object> tResult = new AtomicReference<>();
        Thread t = Thread.ofPlatform().daemon().unstarted(() ->
        {
            TomcatLikeSession mine = new TomcatLikeSession(NOW);
            try
            {
                ActiveSessions.Admission admission = sessions.admit(2, AccessMode.EDIT, null);
                admission.establish(mine);
                admission.evictVictims();
                tResult.set("admitted");
            }
            catch (EditorException e)
            {
                tResult.set(e.code());
            }
        });
        tThread.set(t);
        t.start();
        t.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        x.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        if (t.isAlive() || x.isAlive())
        {
            fail("deadlock: the admission (" + t.getState() + ") and the expirer (" + x.getState()
                    + ") are stuck");
        }
        assertEquals("admitted", tResult.get());
        assertFalse(victim.isValid());
        assertTrue(sessions.away(1));
        assertEquals(1, sessions.live(AccessMode.EDIT));
        assertConsistent(sessions, 1, 2);
    }


    private static Object attempt(ActiveSessions aSessions, long aUser)
    {
        try
        {
            aSessions.admit(aUser, AccessMode.READ_ONLY, null);
            return "admitted";
        }
        catch (EditorException e)
        {
            return e.code();
        }
    }


    private static void awaitQuietly(CountDownLatch aLatch)
    {
        try
        {
            if (!aLatch.await(WAIT_SECONDS, TimeUnit.SECONDS))
            {
                throw new IllegalStateException("latch not released in time");
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }


    /** Waits (bounded) until {@code aThread} is in {@code aState}. */
    private static void awaitState(Thread aThread, Thread.State aState)
    {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (aThread.getState() != aState)
        {
            if (System.nanoTime() > end)
            {
                throw new IllegalStateException(aThread + " never reached " + aState);
            }
            Thread.onSpinWait();
        }
    }
}
