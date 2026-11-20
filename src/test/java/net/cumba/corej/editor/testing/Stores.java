package net.cumba.corej.editor.testing;

import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Instant;
import java.time.InstantSource;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.forge.ForgeCredentials;
import net.cumba.corej.editor.git.AnonymousClone;
import net.cumba.corej.editor.git.EvictionTombstones;
import net.cumba.corej.editor.git.RefKey;
import net.cumba.corej.editor.git.RefTrees;
import net.cumba.corej.editor.git.SharedStore;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.session.ActiveSessions;
import net.cumba.corej.editor.session.SessionCredentials;
import net.cumba.corej.editor.session.SessionView;
import net.cumba.corej.editor.web.Access;

/**
 * The shared store and what hangs off it, wired as the application wires them, for the tests that
 * build their collaborators by hand. Nothing here touches the disk or the network until a test
 * fetches: a store that is never fetched needs no closing.
 *
 * @param store
 *            the shared store of the properties' repository and workspace root
 * @param trees
 *            the commit trees over it
 * @param sessions
 *            the live-session count (nobody is counted until a test opens a session)
 * @param tombstones
 *            the tombstones of removed workspaces under the same root
 */
public record Stores(SharedStore store, RefTrees trees, ActiveSessions sessions,
        EvictionTombstones tombstones) implements AutoCloseable
{

    /**
     * A store, its trees, a live-session count and the workspace tombstones for the repository and
     * workspace root of {@code aProperties}.
     */
    public static Stores of(EditorProperties aProperties)
    {
        SharedStore store = new SharedStore(aProperties);
        return new Stores(store, new RefTrees(store, aProperties), new ActiveSessions(),
                new EvictionTombstones(aProperties));
    }


    /**
     * The workspaces of {@code aProperties}, built on this store as the application builds them.
     */
    public WorkspaceService workspaces(EditorProperties aProperties) throws IOException
    {
        return new WorkspaceService(aProperties, store, sessions, tombstones,
                InstantSource.system());
    }


    /** The anonymous mode over this store, not started. */
    public AnonymousClone anonymous(EditorProperties aProperties, ForgeClient aForge)
    {
        return new AnonymousClone(aProperties, aForge, store, trees);
    }


    /**
     * The request gate over this store, as the application wires it (system clock, the limits of
     * {@code aProperties}).
     */
    public Access access(EditorProperties aProperties, WorkspaceService aWorkspaces,
            ForgeClient aForge)
    {
        return new Access(aWorkspaces, anonymous(aProperties, aForge), store, trees, aForge,
                tombstones, aProperties, InstantSource.system());
    }


    /**
     * Makes {@code aSession} a logged-in one, as {@code LoginService} leaves it: the token, and a
     * view of {@code aBranch} whose read probe succeeded just now (a private repository).
     */
    public static void logIn(HttpSession aSession, String aLogin, String aBranch)
    {
        aSession.setAttribute(SessionCredentials.ATTRIBUTE,
                new SessionCredentials(new ForgeCredentials(aLogin, "token")));
        aSession.setAttribute(SessionView.ATTRIBUTE, new SessionView(RefKey.branch(aBranch),
                new SessionView.Probed(null, Instant.now()), true));
    }


    @Override
    public void close()
    {
        store.close();
    }
}
