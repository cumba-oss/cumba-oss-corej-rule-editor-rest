package net.cumba.corej.editor.session;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.StoreState;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.jspecify.annotations.Nullable;

/**
 * What a session looks at and what it was last authorised to read
 * (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.3): the branch or tag of its view, and the
 * outcome of its last successful git-level read probe. Held only in the server-side session, next
 * to the token; deliberately not {@code Serializable} (sessions are never persisted, §5.1.4).
 *
 * <p>
 * The view is per SESSION, not per user: two tabs of one user that logged in separately review two
 * branches side by side. A switch moves this view and nothing on disk.
 * </p>
 */
public final class SessionView
{

    /** The session attribute the view lives under. */
    public static final String ATTRIBUTE = SessionView.class.getName();

    /**
     * What the last successful read probe covers.
     *
     * @param state
     *            the store's state as it was BEFORE that probe was sent — content that reached the
     *            store while the probe was in flight is not credited to it; null when the store
     *            held nothing yet
     * @param at
     *            when the probe succeeded
     */
    public record Probed(@Nullable StoreState state, Instant at)
    {
    }

    private final boolean privateRepository;

    private final ReentrantLock probeLock = new ReentrantLock(true);

    private volatile RefKey ref;

    private volatile Probed probed;

    private volatile @Nullable Instant unanswered;

    /**
     * The view of a session that just logged in.
     *
     * @param aRef
     *            what it looks at first: the default branch
     * @param aProbed
     *            what the login's own probe covers
     * @param aPrivateRepository
     *            whether the forge reported the repository as private
     */
    public SessionView(RefKey aRef, Probed aProbed, boolean aPrivateRepository)
    {
        ref = aRef;
        probed = aProbed;
        privateRepository = aPrivateRepository;
    }


    /** The session's view; 401 when the session carries none (no login in it). */
    public static SessionView of(HttpServletRequest aRequest)
    {
        HttpSession session = aRequest.getSession(false);
        Object v = session == null ? null : session.getAttribute(ATTRIBUTE);
        if (v instanceof SessionView view)
        {
            return view;
        }
        throw Errors.unauthenticated("no login in this session");
    }


    /** The branch or tag the session looks at. */
    public RefKey ref()
    {
        return ref;
    }


    /** Moves the view: a switch, or the session's workspace changed its branch. */
    public void moveTo(RefKey aRef)
    {
        ref = aRef;
    }


    /** What the last successful probe covers. */
    public Probed probed()
    {
        return probed;
    }


    /** Records a successful probe; the forge answered, so nothing is unanswered any more. */
    public void probed(Probed aProbed)
    {
        probed = aProbed;
        unanswered = null;
    }


    /** When the forge last failed to answer this session's probe; null after an answer. */
    public @Nullable Instant unanswered()
    {
        return unanswered;
    }


    /** Records a probe the forge could not answer. */
    public void unanswered(Instant aAt)
    {
        unanswered = aAt;
    }


    /**
     * Held by the one request of this session that is probing: a concurrent request waits for its
     * outcome, never skips the probe and never sends a second one.
     */
    public ReentrantLock probeLock()
    {
        return probeLock;
    }


    /**
     * What a fetch into the shared store carries when this session triggers it: the session's own
     * token for a private repository, nothing for a public one — which the forge serves to anyone,
     * so no token needs to travel.
     */
    public @Nullable CredentialsProvider fetchCredentials(SessionCredentials aCredentials)
    {
        return privateRepository ? aCredentials.git() : null;
    }
}
