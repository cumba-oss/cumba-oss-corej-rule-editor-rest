package net.cumba.corej.editor.session;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/**
 * How many live sessions each user has (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4, ⚑
 * RO-C8): a workspace is evicted or expired only while its user is away — a user who is logged in
 * never loses the workspace under their open tabs.
 *
 * <p>
 * A session counts from its login until it ends, however it ends: logout, the idle timeout, or an
 * invalidation by the server. The count rides on a session attribute that is told when it is
 * unbound ({@link HttpSessionBindingListener}), so the container does the bookkeeping and a session
 * that merely times out is not forgotten. Sessions are never persisted (§5.1.4), so after a restart
 * every count starts at zero, like the sessions themselves.
 * </p>
 */
@Component
public final class ActiveSessions
{

    /** The session attribute the presence marker lives under. */
    static final String ATTRIBUTE = ActiveSessions.class.getName();

    private final Map<Long, Integer> live = new ConcurrentHashMap<>();

    /** One session of one user: counts while it is bound to its session. */
    private final class Presence implements HttpSessionBindingListener
    {

        private final long userId;

        private final AtomicBoolean counted = new AtomicBoolean();

        Presence(long aUserId)
        {
            userId = aUserId;
        }


        @Override
        public void valueBound(HttpSessionBindingEvent aEvent)
        {
            if (counted.compareAndSet(false, true))
            {
                live.merge(userId, 1, Integer::sum);
            }
        }


        @Override
        public void valueUnbound(HttpSessionBindingEvent aEvent)
        {
            if (counted.compareAndSet(true, false))
            {
                live.computeIfPresent(userId, (id, n) -> n > 1 ? n - 1 : null);
            }
        }
    }

    /**
     * Counts {@code aSession} as a live session of the user from now until it ends. A session that
     * logs in again as another user stops counting for the first.
     */
    public void opened(HttpSession aSession, long aUserId)
    {
        aSession.setAttribute(ATTRIBUTE, new Presence(aUserId));
    }


    /** How many sessions of the user are live right now. */
    public int live(long aUserId)
    {
        return live.getOrDefault(aUserId, 0);
    }


    /** Whether the user has no live session: nobody is looking at their workspace. */
    public boolean away(long aUserId)
    {
        return live(aUserId) == 0;
    }
}
