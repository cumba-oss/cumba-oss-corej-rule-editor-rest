package net.cumba.corej.editor.git;

import java.util.List;
import net.cumba.corej.editor.config.EditorProperties;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.errors.UnsupportedCredentialItem;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;
import org.jspecify.annotations.Nullable;

/**
 * Shared stores for the tests outside this package: the transport hook is package-private, and a
 * web test that must see WHOSE credentials a fetch carried gets a store that records them.
 */
public final class StoreFixtures
{

    /** What {@link #recording} notes for a fetch that carried no credentials. */
    public static final String NONE = "<none>";

    private StoreFixtures()
    {
    }


    /**
     * The store of {@code aProperties}, noting for every fetch the token it carried — the password
     * the credentials provider answers — or {@link #NONE}.
     */
    public static SharedStore recording(EditorProperties aProperties, List<String> aTokens)
    {
        return hooked(aProperties, aTokens::add);
    }

    /** Told the token of every fetch, right before its transport; may fail the fetch. */
    @FunctionalInterface
    public interface BeforeFetch
    {

        /**
         * Called before a fetch's transport.
         *
         * @param aToken
         *            the token the fetch carries, or {@link StoreFixtures#NONE}
         * @throws GitAPIException
         *             to stand in for a forge that cannot be reached
         */
        void fetch(String aToken) throws GitAPIException;
    }

    /** The store of {@code aProperties}, telling {@code aBefore} about every fetch. */
    public static SharedStore hooked(EditorProperties aProperties, BeforeFetch aBefore)
    {
        return new SharedStore(aProperties.workspaceRootPath().resolve(SharedStore.DIR),
                aProperties.coordinates().url(), WorkspaceService.hooksDirOf(aProperties),
                WorkspaceService.timeoutSeconds(aProperties),
                aProperties.getLimits().getWorkspaceLockWait(), java.time.InstantSource.system(),
                credentials -> aBefore.fetch(tokenOf(credentials)));
    }


    private static String tokenOf(@Nullable CredentialsProvider aCredentials)
    {
        if (aCredentials == null)
        {
            return NONE;
        }
        CredentialItem.Password password = new CredentialItem.Password();
        try
        {
            aCredentials.get(new URIish(), password);
        }
        catch (UnsupportedCredentialItem e)
        {
            return "<unsupported>";
        }
        char[] value = password.getValue();
        return value == null ? NONE : new String(value);
    }
}
