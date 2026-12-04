package net.cumba.corej.editor.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import net.cumba.corej.authoring.AuthoredRuleAssembler;
import net.cumba.corej.authoring.AuthoredRuleAssembler.StandardVersion;
import net.cumba.corej.authoring.PackageStandardsMap;
import net.cumba.corej.core.model.StandardRef;
import net.cumba.corej.editor.git.CorpusSource;
import org.springframework.stereotype.Component;

/**
 * The package standards a rule is assembled with: the first {@code (Name, Version)} of its
 * {@code Standards} names the package the corpus generator would put it in first, and
 * {@link PackageStandardsMap#forPackage} is that package's declaration
 * ({@code rules-src/package-standards.json}, read from the branch the view serves).
 *
 * <p>
 * ⭐ One implementation: the map is the engine's own reader, {@link PackageStandardsMap#parse} of
 * the branch's text (PLAN-feature-rule-editor-packaging P3: the reader takes the text since
 * {@code cumba-corej} Q43 P1, so nothing is materialised on disk any more), kept in a small cache
 * keyed by the text — a branch switch or an edit of the file is a new key, a reread of the same
 * bytes is a hit. Never re-implemented here; the file is written only through
 * {@link PackageStandardsFile}.
 * </p>
 */
@Component
public final class PackageStandards implements AutoCloseable
{

    private static final int MAX_CACHED = 8;

    private final Map<String, PackageStandardsMap> cache = new LruCache<>(MAX_CACHED);

    /**
     * Creates the empty cache.
     *
     * @throws IOException
     *             never since the reader takes the text (kept for the callers' signatures)
     */
    public PackageStandards() throws IOException
    {
        // nothing to set up: the map is parsed from the text
    }


    /** The map of the branch the source serves (empty when the branch has no file). */
    public PackageStandardsMap of(CorpusSource aSource) throws IOException
    {
        return of(CorpusText.readOrEmpty(aSource, CorpusText.PACKAGE_STANDARDS));
    }


    /**
     * The map of one {@code package-standards.json} text (empty for a blank text), cached by the
     * text.
     *
     * @throws IOException
     *             when the text is no package-standards file
     */
    public synchronized PackageStandardsMap of(String aText) throws IOException
    {
        if (aText.isBlank())
        {
            return PackageStandardsMap.empty();
        }
        PackageStandardsMap cached = cache.get(aText);
        if (cached != null)
        {
            return cached;
        }
        PackageStandardsMap map = PackageStandardsMap.parse(aText,
                PackageStandardsMap.FILE.toString());
        cache.put(aText, map);
        return map;
    }


    /**
     * The declared standards of the package an authored check is assembled in: its first
     * {@code Standards} entry's package; empty when the check declares none or the map has no entry
     * for it (then the rule is assembled as a package declaring nothing — the editor still loads
     * and runs it).
     */
    public List<StandardRef> forCheck(CorpusSource aSource, JsonNode aCheck) throws IOException
    {
        List<StandardVersion> versions = AuthoredRuleAssembler.standardsOf(aCheck);
        if (versions.isEmpty())
        {
            return List.of();
        }
        StandardVersion first = versions.get(0);
        return of(aSource).forPackage(first.name(), first.version());
    }


    @Override
    public synchronized void close() throws IOException
    {
        cache.clear();
    }
}
