package net.cumba.corej.editor.corpus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.cumba.corej.editor.engine.LruCache;
import net.cumba.corej.editor.git.CorpusSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Where a rule id is named outside the rules themselves (PLAN-feature-rule-editor-add-rule-action
 * 3.2, NR-Q7): every text file of a commit under {@code registers/}, {@code documentation/} and
 * {@code src/test/java/}, read for the ids it names. A new rule's id found there may be a retired
 * or reserved one (retired ids have no other public record), so the new-rule dialog warns — it
 * never refuses.
 *
 * <p>
 * An id is matched whole and exactly: a name starts after a character that is no letter or digit
 * and runs over {@code [A-Z0-9]} groups joined by {@code -} or {@code .}, so
 * {@code COREJ-SDTM-0001} is not found inside {@code COREJ-SDTM-0001-A}, nor {@code FDA-SD0002}
 * inside {@code FDA-SD0002A}, and a sentence's full stop is not part of the id. The test resources
 * (the scenario suites, hundreds of megabytes) are not read.
 * </p>
 *
 * <p>
 * A CDISC publisher id is also found bare, as the registers often name them ({@code CG0570},
 * {@code AD0039-A}, {@code SEND-0001}): such a name, not preceded by a letter, a digit or a
 * {@code -} (so neither {@code PMDA-AD0001} nor {@code COREJ-SEND-0001} counts), names
 * {@code CDISC-<name>}.
 * </p>
 *
 * <p>
 * Built once per content of the three trees, not per commit (RV-P31 L3): they are outside what the
 * editor writes and change rarely, so every commit and every user's workspace head holding the same
 * trees shares one index, read from the commit's snapshot, never a working tree. A source without
 * tree ids is indexed per commit. Concurrent first asks for one key build it once.
 * </p>
 */
@Component
public class NamedIdIndex
{

    private static final Logger LOG = LoggerFactory.getLogger(NamedIdIndex.class);

    /** The trees that name ids without being rules. */
    public static final List<String> TREES = List.of("registers", "documentation", "src/test/java");

    /** A family-prefixed name, starting after anything that is not a letter or a digit. */
    private static final Pattern NAME = Pattern
            .compile("(?<![A-Za-z0-9])(?:CDISC|COREJ|DRAFT|FDA|PMDA)-[A-Z0-9]+(?:[-.][A-Z0-9]+)*");

    /** A bare CDISC publisher name, starting after anything that is not a letter, digit or dash. */
    private static final Pattern BARE_CDISC = Pattern
            .compile("(?<![A-Za-z0-9-])(?:CG[0-9]{4}|AD[0-9]{4}|SEND-[0-9]{4})[A-Z0-9]*"
                    + "(?:[-.][A-Z0-9]+)*");

    /** A file is binary when its first bytes hold a NUL. */
    private static final int SNIFF = 8000;

    private static final int CACHED_INDEXES = 8;

    /** Where an id is named: in how many files, and the first of them in path order. */
    public record Named(int files, String first)
    {
    }

    /** The guard of {@link #cache} and {@link #building}. */
    private final Object lock = new Object();

    private final Map<String, Map<String, Named>> cache = new LruCache<>(CACHED_INDEXES);

    /** The builds under way, by key: a second ask for one waits for it instead of building. */
    private final Map<String, CompletableFuture<Map<String, Named>>> building = new HashMap<>();

    /**
     * Where {@code aId} is named in the trees of {@code aSnapshot}, the snapshot of commit
     * {@code aHead}, read on the first ask for those trees.
     *
     * @throws IOException
     *             when the snapshot cannot be read
     */
    public Optional<Named> lookup(CorpusSource aSnapshot, String aHead, String aId)
        throws IOException
    {
        return Optional.ofNullable(index(aSnapshot, aHead).get(aId));
    }


    /** The cache key: the three trees' ids, else the commit. */
    static String key(CorpusSource aSnapshot, String aHead) throws IOException
    {
        StringBuilder key = new StringBuilder("trees");
        for (String tree : TREES)
        {
            Optional<String> id = aSnapshot.treeId(tree);
            if (id.isEmpty())
            {
                return "commit:" + aHead;
            }
            key.append(':').append(id.get());
        }
        return key.toString();
    }


    private Map<String, Named> index(CorpusSource aSnapshot, String aHead) throws IOException
    {
        String key = key(aSnapshot, aHead);
        CompletableFuture<Map<String, Named>> pending;
        boolean builder = false;
        synchronized (lock)
        {
            Map<String, Named> cached = cache.get(key);
            if (cached != null)
            {
                return cached;
            }
            pending = building.get(key);
            if (pending == null)
            {
                pending = new CompletableFuture<>();
                building.put(key, pending);
                builder = true;
            }
        }
        if (!builder)
        {
            return await(pending);
        }
        try
        {
            long started = System.nanoTime();
            Map<String, Named> index = build(aSnapshot);
            LOG.info("named-id index of {} ({}) built: {} ids in {} ms", aHead, key, index.size(),
                    (System.nanoTime() - started) / 1_000_000);
            synchronized (lock)
            {
                cache.put(key, index);
                building.remove(key);
            }
            pending.complete(index);
            return index;
        }
        catch (IOException | RuntimeException e)
        {
            synchronized (lock)
            {
                building.remove(key);
            }
            pending.completeExceptionally(e);
            throw e;
        }
    }


    /** The index another ask is building; its failure as an {@link IOException}. */
    private static Map<String, Named> await(CompletableFuture<Map<String, Named>> aPending)
        throws IOException
    {
        try
        {
            return aPending.get();
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while the named-id index was built", e);
        }
        catch (ExecutionException e)
        {
            // the ask that built it threw the failure itself; this one names it, with its cause
            throw new IOException("the named-id index could not be built", e);
        }
    }


    /** Reads every text file of {@link #TREES}, in path order. */
    static Map<String, Named> build(CorpusSource aSource) throws IOException
    {
        Map<String, Named> out = new HashMap<>();
        for (String tree : TREES)
        {
            Deque<String> dirs = new ArrayDeque<>();
            dirs.push(tree);
            while (!dirs.isEmpty())
            {
                String dir = dirs.pop();
                List<CorpusSource.TreeEntry> entries = aSource.list(dir);
                // depth-first in name order: push the sub-directories in reverse
                for (int i = entries.size() - 1; i >= 0; i--)
                {
                    CorpusSource.TreeEntry e = entries.get(i);
                    if (e.directory())
                    {
                        dirs.push(dir + "/" + e.name());
                    }
                }
                for (CorpusSource.TreeEntry e : entries)
                {
                    if (!e.directory())
                    {
                        String path = dir + "/" + e.name();
                        Optional<byte[]> bytes = aSource.read(path);
                        if (bytes.isPresent())
                        {
                            index(path, bytes.get(), out);
                        }
                    }
                }
            }
        }
        return out;
    }


    private static void index(String aPath, byte[] aBytes, Map<String, Named> aOut)
    {
        for (int i = 0; i < Math.min(aBytes.length, SNIFF); i++)
        {
            if (aBytes[i] == 0)
            {
                return;
            }
        }
        String text = new String(aBytes, StandardCharsets.UTF_8);
        Set<String> seen = new HashSet<>();
        Matcher m = NAME.matcher(text);
        while (m.find())
        {
            seen.add(m.group());
        }
        Matcher bare = BARE_CDISC.matcher(text);
        while (bare.find())
        {
            seen.add("CDISC-" + bare.group());
        }
        for (String id : seen)
        {
            aOut.merge(id, new Named(1, aPath), (a, b) -> new Named(a.files() + 1, a.first()));
        }
    }
}
