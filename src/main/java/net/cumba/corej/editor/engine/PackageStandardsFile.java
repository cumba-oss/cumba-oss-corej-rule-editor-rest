package net.cumba.corej.editor.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.cumba.corej.authoring.PackageStandardsMap;
import org.jspecify.annotations.Nullable;

/**
 * The structured edit of {@code rules-src/package-standards.json}
 * (PLAN-feature-rule-editor-packaging PK-C4): the file is written only here, one <b>standard's</b>
 * entry at a time ({@code primary}, {@code companionByVersion}), never as free text — the generic
 * save refuses the path.
 *
 * <p>
 * ⭐ <b>The house format is kept.</b> The file is hand-formatted — objects one member per line,
 * arrays of scalars inline ({@code "primary": ["sdtmig/{version}"]}), the {@code _about} prose one
 * string per line — and a default JSON printer would rewrite every line. {@link #print} reproduces
 * that format, so a no-op edit gives the file's own bytes and an edit changes only the edited
 * entry's lines (an added entry: its lines and the comma closing the entry before it). The
 * {@code _about} / {@code _note} keys, every other key and the key order are kept as read; a new
 * standard is appended last; an edit that changes nothing leaves the text as it is.
 * </p>
 *
 * <p>
 * The edited file must still load through the corpus's own reader
 * ({@link PackageStandardsMap#parse}); what the form cannot express (an id that is no product
 * token, a version key not in dash form) is refused before that ({@link #problems}).
 * </p>
 */
public final class PackageStandardsFile
{

    /** The file, repository-relative. */
    public static final String PATH = CorpusText.PACKAGE_STANDARDS;

    /** The top-level object of the entries. */
    static final String STANDARDS = "standards";

    /** An entry's primary product tokens. */
    static final String PRIMARY = "primary";

    /** An entry's companion product tokens per dash-form package version. */
    static final String COMPANIONS = "companionByVersion";

    /** An entry's free note, kept verbatim. */
    static final String NOTE = "_note";

    /**
     * An array of scalars printed inline when its inline text is at most this long; a longer one
     * (the {@code _about} prose) one item per line.
     */
    static final int INLINE_MAX = 80;

