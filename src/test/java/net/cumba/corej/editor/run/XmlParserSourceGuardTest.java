package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * PLAN-bugfix-define-xml-xxe (XC-5): every XML parser this module builds in its
 * {@code src/main/java} is on {@link #ALLOWED}, site by site, and each one is hardened against XXE
 * where it is built. A new parser, a stale entry, a parser without its hardening statements, or a
 * class that must never parse untrusted XML ({@code XMLDecoder}, {@code XStream}) reds this test.
 * <p>
 * A <b>site</b> is a factory creation ({@code XMLInputFactory}, {@code DocumentBuilderFactory},
 * {@code SAXParserFactory}, {@code TransformerFactory}, {@code SchemaFactory}, {@code XPathFactory}
 * {@code .new*} or {@code ::new*}, a bare {@code new*(} under a static import of one of them),
 * {@code XMLReaderFactory}, {@code newValidator(}, {@code WstxInputFactory}, a Jackson XML mapper
 * or factory ({@code new XmlMapper(}, {@code XmlMapper.builder(} / {@code .xmlBuilder(},
 * {@code XmlFactory.builder(}, {@code new XmlFactory(}), {@code JAXBContext} or
 * {@code Unmarshaller}, read with comments, literal contents and imports blanked and whitespace and
 * line breaks tolerated (the hardening statements are read with their literals). Every site needs
 * one {@link #ALLOWED} entry (an entry per site, so a file's count is exact).
 * </p>
 * <p>
 * The <b>shape rule is per site</b>: in each file, the hardening statements of each kind must be at
 * least as many as the sites that need them, and they must carry the hardening value, not only the
 * name. A StAX site needs {@code SUPPORT_DTD} and {@code IS_SUPPORTING_EXTERNAL_ENTITIES} set to
 * {@code false} and an {@code setXMLResolver(}; a DOM / SAX site needs
 * {@code disallow-doctype-decl} set to {@code true}, or {@code ACCESS_EXTERNAL_DTD} set to
 * {@code ""} together with {@code FEATURE_SECURE_PROCESSING} set to {@code true}; a
 * {@code TransformerFactory}, {@code SchemaFactory} or {@code newValidator(} site needs both of the
 * latter; an {@code XPathFactory} site needs secure processing. Jackson mappers and factories and
 * JAXB are roster-only (the mapper of a hardened StAX factory, or a tree mapper that parses no
 * text).
 * </p>
 * <p>
 * ⚠ Reach: the {@code .java} files under this module's {@code src/main/java}
 * ({@code projectBasedir}, which Surefire sets). A parser built by reflection, by a dependency, or
 * in a test is not seen. The stack-wide twin is the meta repo's {@code check_xml_parsers.py};
 * {@code check_guard_copies.py} keeps every copy of this class equal outside its constants block.
 * </p>
 */
class XmlParserSourceGuardTest
{

    /**
     * Every Java file under {@code src/main/java} of this module (fewer: the scan lost its reach).
     */
    private static final int MIN_MAIN_FILES = 79;

    /** A main file the scan must have read. */
    private static final String MAIN_ANCHOR = "src/main/java/net/cumba/corej/editor/run/RunService.java";

    /** The XML parser sites of this module, one entry per site: file, site, what it parses. */
    private static final List<Allowed> ALLOWED = List.of();

    private static final String NEW = "\\s*(?:\\.|::)\\s*new\\w*";

    /** Site name, its pattern, its kind (the hardening it needs). */
    private static final List<Site> SITES = List.of(
            new Site("XMLInputFactory.new", Pattern.compile("\\bXMLInputFactory" + NEW), Kind.STAX),
            new Site("WstxInputFactory", Pattern.compile("\\bWstxInputFactory\\b"), Kind.STAX),
            new Site("DocumentBuilderFactory.new",
                    Pattern.compile("\\bDocumentBuilderFactory" + NEW), Kind.DOM),
            new Site("SAXParserFactory.new", Pattern.compile("\\bSAXParserFactory" + NEW),
                    Kind.DOM),
            new Site("XMLReaderFactory", Pattern.compile("\\bXMLReaderFactory\\b"), Kind.DOM),
            new Site("TransformerFactory.new", Pattern.compile("\\bTransformerFactory" + NEW),
                    Kind.TRANSFORM),
            new Site("SchemaFactory.new", Pattern.compile("\\bSchemaFactory" + NEW),
                    Kind.TRANSFORM),
            new Site("newValidator", Pattern.compile("\\.\\s*newValidator\\s*\\("), Kind.TRANSFORM),
            new Site("XPathFactory.new", Pattern.compile("\\bXPathFactory" + NEW), Kind.XPATH),
            new Site("new XmlMapper", Pattern.compile("\\bnew\\s+XmlMapper\\s*\\("), Kind.ROSTER),
            new Site("XmlMapper.builder",
                    Pattern.compile("\\bXmlMapper\\s*(?:\\.|::)\\s*(?:xmlBuilder|builder)\\b"),
                    Kind.ROSTER),
            new Site("XmlFactory.builder",
                    Pattern.compile("\\bXmlFactory\\s*(?:\\.|::)\\s*builder\\b"), Kind.ROSTER),
            new Site("new XmlFactory", Pattern.compile("\\bnew\\s+XmlFactory\\s*\\("), Kind.ROSTER),
            new Site("JAXBContext", Pattern.compile("\\bJAXBContext\\b"), Kind.ROSTER),
            new Site("Unmarshaller", Pattern.compile("\\bUnmarshaller\\b"), Kind.ROSTER),
            new Site("XMLDecoder", Pattern.compile("\\bXMLDecoder\\b"), Kind.FORBIDDEN),
            new Site("XStream", Pattern.compile("\\bXStream\\b"), Kind.FORBIDDEN));

    /** A static import of a factory's creation method: its bare {@code new*(} calls are sites. */
    private static final Pattern STATIC_IMPORT = Pattern
            .compile("\\bimport\\s+static\\s+javax\\.xml"
                    + "(?:\\.\\w+)*\\.(XMLInputFactory|DocumentBuilderFactory|SAXParserFactory"
                    + "|TransformerFactory|SchemaFactory|XPathFactory)\\s*\\.\\s*(?:new\\w*|\\*)\\s*;");

    private static final Pattern IMPORT = Pattern.compile("\\bimport\\s[^;]*;");

    private static final Pattern BARE_NEW = Pattern
            .compile("(?<![\\w.:$])new(?:Instance|DefaultInstance|Factory|DefaultFactory)\\s*\\(");

    private static final Pattern STAX_DTD_OFF = Pattern
            .compile("\\bSUPPORT_DTD\\s*,\\s*(?:false|Boolean\\s*\\.\\s*FALSE)\\b");

    private static final Pattern STAX_ENTITIES_OFF = Pattern.compile(
            "\\bIS_SUPPORTING_EXTERNAL_ENTITIES\\s*,\\s*(?:false|Boolean\\s*\\.\\s*FALSE)\\b");

    private static final Pattern STAX_RESOLVER = Pattern.compile("\\bsetXMLResolver\\s*\\(");

    private static final Pattern DOCTYPE_OFF = Pattern.compile(
            "\"http://apache\\.org/xml/features/disallow-doctype-decl\"\\s*,\\s*(?:true|Boolean"
                    + "\\s*\\.\\s*TRUE)\\b");

    private static final Pattern SECURE_ON = Pattern
            .compile("\\bFEATURE_SECURE_PROCESSING\\s*,\\s*(?:true|Boolean\\s*\\.\\s*TRUE)\\b");

    private static final Pattern EXTERNAL_DTD_OFF = Pattern
            .compile("\\bACCESS_EXTERNAL_DTD\\s*,\\s*\"\"");

    @Test
    void everyXmlParserIsRosteredAndHardened()
    {
        Map<String, String> sources = sources();
        assertTrue(sources.size() >= MIN_MAIN_FILES,
                "scanned " + sources.size() + " Java files under src/main/java, floor "
                        + MIN_MAIN_FILES + ": the guard lost its reach");
        assertTrue(sources.containsKey(MAIN_ANCHOR), "not scanned: " + MAIN_ANCHOR);
        assertEquals(List.of(), violations(sources, ALLOWED));
    }


    @Test
    void theGuardReportsPlantedSitesAndPassesHardenedOnes()
    {
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("p/MultiLine.java", """
                class MultiLine { Object f = javax.xml.stream.XMLInputFactory
                        .newInstance(); }
                """);
        planted.put("p/StaticImport.java", """
                import static javax.xml.parsers.DocumentBuilderFactory.newInstance;
                class StaticImport { Object f = newInstance(); }
                """);
        planted.put("p/MethodRef.java", """
                class MethodRef { java.util.function.Supplier<?> f = XMLInputFactory::newInstance; }
                """);
        planted.put("p/TrueValued.java", """
                class TrueValued {
                    void f() {
                        XMLInputFactory x = XMLInputFactory.newDefaultFactory();
                        x.setProperty(XMLInputFactory.SUPPORT_DTD, true);
                        x.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
                        x.setXMLResolver(null);
                    }
                }
                """);
        planted.put("p/SecondSite.java", """
                class SecondSite {
                    void f() throws Exception {
                        var a = DocumentBuilderFactory.newInstance();
                        a.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                        var b = DocumentBuilderFactory.newInstance();
                    }
                }
                """);
        planted.put("p/Decoder.java", """
                class Decoder { Object f = new java.beans.XMLDecoder(null); }
                """);
        planted.put("p/Commented.java", """
                /** Built like XMLInputFactory.newInstance() elsewhere. */
                class Commented { // DocumentBuilderFactory.newInstance()
                    String s = "XMLInputFactory";
                    String t = "built by XMLInputFactory.newInstance() and XMLDecoder";
                }
                """);
        planted.put("p/Hardened.java", """
                class Hardened {
                    void f() throws Exception {
                        var x = XMLInputFactory.newInstance();
                        x.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
                        x.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,
                                false);
                        x.setXMLResolver((a, b, c, d) -> null);
                        var t = TransformerFactory.newInstance();
                        t.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                        t.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                    }
                }
                """);
        List<Allowed> allowed = List.of(new Allowed("p/MultiLine.java", "XMLInputFactory.new", "t"),
                new Allowed("p/StaticImport.java", "DocumentBuilderFactory.new", "t"),
                new Allowed("p/MethodRef.java", "XMLInputFactory.new", "t"),
                new Allowed("p/TrueValued.java", "XMLInputFactory.new", "t"),
                new Allowed("p/SecondSite.java", "DocumentBuilderFactory.new", "t"),
                new Allowed("p/SecondSite.java", "DocumentBuilderFactory.new", "t"),
                new Allowed("p/Decoder.java", "XMLDecoder", "t"),
                new Allowed("p/Hardened.java", "XMLInputFactory.new", "t"),
                new Allowed("p/Hardened.java", "TransformerFactory.new", "t"),
                new Allowed("p/Gone.java", "SchemaFactory.new", "removed"));
        assertEquals(List.of(
                "p/MultiLine.java: 1 XMLInputFactory.new site(s) need SUPPORT_DTD=false"
                        + " (0), IS_SUPPORTING_EXTERNAL_ENTITIES=false (0) and setXMLResolver (0)",
                "p/StaticImport.java: 1 DOM/SAX site(s) need disallow-doctype-decl=true (0), or"
                        + " ACCESS_EXTERNAL_DTD=\"\" (0) with FEATURE_SECURE_PROCESSING=true (0)",
                "p/MethodRef.java: 1 XMLInputFactory.new site(s) need SUPPORT_DTD=false (0),"
                        + " IS_SUPPORTING_EXTERNAL_ENTITIES=false (0) and setXMLResolver (0)",
                "p/TrueValued.java: 1 XMLInputFactory.new site(s) need SUPPORT_DTD=false (0),"
                        + " IS_SUPPORTING_EXTERNAL_ENTITIES=false (1) and setXMLResolver (1)",
                "p/SecondSite.java: 2 DOM/SAX site(s) need disallow-doctype-decl=true (1), or"
                        + " ACCESS_EXTERNAL_DTD=\"\" (0) with FEATURE_SECURE_PROCESSING=true (0)",
                "p/Decoder.java:1: XMLDecoder is forbidden",
                "stale entry: p/Decoder.java has no XMLDecoder site left (t)",
                "stale entry: p/Gone.java has no SchemaFactory.new site left (removed)"),
                violations(planted, allowed),
                "each plant reported once (a forbidden class also"
                        + " leaves its row stale: no row admits it), p/Hardened.java and"
                        + " p/Commented.java pass");
        assertEquals(
                List.of("p/Hardened.java:3: XMLInputFactory.new is not on the roster",
                        "p/Hardened.java:8: TransformerFactory.new is not on the roster"),
                violations(Map.of("p/Hardened.java", planted.get("p/Hardened.java")), List.of()),
                "an unrostered hardened site still reds");
    }


    /** Every {@code .java} file under {@code src/main/java}, by path relative to the module. */
    private static Map<String, String> sources()
    {
        Path module = Path.of(System.getProperty("projectBasedir", "."));
        Path root = module.resolve("src").resolve("main").resolve("java");
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.isDirectory(root))
        {
            return out;
        }
        try (Stream<Path> files = Files.walk(root))
        {
            for (Path p : files.filter(f -> f.toString().endsWith(".java"))
                    .filter(Files::isRegularFile).sorted().toList())
            {
                out.put(module.relativize(p).toString().replace('\\', '/'),
                        Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        catch (IOException e)
        {
            throw new UncheckedIOException(e);
        }
        return out;
    }


    /** Roster, forbidden and shape violations of {@code aSources}, then the stale entries. */
    static List<String> violations(Map<String, String> aSources, List<Allowed> aAllowed)
    {
        List<String> out = new ArrayList<>();
        List<Allowed> unused = new ArrayList<>(aAllowed);
        aSources.forEach((path, raw) ->
        {
            String code = blankComments(raw);
            List<Finding> found = findings(path, code);
            for (Finding f : found)
            {
                if (f.site().kind() == Kind.FORBIDDEN)
                {
                    out.add(f.file() + ":" + f.line() + ": " + f.site().name() + " is forbidden");
                }
                else if (!unused.remove(new Allowed(path, f.site().name(), null)))
                {
                    out.add(f.file() + ":" + f.line() + ": " + f.site().name()
                            + " is not on the roster");
                }
            }
            out.addAll(shapeProblems(path, code, found));
        });
        for (Allowed a : unused)
        {
            out.add("stale entry: " + a.file() + " has no " + a.site() + " site left (" + a.use()
                    + ")");
        }
        return out;
    }


    /** The sites of one file, in order of position. */
    private static List<Finding> findings(String aPath, String aCode)
    {
        // A literal or an import names a factory without building one: both are blanked first.
        String scan = blank(blankLiterals(aCode), IMPORT);
        List<int[]> hits = new ArrayList<>();
        for (int i = 0; i < SITES.size(); i++)
        {
            collect(SITES.get(i).pattern().matcher(scan), i, hits);
        }
        Matcher imports = STATIC_IMPORT.matcher(blankLiterals(aCode));
        while (imports.find())
        {
            String factory = imports.group(1);
            int site = indexOf(factory + ".new");
            Matcher bare = BARE_NEW.matcher(scan);
            while (bare.find())
            {
                hits.add(new int[]
                {
                        bare.start(), site
                });
            }
        }
        hits.sort((x, y) -> Integer.compare(x[0], y[0]));
        List<Finding> out = new ArrayList<>();
        for (int[] hit : hits)
        {
            int line = 1 + (int) aCode.substring(0, hit[0]).chars().filter(c -> c == '\n').count();
            out.add(new Finding(aPath, line, SITES.get(hit[1])));
        }
        return out;
    }


    private static int indexOf(String aName)
    {
        for (int i = 0; i < SITES.size(); i++)
        {
            if (SITES.get(i).name().equals(aName))
            {
                return i;
            }
        }
        throw new IllegalArgumentException(aName);
    }


    /** The per-site shape rule of one file (see the class comment). */
    private static List<String> shapeProblems(String aPath, String aCode, List<Finding> aFound)
    {
        long stax = aFound.stream().filter(f -> f.site().kind() == Kind.STAX).count();
        long dom = aFound.stream().filter(f -> f.site().kind() == Kind.DOM).count();
        long transform = aFound.stream().filter(f -> f.site().kind() == Kind.TRANSFORM).count();
        long xpath = aFound.stream().filter(f -> f.site().kind() == Kind.XPATH).count();
        long dtdOff = count(STAX_DTD_OFF, aCode);
        long entitiesOff = count(STAX_ENTITIES_OFF, aCode);
        long resolver = count(STAX_RESOLVER, aCode);
        long doctypeOff = count(DOCTYPE_OFF, aCode);
        long secure = count(SECURE_ON, aCode);
        long externalDtdOff = count(EXTERNAL_DTD_OFF, aCode);
        List<String> out = new ArrayList<>();
        if (dtdOff < stax || entitiesOff < stax || resolver < stax)
        {
            out.add(aPath + ": " + stax + " XMLInputFactory.new site(s) need SUPPORT_DTD=false ("
                    + dtdOff + "), IS_SUPPORTING_EXTERNAL_ENTITIES=false (" + entitiesOff
                    + ") and setXMLResolver (" + resolver + ")");
        }
        long domWithoutDoctype = Math.max(0, dom - doctypeOff);
        if (domWithoutDoctype > 0
                && (externalDtdOff < domWithoutDoctype || secure < domWithoutDoctype))
        {
            out.add(aPath + ": " + dom + " DOM/SAX site(s) need disallow-doctype-decl=true ("
                    + doctypeOff + "), or ACCESS_EXTERNAL_DTD=\"\" (" + externalDtdOff
                    + ") with FEATURE_SECURE_PROCESSING=true (" + secure + ")");
        }
        else if (externalDtdOff < domWithoutDoctype + transform
                || secure < domWithoutDoctype + transform + xpath)
        {
            out.add(aPath + ": " + transform + " transformer/schema/validator and " + xpath
                    + " XPath site(s) need FEATURE_SECURE_PROCESSING=true (" + secure
                    + ") and ACCESS_EXTERNAL_DTD=\"\" (" + externalDtdOff + ") beside the DOM"
                    + " sites' own");
        }
        return out;
    }


    private static long count(Pattern aPattern, String aCode)
    {
        return aPattern.matcher(aCode).results().count();
    }


    /** Adds {@code {start, site}} for every match of {@code aMatcher}. */
    private static void collect(Matcher aMatcher, int aSite, List<int[]> aHits)
    {
        while (aMatcher.find())
        {
            aHits.add(new int[]
            {
                    aMatcher.start(), aSite
            });
        }
    }


    /**
     * The text with every comment replaced by blanks (line breaks kept); string, text-block and
     * character literals are kept as they are.
     */
    static String blankComments(String aText)
    {
        StringBuilder out = new StringBuilder(aText);
        int i = 0;
        int n = aText.length();
        while (i < n)
        {
            char c = aText.charAt(i);
            if (aText.startsWith("\"\"\"", i))
            {
                int end = aText.indexOf("\"\"\"", i + 3);
                i = end < 0 ? n : end + 3;
            }
            else if (c == '"' || c == '\'')
            {
                int j = i + 1;
                while (j < n && aText.charAt(j) != c && aText.charAt(j) != '\n')
                {
                    j += aText.charAt(j) == '\\' ? 2 : 1;
                }
                i = j + 1;
            }
            else if (aText.startsWith("//", i))
            {
                int end = aText.indexOf('\n', i);
                end = end < 0 ? n : end;
                blank(out, i, end);
                i = end;
            }
            else if (aText.startsWith("/*", i))
            {
                int end = aText.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                blank(out, i, end);
                i = end;
            }
            else
            {
                i++;
            }
        }
        return out.toString();
    }


    /**
     * The (comment-blanked) text with the CONTENT of every string, text-block and character literal
     * blanked: the site scan must not count a factory named in a message.
     */
    static String blankLiterals(String aCode)
    {
        StringBuilder out = new StringBuilder(aCode);
        int i = 0;
        int n = aCode.length();
        while (i < n)
        {
            char c = aCode.charAt(i);
            if (aCode.startsWith("\"\"\"", i))
            {
                int end = aCode.indexOf("\"\"\"", i + 3);
                end = end < 0 ? n : end;
                blank(out, i + 3, end);
                i = Math.min(n, end + 3);
            }
            else if (c == '"' || c == '\'')
            {
                int j = i + 1;
                while (j < n && aCode.charAt(j) != c && aCode.charAt(j) != '\n')
                {
                    j += aCode.charAt(j) == '\\' ? 2 : 1;
                }
                blank(out, i + 1, Math.min(j, n));
                i = j + 1;
            }
            else
            {
                i++;
            }
        }
        return out.toString();
    }


    /** The text with every match of {@code aPattern} replaced by blanks (line breaks kept). */
    private static String blank(String aText, Pattern aPattern)
    {
        StringBuilder out = new StringBuilder(aText);
        Matcher m = aPattern.matcher(aText);
        while (m.find())
        {
            blank(out, m.start(), m.end());
        }
        return out.toString();
    }


    private static void blank(StringBuilder aOut, int aFrom, int aTo)
    {
        for (int k = aFrom; k < aTo; k++)
        {
            if (aOut.charAt(k) != '\n')
            {
                aOut.setCharAt(k, ' ');
            }
        }
    }

    /** What a site needs to be hardened with. */
    enum Kind
    {
        STAX, DOM, TRANSFORM, XPATH, ROSTER, FORBIDDEN
    }


    /** A kind of parser site: its name on the roster, its pattern, its kind. */
    record Site(String name, Pattern pattern, Kind kind)
    {
    }


    /** A site at a line of a file (path relative to the module directory). */
    record Finding(String file, int line, Site site)
    {
    }


    /**
     * A rostered site: {@code file} (relative to the module directory) builds one {@code site};
     * {@code use} says what it parses. Equal by file and site only, so one entry covers one site.
     */
    record Allowed(String file, String site, String use)
    {

        @Override
        public boolean equals(Object aOther)
        {
            return aOther instanceof Allowed a && file.equals(a.file) && site.equals(a.site);
        }


        @Override
        public int hashCode()
        {
            return file.hashCode() * 31 + site.hashCode();
        }
    }
}
