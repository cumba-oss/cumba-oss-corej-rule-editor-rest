package net.cumba.corej.editor.session;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.session.EvictedSessions.Reason;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The live logged-in sessions — who holds them, in which mode — and the caps on how many there may
 * be (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4, ⚑ RO-C8;
 * PLAN-feature-rule-editor-session-limits). A workspace is evicted or expired only while its user
 * is away — a user who is logged in never loses the workspace under their open tabs.
 *
 * <p>
 * A session counts from its login until it ends, however it ends: logout, the idle timeout, an
 * invalidation by the server, or an eviction by the session limits. The entry rides on a session
 * attribute that is told when it is unbound ({@link HttpSessionBindingListener}), so the container
 * does the bookkeeping and a session that merely times out is not forgotten. An entry is keyed by
 * that attribute object, never by the session id: a re-login rotates the id before the new
 * attribute is bound, and the container binds the new attribute before it unbinds the old one.
 * Sessions are never persisted (§5.1.4), so after a restart every count starts at zero, like the
 * sessions themselves.
 * </p>
 *
 * <p>
 * <b>Admission</b> ({@link #admit}, SLM-C3) is one critical section on the registry: the whole
 * admission is decided first — the per-user cap (evict that user's least recently used other
 * session), then the server-wide cap of the mode (read-only: refuse; edit: evict the least recently
 * used edit session idle for at least {@code editor.limits.evict-idle-session}, else refuse) — and
 * only an admitted login reserves its slot and marks its victims removed. ⛔ The victims are
 * invalidated only after the lock is released ({@link Admission#evictVictims()}): the container
 * expires a session while holding that session's monitor and then unbinds its attributes, which
 * enters this lock — an invalidation under the lock would deadlock against the container's expirer
 * on exactly the idle session that is the likeliest victim. Under the lock a session is only asked
 * for its id and its last access, neither of which takes its monitor.
 * </p>
 */
@Component
public final class ActiveSessions
{

    /** The session attribute the presence marker lives under. */
    static final String ATTRIBUTE = ActiveSessions.class.getName();

    private static final Logger LOG = LoggerFactory.getLogger(ActiveSessions.class);

    private final int maxEdit;

    private final int maxReadOnly;

    private final int maxPerUser;

    private final Duration evictIdle;

    private final EvictedSessions evicted;

    private final InstantSource clock;

    private final Object lock = new Object();

    /** The counted entries, oldest first. Guarded by {@link #lock}. */
    private final Set<Presence> entries = new LinkedHashSet<>();

    /** Where a presence is in its life. Every transition happens under {@link #lock}. */
    private enum State
    {
        /** Made by {@link #opened}, not bound yet: not counted. */
        NEW,
        /** Admitted by {@link #admit}, not bound yet: counted, cannot be evicted. */
        RESERVED,
        /** Bound to its session: counted. */
        LIVE,
        /** Replaced by an admitted re-login on its own session: not counted, still bound. */
        SUPERSEDED,
        /** Chosen as a victim of an admitted login: not counted, invalidated after the lock. */
        EVICTED,
        /** Ended: never counted again. */
        GONE
    }


    /** One logged-in session of one user in one mode: counts while it is bound to its session. */
    private final class Presence implements HttpSessionBindingListener
    {

        private final long userId;

        private final AccessMode mode;

        /** Guarded by {@link #lock}. */
        private State state;

        /** The session it is bound to; null until then. Guarded by {@link #lock}. */
        private @Nullable HttpSession session;

        /** Why it was evicted, once it is {@link State#EVICTED}. Guarded by {@link #lock}. */
        private @Nullable Reason evictedFor;

        Presence(long aUserId, AccessMode aMode, State aState)
        {
            userId = aUserId;
            mode = aMode;
            state = aState;
        }


        @Override
        public void valueBound(HttpSessionBindingEvent aEvent)
        {
            synchronized (lock)
            {
                if (state == State.NEW || state == State.RESERVED)
                {
                    state = State.LIVE;
                    session = aEvent.getSession();
                    entries.add(this);
                }
            }
        }


        /**
         * Idempotent: an entry an eviction or a re-login already removed is not removed twice. The
         * container calls it holding the session's monitor while it expires the session.
         */
        @Override
        public void valueUnbound(HttpSessionBindingEvent aEvent)
        {
            synchronized (lock)
            {
                entries.remove(this);
                state = State.GONE;
            }
        }
    }


    /** A session an admitted login ends, with what its tombstone says. */
    private record Victim(Presence presence, HttpSession session, String sessionId, Reason reason)
    {
    }


    /**
     * An admitted login: its reserved slot, the slot of the re-logged-in session it replaces, and
     * the sessions it ends. {@link #establish} binds the slot to the new session,
     * {@link #evictVictims()} then invalidates the victims; {@link #release()} undoes everything
     * not yet done when the login fails in between.
     */
    public final class Admission
    {

        private final Presence slot;

        private final @Nullable Presence replaced;

        private final List<Victim> victims;

        private Admission(Presence aSlot, @Nullable Presence aReplaced, List<Victim> aVictims)
        {
            slot = aSlot;
            replaced = aReplaced;
            victims = List.copyOf(aVictims);
        }


        /**
         * Binds the reserved slot to the established session: it counts until the session ends. A
         * session expired while the slot was being bound is not counted: the container's unbinding
         * walks the attributes it saw when it began, which may not include this one.
         */
        public void establish(HttpSession aSession)
        {
            aSession.setAttribute(ATTRIBUTE, slot);
            try
            {
                aSession.getLastAccessedTime();
            }
            catch (IllegalStateException expired)
            {
                synchronized (lock)
                {
                    entries.remove(slot);
                    slot.state = State.GONE;
                }
            }
        }


        /**
         * Invalidates the victims and logs one line each. Called after {@link #admit} returned, so
         * never under the registry's lock; a victim that has meanwhile ended is skipped.
         */
        public void evictVictims()
        {
            for (Victim v : victims)
            {
                LOG.info("session limit: ended a {} session of user {} ({})", v.presence().mode,
                        v.presence().userId, v.reason());
                try
                {
                    v.session().invalidate();
                }
                catch (IllegalStateException ended)
                {
                    // it timed out or was logged out meanwhile: the slot is free all the same, and
                    // its client is told it expired, not that it was evicted
                    evicted.forget(v.sessionId());
                }
            }
        }


        /**
         * Undoes the admission when the login failed after it: the reserved slot is freed; a
         * replaced slot and every victim not yet invalidated count again where their mode and user
         * still have room — another login may have taken the freed slot meanwhile, and a cap is
         * never exceeded — else they are ended after the lock as planned. A victim that ended by
         * itself meanwhile loses its tombstone (its client is told it expired).
         */
        public void release()
        {
            List<HttpSession> toEnd = new ArrayList<>();
            synchronized (lock)
            {
                if (slot.state == State.RESERVED)
                {
                    entries.remove(slot);
                    slot.state = State.GONE;
                }
                Presence old = replaced;
                HttpSession oldSession = old == null ? null : old.session;
                if (old != null && old.state == State.SUPERSEDED && oldSession != null)
                {
                    if (hasRoom(old))
                    {
                        old.state = State.LIVE;
                        entries.add(old);
                    }
                    else
                    {
                        toEnd.add(oldSession);
                    }
                }
                for (Victim v : victims)
                {
                    Presence p = v.presence();
                    if (p.state != State.EVICTED)
                    {
                        evicted.forget(v.sessionId());
                    }
                    else if (hasRoom(p))
                    {
                        p.state = State.LIVE;
                        p.evictedFor = null;
                        entries.add(p);
                        evicted.forget(v.sessionId());
                    }
                    else
                    {
                        toEnd.add(v.session());
                    }
                }
            }
            for (HttpSession s : toEnd)
            {
                try
                {
                    s.invalidate();
                }
                catch (IllegalStateException ended)
                {
                    // ended meanwhile: nothing left to end
                    LOG.debug("session limit: a session to end had ended already");
                }
            }
        }


        /** How many sessions this admission ends (for tests). */
        int victimCount()
        {
            return victims.size();
        }
    }

    /** No caps (every cap 0, SL-Q2 (a)): the registry only counts. */
    public ActiveSessions()
    {
        this(0, 0, 0, Duration.ZERO,
                new EvictedSessions(Duration.ofHours(8), InstantSource.system()),
                InstantSource.system());
    }


    /**
     * The Spring constructor: the caps of {@code editor.limits.*}, read once at startup (SLM-C5),
     * the eviction tombstones and the clock that decides idleness.
     */
    @Autowired
    public ActiveSessions(EditorProperties aProperties, EvictedSessions aEvicted,
            InstantSource aClock)
    {
        this(aProperties.getLimits().getMaxEditSessions(),
                aProperties.getLimits().getMaxReadOnlySessions(),
                aProperties.getLimits().getMaxSessionsPerUser(),
                aProperties.getLimits().getEvictIdleSession(), aEvicted, aClock);
    }


    /** Explicit caps (0 = no limit). */
    ActiveSessions(int aMaxEdit, int aMaxReadOnly, int aMaxPerUser, Duration aEvictIdle,
            EvictedSessions aEvicted, InstantSource aClock)
    {
        maxEdit = aMaxEdit;
        maxReadOnly = aMaxReadOnly;
        maxPerUser = aMaxPerUser;
        evictIdle = aEvictIdle;
        evicted = aEvicted;
        clock = aClock;
    }


    /**
     * Counts {@code aSession} as a live session of the user in {@code aMode} from now until it
     * ends, without admission (no cap is consulted). A session that logs in again as another user
     * stops counting for the first.
     */
    public void opened(HttpSession aSession, long aUserId, AccessMode aMode)
    {
        aSession.setAttribute(ATTRIBUTE, new Presence(aUserId, aMode, State.NEW));
    }


    /**
     * Admits a login of user {@code aUserId} in {@code aMode}, or refuses it (SLM-C3). A re-login
     * on {@code aExisting} by the same user in the same mode keeps its slot and is always admitted;
     * any other re-login on it is a new login whose old slot counts as freed. The caller binds the
     * returned admission to the session it establishes, then evicts its victims — or releases it
     * when the login fails in between.
     *
     * @param aExisting
     *            the request's current session, or null
     * @throws net.cumba.corej.editor.error.EditorException
     *             503 {@code SESSIONS_FULL} when a cap refuses the login; 401
     *             {@code SESSION_EVICTED} when {@code aExisting} was just chosen as another login's
     *             victim and is being ended; then nothing changed
     */
    public Admission admit(long aUserId, AccessMode aMode, @Nullable HttpSession aExisting)
    {
        Object current = attributeOf(aExisting);
        long now = clock.millis();
        synchronized (lock)
        {
            if (current instanceof Presence p && p.state == State.EVICTED)
            {
                // this session was just chosen as a victim and is about to be ended: a re-login
                // on it must not count as a new login that ends yet another session
                Reason why = p.evictedFor;
                throw Errors.sessionEvicted(p.mode.name(),
                        why == null ? Reason.USER_LIMIT.name() : why.name());
            }
            Presence own = current instanceof Presence p && entries.contains(p) ? p : null;
            List<Victim> victims = new ArrayList<>();
            if (own == null || own.userId != aUserId || own.mode != aMode)
            {
                decide(aUserId, aMode, own, now, victims);
            }
            Presence slot = new Presence(aUserId, aMode, State.RESERVED);
            entries.add(slot);
            if (own != null)
            {
                entries.remove(own);
                own.state = State.SUPERSEDED;
            }
            for (Victim v : victims)
            {
                entries.remove(v.presence());
                v.presence().state = State.EVICTED;
                v.presence().evictedFor = v.reason();
                evicted.add(v.sessionId(), v.presence().mode, v.reason());
            }
            return new Admission(slot, own, victims);
        }
    }


    /**
     * Decides the admission of a new login (lock held, nothing changed yet): fills
     * {@code aVictims}, or throws when a cap refuses it.
     */
    private void decide(long aUserId, AccessMode aMode, @Nullable Presence aOwn, long aNow,
            List<Victim> aVictims)
    {
        // the counted entries: every entry but the replaced own one and the dying (a session whose
        // last access cannot be read is being expired); a LIVE one with its session and last access
        List<Counted> counted = new ArrayList<>();
        List<Presence> dying = new ArrayList<>();
        for (Presence p : entries)
        {
            HttpSession session = p.session;
            if (p == aOwn)
            {
                continue;
            }
            if (p.state == State.LIVE && session != null)
            {
                try
                {
                    counted.add(new Counted(p, session, session.getLastAccessedTime()));
                }
                catch (IllegalStateException ended)
                {
                    // invalid: being expired, or expired while bound (its unbinding missed it) —
                    // neither counted nor chosen, and dropped: a dead session is away
                    dying.add(p);
                }
            }
            else
            {
                counted.add(new Counted(p, null, 0));
            }
        }
        for (Presence p : dying)
        {
            entries.remove(p);
            p.state = State.GONE;
        }
        Comparator<Counted> leastRecentlyUsed = Comparator.comparingLong(Counted::lastAccess);
        // (ii) the per-user cap: the user's own least recently used other sessions, either mode
        if (maxPerUser > 0)
        {
            List<Counted> mine = counted.stream().filter(c -> c.presence().userId == aUserId)
                    .toList();
            int excess = mine.size() + 1 - maxPerUser;
            if (excess > 0)
            {
                List<Counted> evictable = mine.stream().filter(c -> c.session() != null)
                        .sorted(leastRecentlyUsed).limit(excess).toList();
                if (evictable.size() < excess)
                {
                    throw Errors.userSessionsFull(aMode.name(), maxPerUser);
                }
                evictable.forEach(c -> aVictims.add(c.victim(Reason.USER_LIMIT)));
            }
        }
        // (iii) the server-wide cap of the mode, a same-mode victim of (ii) counted as freed
        int cap = aMode == AccessMode.EDIT ? maxEdit : maxReadOnly;
        if (cap > 0)
        {
            List<Counted> sameMode = counted.stream()
                    .filter(c -> c.presence().mode == aMode && !isVictim(aVictims, c.presence()))
                    .toList();
            int excess = sameMode.size() + 1 - cap;
            if (excess > 0)
            {
                if (aMode == AccessMode.READ_ONLY)
                {
                    throw Errors.sessionsFull(aMode.name(), cap);
                }
                long idleBefore = aNow - evictIdle.toMillis();
                List<Counted> idle = sameMode.stream()
                        .filter(c -> c.session() != null && c.lastAccess() <= idleBefore)
                        .sorted(leastRecentlyUsed).limit(excess).toList();
                if (idle.size() < excess)
                {
                    throw Errors.sessionsFull(aMode.name(), cap);
                }
                idle.forEach(c -> aVictims.add(c.victim(Reason.EDIT_LIMIT)));
            }
        }
    }


    /** Whether {@code aPresence} may count again without exceeding a cap (lock held). */
    private boolean hasRoom(Presence aPresence)
    {
        int cap = aPresence.mode == AccessMode.EDIT ? maxEdit : maxReadOnly;
        long sameMode = entries.stream().filter(p -> p.mode == aPresence.mode).count();
        long sameUser = entries.stream().filter(p -> p.userId == aPresence.userId).count();
        return (cap == 0 || sameMode < cap) && (maxPerUser == 0 || sameUser < maxPerUser);
    }


    private static boolean isVictim(List<Victim> aVictims, Presence aPresence)
    {
        return aVictims.stream().anyMatch(v -> v.presence() == aPresence);
    }

    /**
     * A counted entry as an admission sees it: a LIVE one with its session and last access (an
     * eviction candidate), or a reserved one (session null: counted, never chosen).
     */
    private record Counted(Presence presence, @Nullable HttpSession session, long lastAccess)
    {

        /** This entry as a victim; its session's id read now, under the lock (no monitor). */
        Victim victim(Reason aReason)
        {
            HttpSession s = Objects.requireNonNull(session, "a reserved entry is never a victim");
            return new Victim(presence, s, s.getId(), aReason);
        }
    }

    /** The presence attribute of {@code aSession}; null without one or once it ended. */
    private static @Nullable Object attributeOf(@Nullable HttpSession aSession)
    {
        try
        {
            return aSession == null ? null : aSession.getAttribute(ATTRIBUTE);
        }
        catch (IllegalStateException ended)
        {
            return null;
        }
    }


    /** How many sessions of the user are live right now, both modes together. */
    public int live(long aUserId)
    {
        synchronized (lock)
        {
            return (int) entries.stream().filter(p -> p.userId == aUserId).count();
        }
    }


    /** How many sessions of the mode are live right now, every user together. */
    public int live(AccessMode aMode)
    {
        synchronized (lock)
        {
            return (int) entries.stream().filter(p -> p.mode == aMode).count();
        }
    }


    /** How many entries are counted right now, every user and mode together (for tests). */
    int size()
    {
        synchronized (lock)
        {
            return entries.size();
        }
    }


    /**
     * Whether the user has no live session in either mode: nobody is looking at their workspace (an
     * author with only a read-only session open is still present, SLM-C2).
     */
    public boolean away(long aUserId)
    {
        return live(aUserId) == 0;
    }
}