    /** A standard's name: a display name, never a comment key ({@code _…}). */
    private static final Pattern STANDARD = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._ -]{0,63}");

    /**
     * A library product token in the slash form ({@code sdtmig/{version}}, {@code tig/1-0/sdtm}).
     */
    private static final Pattern PRODUCT = Pattern
            .compile("[A-Za-z0-9{][A-Za-z0-9{}._-]*(/[A-Za-z0-9{}._-]+)+");

    /** A package version in dash form ({@code 1-3}), the key form of {@code companionByVersion}. */
    private static final Pattern DASHED = Pattern.compile("[A-Za-z0-9]+(-[A-Za-z0-9]+)*");

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * One standard's entry as the form edits it.
     *
     * @param primary
     *            the primary product tokens ({@code {version}} expands to the package version)
     * @param companionByVersion
     *            dash-form package version → companion product tokens; empty for none
     * @param note
     *            the entry's {@code _note}, or {@code null}; read only — an edit keeps it
     */
    public record Entry(List<String> primary, Map<String, List<String>> companionByVersion,
            @Nullable String note)
    {

        /** The lists copied, the companion order kept. */
        public Entry
        {
            primary = List.copyOf(primary);
            Map<String, List<String>> copy = new LinkedHashMap<>();
            companionByVersion.forEach((k, v) -> copy.put(k, List.copyOf(v)));
            companionByVersion = java.util.Collections.unmodifiableMap(copy);
        }
    }


    /**
     * An edit's outcome.
     *
     * @param text
     *            the file's new text, in the house format
     * @param changed
     *            whether it differs from the text the edit started from
     */
    public record Edited(String text, boolean changed)
    {
    }

    private PackageStandardsFile()
    {
    }


    /**
     * The entries of a file's text, in file order; comment keys ({@code _…}) left out.
     *
     * @param aText
     *            the file's text
     * @return standard name → its entry
     * @throws IOException
     *             when the text is no JSON object with a {@code standards} object, or an entry is
     *             not the shape the form edits
     */
    public static Map<String, Entry> entries(String aText) throws IOException
    {
        ObjectNode standards = standards(root(aText));
        Map<String, Entry> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> e : standards.properties())
        {
            if (e.getKey().startsWith("_"))
            {
                continue;
            }
            out.put(e.getKey(), entry(e.getKey(), e.getValue()));
        }
        return out;
    }


    /**
     * The standard names of a file's text, in file order, comment keys ({@code _…}) left out —
     * whatever shape each entry has: {@link #entries} refuses an entry the form cannot edit, which
     * the corpus's reader may load (lane-2 review L2), so a caller that needs only the names uses
     * this.
     *
     * @param aText
     *            the file's text
     * @return the standard names
     * @throws IOException
     *             when the text is no JSON object with a {@code standards} object
     */
    public static List<String> names(String aText) throws IOException
    {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : standards(root(aText)).properties())
        {
            if (!e.getKey().startsWith("_"))
            {
                out.add(e.getKey());
            }
        }
        return out;
    }


    private static Entry entry(String aName, JsonNode aNode) throws IOException
    {
        if (!aNode.isObject())
        {
            throw new IOException("the entry of " + aName + " is not an object");
        }
        List<String> primary = strings(aName + "." + PRIMARY, aNode.path(PRIMARY));
        Map<String, List<String>> companions = new LinkedHashMap<>();
        JsonNode c = aNode.path(COMPANIONS);
        if (!c.isMissingNode())
        {
            if (!c.isObject())
            {
                throw new IOException(aName + "." + COMPANIONS + " is not an object");
            }
            for (Map.Entry<String, JsonNode> v : c.properties())
            {
                companions.put(v.getKey(),
                        strings(aName + "." + COMPANIONS + "." + v.getKey(), v.getValue()));
            }
        }
        JsonNode note = aNode.path(NOTE);
        return new Entry(primary, companions, note.isTextual() ? note.asText() : null);
    }


    private static List<String> strings(String aWhere, JsonNode aNode) throws IOException
    {
        if (aNode.isMissingNode())
        {
            return List.of();
        }
        if (!aNode.isArray())
        {
            throw new IOException(aWhere + " is not an array");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode n : aNode)
        {
            if (!n.isTextual())
            {
                throw new IOException(aWhere + " holds a non-string " + n);
            }
            out.add(n.asText());
        }
        return out;
    }


    /**
     * What is wrong with an entry the form sends, before it is written: a standard name that is
     * blank, a comment key or not a display name; no primary; a token that is not a product token
     * in the slash form; a companion version not in dash form or without tokens.
     *
     * @param aStandard
     *            the standard's name
     * @param aPrimary
     *            the primary tokens
     * @param aCompanions
     *            the companions per version
     * @return the problems, in order; empty when the entry can be written
     */
    public static List<String> problems(String aStandard, List<String> aPrimary,
            Map<String, List<String>> aCompanions)
    {
        List<String> out = new ArrayList<>();
        if (!STANDARD.matcher(aStandard).matches())
        {
            out.add("standard '" + aStandard + "' is no standard name (letters, digits, '.',"
                    + " '_', '-' and spaces, not starting with '_', at most 64 characters)");
        }
        if (aPrimary.isEmpty())
        {
            out.add("the entry names no primary product");
        }
        for (String p : aPrimary)
        {
            requireProduct("primary", p, out);
        }
        aCompanions.forEach((version, tokens) ->
        {
            if (!DASHED.matcher(version).matches())
            {
                out.add("companionByVersion key '" + version
                        + "' is no package version in dash form (e.g. 1-3)");
            }
            if (tokens.isEmpty())
            {
                out.add("companionByVersion." + version + " names no product");
            }
            tokens.forEach(t -> requireProduct("companionByVersion." + version, t, out));
        });
        return out;
    }


    private static void requireProduct(String aWhere, String aToken, List<String> aOut)
    {
        if (!PRODUCT.matcher(aToken).matches())
        {
            aOut.add(aWhere + " '" + aToken + "' is no library product token in the slash form"
                    + " (e.g. sdtmig/{version})");
        }
    }


    /**
     * The file with one standard's entry set: an existing entry keeps its place and every key but
     * {@code primary} / {@code companionByVersion} ({@code _note} among them); a new standard is
     * appended last; an empty companion table removes the key. The result is printed in the house
     * format ({@link #print}) and checked to load through {@link PackageStandardsMap#parse}.
     *
     * @param aText
     *            the file's current text, or {@code null} when the branch has none (a new file then
     *            holds only {@code standards})
     * @param aStandard
     *            the standard's name, exactly as the file keys it
     * @param aPrimary
     *            the primary tokens
     * @param aCompanions
     *            the companions per version; empty for none
     * @return the new text and whether it changed
     * @throws IOException
     *             when the current text cannot be read as the file, or the result does not load
     */
    public static Edited withEntry(@Nullable String aText, String aStandard, List<String> aPrimary,
            Map<String, List<String>> aCompanions)
        throws IOException
    {
        ObjectNode root;
        if (aText == null)
        {
            root = JsonNodeFactory.instance.objectNode();
            root.putObject(STANDARDS);
        }
        else
        {
            root = root(aText);
        }
        ObjectNode before = root.deepCopy();
        ObjectNode standards = standards(root);
        JsonNode existing = standards.get(aStandard);
        ObjectNode entry;
        if (existing == null)
        {
            entry = standards.putObject(aStandard);
        }
        else if (existing instanceof ObjectNode object)
        {
            entry = object;
        }
        else
        {
            throw new IOException("the entry of " + aStandard + " is not an object");
        }
        ArrayNode primary = JsonNodeFactory.instance.arrayNode();
        aPrimary.forEach(primary::add);
        // ObjectNode.set keeps an existing key's position and appends a new one
        entry.set(PRIMARY, primary);
        if (aCompanions.isEmpty())
        {
            entry.remove(COMPANIONS);
        }
        else
        {
            ObjectNode companions = JsonNodeFactory.instance.objectNode();
            aCompanions.forEach((version, tokens) ->
            {
                ArrayNode a = companions.putArray(version);
                tokens.forEach(a::add);
            });
            entry.set(COMPANIONS, companions);
        }
        if (aText != null && root.equals(before))
        {
            // the entry is already as sent: the file's own bytes, whatever their format
            return new Edited(aText, false);
        }
        String text = print(root);
        // the corpus's own reader must load what the form wrote (PK-C4: never a file that breaks
        // every run of the branch)
        PackageStandardsMap.parse(text, PATH);
        return new Edited(text, !text.equals(aText));
    }


    /**
     * The house format: an object one member per line ({@code "key": value}, two spaces per level),
     * an array of scalars inline ({@code ["a", "b"]}) unless its inline text is longer than
     * {@value #INLINE_MAX} characters, any other array one item per line; a trailing newline.
     *
     * @param aRoot
     *            the document
     * @return its text
     */
    public static String print(JsonNode aRoot)
    {
        StringBuilder out = new StringBuilder();
        print(out, aRoot, 0);
        return out.append('\n').toString();
    }


    private static void print(StringBuilder aOut, JsonNode aNode, int aIndent)
    {
        String pad = " ".repeat(aIndent + 2);
        if (aNode.isObject())
        {
            if (aNode.isEmpty())
            {
                aOut.append("{}");
                return;
            }
            aOut.append("{\n");
            boolean first = true;
            for (Map.Entry<String, JsonNode> e : aNode.properties())
            {
                if (!first)
                {
                    aOut.append(",\n");
                }
                first = false;
                aOut.append(pad).append(scalar(JsonNodeFactory.instance.textNode(e.getKey())))
                        .append(": ");
                print(aOut, e.getValue(), aIndent + 2);
            }
            aOut.append('\n').append(" ".repeat(aIndent)).append('}');
        }
        else if (aNode.isArray())
        {
            if (aNode.isEmpty())
            {
                aOut.append("[]");
                return;
            }
            String inline = inline(aNode);
            if (inline != null)
            {
                aOut.append(inline);
                return;
            }
            aOut.append("[\n");
            boolean first = true;
            for (JsonNode item : aNode)
            {
                if (!first)
                {
                    aOut.append(",\n");
                }
                first = false;
                aOut.append(pad);
                print(aOut, item, aIndent + 2);
            }
            aOut.append('\n').append(" ".repeat(aIndent)).append(']');
        }
        else
        {
            aOut.append(scalar(aNode));
        }
    }


    /** The inline form of an array of scalars, or {@code null} when it is printed one per line. */
    private static @Nullable String inline(JsonNode anArray)
    {
        List<String> items = new ArrayList<>();
        for (JsonNode item : anArray)
        {
            if (item.isContainerNode())
            {
                return null;
            }
            items.add(scalar(item));
        }
        String text = "[" + String.join(", ", items) + "]";
        return text.length() <= INLINE_MAX ? text : null;
    }


    private static String scalar(JsonNode aNode)
    {
        try
        {
            return JSON.writeValueAsString(aNode);
        }
        catch (JsonProcessingException e)
        {
            // a scalar node always serialises
            throw new IllegalStateException(e);
        }
    }


    private static ObjectNode root(String aText) throws IOException
    {
        JsonNode root = JSON.readTree(aText);
        if (!(root instanceof ObjectNode object))
        {
            throw new IOException(PATH + " is not a JSON object");
        }
        return object;
    }


    private static ObjectNode standards(ObjectNode aRoot) throws IOException
    {
        JsonNode s = aRoot.get(STANDARDS);
        if (!(s instanceof ObjectNode object))
        {
            throw new IOException("no '" + STANDARDS + "' object in " + PATH);
        }
        return object;
    }
}
