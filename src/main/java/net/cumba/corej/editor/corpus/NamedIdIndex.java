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
 * Built once per commit: the three trees are outside what the editor writes, so they change with
 * the HEAD only, and the index reads the commit's snapshot, never a working tree.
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

    /** A file is binary when its first bytes hold a NUL. */
    private static final int SNIFF = 8000;

    private static final int CACHED_COMMITS = 8;

    /** Where an id is named: in how many files, and the first of them in path order. */
    public record Named(int files, String first)
    {
    }

    private final Map<String, Map<String, Named>> cache = new LruCache<>(CACHED_COMMITS);

    /**
     * Where {@code aId} is named at commit {@code aHead}, read from {@code aSnapshot} (that
     * commit's tree) on the first ask for the commit.
     *
     * @throws IOException
     *             when the snapshot cannot be read
     */
    public Optional<Named> lookup(CorpusSource aSnapshot, String aHead, String aId)
        throws IOException
    {
        Map<String, Named> index;
        synchronized (cache)
        {
            index = cache.get(aHead);
        }
        if (index == null)
        {
            long started = System.nanoTime();
            index = build(aSnapshot);
            LOG.info("named-id index of {} built: {} ids in {} ms", aHead, index.size(),
                    (System.nanoTime() - started) / 1_000_000);
            synchronized (cache)
            {
                cache.put(aHead, index);
            }
        }
        return Optional.ofNullable(index.get(aId));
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
        Set<String> seen = new HashSet<>();
        Matcher m = NAME.matcher(new String(aBytes, StandardCharsets.UTF_8));
        while (m.find())
        {
            String id = m.group();
            if (seen.add(id))
            {
                aOut.merge(id, new Named(1, aPath), (a, b) -> new Named(a.files() + 1, a.first()));
            }
        }
    }
}
