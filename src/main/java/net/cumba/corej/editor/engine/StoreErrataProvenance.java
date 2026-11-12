package net.cumba.corej.editor.engine;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.StoreProvenance;
import org.jspecify.annotations.Nullable;

/**
 * Which errata register a store was corrected under, against this build's (R-N19 N19-M1, ruling
 * (b)). Every seed records the register's digest in the store manifest's provenance — the line
 * {@value #PROVENANCE_SOURCE} with the ref {@code sha256:<hex of the register resource>}
 * ({@code SeedRun}, {@code StoreErrata} in the metadata store, both package-private there) — but a
 * new register reaches a store only through a seed, and the editor never re-seeds a store recorded
 * from its configured source. A store whose line differs from this build's register (or that
 * records none: seeded before the register existed) therefore misses the build's corrections — the
 * {@code sendct-2018-12-21} CSV quoting ({@code ct.1}) among them — and is re-seeded.
 *
 * <p>
 * ⚠ The digest is read the way the seed computes it — the sha256 of the class-path resource
 * {@value #REGISTER} — because the metadata store offers no public accessor for it. Should the seed
 * ever record it differently, every start would re-seed: {@code StoreSeedingTest} seeds a store
 * with the real seeder and pins that this class then reads it as current.
 * </p>
 */
public final class StoreErrataProvenance
{

    /** The register resource on the class path (the metadata store's own). */
    static final String REGISTER = "/metadata/store/store-errata.json";

    /** The provenance line's source name under which a seed records the register's digest. */
    static final String PROVENANCE_SOURCE = "errata-register";

    /** The prefix of the provenance line's ref ahead of the hex digest. */
    static final String DIGEST_PREFIX = "sha256:";

    private static final String CURRENT = DIGEST_PREFIX + sha256(read());

    private StoreErrataProvenance()
    {
    }


    /** This build's register as a seed records it: {@code sha256:<hex>}. */
    public static String current()
    {
        return CURRENT;
    }


    /**
     * The register digest the store records, or {@code null} when it records none (seeded before
     * the register existed, or written by hand).
     */
    public static @Nullable String recorded(MetadataStore aStore)
    {
        for (StoreProvenance line : aStore.manifest().provenance())
        {
            if (PROVENANCE_SOURCE.equals(line.source()))
            {
                return line.ref();
            }
        }
        return null;
    }


    private static byte[] read()
    {
        try (InputStream in = StoreErrataProvenance.class.getResourceAsStream(REGISTER))
        {
            if (in == null)
            {
                throw new IllegalStateException("errata register missing: " + REGISTER);
            }
            return in.readAllBytes();
        }
        catch (IOException e)
        {
            throw new UncheckedIOException("errata register unreadable: " + REGISTER, e);
        }
    }


    private static String sha256(byte[] aBytes)
    {
        try
        {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(aBytes));
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException("JVM without SHA-256", e);
        }
    }
}
