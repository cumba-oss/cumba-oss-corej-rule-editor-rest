package net.cumba.corej.editor.testing;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.editor.config.RepositoryCoordinates;
import net.cumba.corej.editor.error.Errors;
import net.cumba.corej.editor.forge.ForgeClient;
import net.cumba.corej.editor.forge.ForgeCredentials;
import net.cumba.corej.editor.forge.ForgeUser;
import net.cumba.corej.editor.forge.RepositoryAccess;

/**
 * A forge in memory: tokens map to users, each token has a repository access and a receive-pack
 * answer; anonymous visibility is a setting. The web tests log in against this; the HTTP clients
 * have their own fake server.
 */
public final class FakeForge implements ForgeClient
{

    /** What a token is allowed. */
    public record Grant(ForgeUser user, RepositoryAccess access, boolean receivePack)
    {
    }

    public static final String WRITE_TOKEN = "write-token";

    public static final String READ_TOKEN = "read-token";

    /** A user whose ROLE may push but whose TOKEN is read-scoped (review M4). */
    public static final String ROLE_ONLY_TOKEN = "role-only-token";

    public static final ForgeUser WRITER = new ForgeUser(8, "mw", "Michael", "mw@example.test");

    public static final ForgeUser READER = new ForgeUser(9, "rv", "", "rv@example.test");

    private final Map<String, Grant> grants = new ConcurrentHashMap<>();

    private volatile Visibility anonymousVisibility = Visibility.NOT_PUBLIC;

    private final AtomicInteger anonymousProbes = new AtomicInteger();

    private final AtomicInteger receivePackProbes = new AtomicInteger();

    private final Map<String, Probe> uploadPack = new ConcurrentHashMap<>();

    private final Map<String, AtomicInteger> uploadPackProbes = new ConcurrentHashMap<>();

    private volatile Runnable duringUploadPackProbe = () ->
    {
    };

    /**
     * A forge knowing {@link #WRITE_TOKEN} (the writer, push rights, pushable), {@link #READ_TOKEN}
     * (the reader, pull only) and {@link #ROLE_ONLY_TOKEN} (the writer, push rights, not pushable);
     * the repository is not anonymously readable.
     */
    public FakeForge()
    {
        RepositoryAccess push = new RepositoryAccess(true, true, RemoteRepo.DEFAULT_BRANCH, true);
        RepositoryAccess pull = new RepositoryAccess(true, false, RemoteRepo.DEFAULT_BRANCH, true);
        grants.put(WRITE_TOKEN, new Grant(WRITER, push, true));
        grants.put(READ_TOKEN, new Grant(READER, pull, false));
        grants.put(ROLE_ONLY_TOKEN, new Grant(WRITER, push, false));
    }


    /**
     * Adds or replaces what {@code aToken} is allowed; answers this forge for chaining.
     */
    public FakeForge grant(String aToken, Grant aGrant)
    {
        grants.put(aToken, aGrant);
        return this;
    }


    /** What the anonymous-visibility probe answers from now on ({@code NOT_PUBLIC} until set). */
    public void setAnonymousVisibility(Visibility aVisibility)
    {
        anonymousVisibility = aVisibility;
    }


    /** How many anonymous-visibility probes were sent. */
    public int anonymousProbes()
    {
        return anonymousProbes.get();
    }


    /**
     * What the git endpoint answers {@code aToken}'s upload-pack advertisement from now on: served,
     * refused (the token was revoked) or no answer (the forge is down or throttling). Every token
     * is served until a test says otherwise.
     */
    public void uploadPack(String aToken, Probe aOutcome)
    {
        uploadPack.put(aToken, aOutcome);
    }


    /** How many upload-pack probes {@code aToken} has sent. */
    public int uploadPackProbes(String aToken)
    {
        AtomicInteger n = uploadPackProbes.get(aToken);
        return n == null ? 0 : n.get();
    }


    /**
     * Runs while a probe is "in flight": after it was counted, before it is answered. A test parks
     * a probe here, or lets something happen meanwhile.
     */
    public void duringUploadPackProbe(Runnable aAction)
    {
        duringUploadPackProbe = aAction;
    }


    public int receivePackProbes()
    {
        return receivePackProbes.get();
    }


    private Grant grant(ForgeCredentials aCredentials)
    {
        Grant g = grants.get(aCredentials.token());
        if (g == null || !g.user().login().equals(aCredentials.login()))
        {
            throw Errors.forgeRefused("unknown token");
        }
        return g;
    }


    @Override
    public ForgeUser user(ForgeCredentials aCredentials)
    {
        return grant(aCredentials).user();
    }


    @Override
    public RepositoryAccess repository(ForgeCredentials aCredentials,
            RepositoryCoordinates aRepository)
    {
        return grant(aCredentials).access();
    }


    @Override
    public boolean canReceivePack(ForgeCredentials aCredentials, RepositoryCoordinates aRepository)
    {
        receivePackProbes.incrementAndGet();
        return grant(aCredentials).receivePack();
    }


    @Override
    public Probe canUploadPack(ForgeCredentials aCredentials, RepositoryCoordinates aRepository)
    {
        uploadPackProbes.computeIfAbsent(aCredentials.token(), t -> new AtomicInteger())
                .incrementAndGet();
        duringUploadPackProbe.run();
        return uploadPack.getOrDefault(aCredentials.token(), Probe.ALLOWED);
    }


    @Override
    public Visibility anonymousVisibility(RepositoryCoordinates aRepository)
    {
        anonymousProbes.incrementAndGet();
        return anonymousVisibility;
    }


    @Override
    public String pullRequestUrl(RepositoryCoordinates aRepository, String aDefaultBranch,
            String aBranch)
    {
        return "fake://pr/" + aDefaultBranch + "..." + aBranch;
    }
}
