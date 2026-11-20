package net.cumba.corej.editor.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * A <b>site</b> is a factory creation ({@code XMLInputFactory} or {@code XMLInputFactory2},
 * {@code DocumentBuilderFactory}, {@code SAXParserFactory}, {@code TransformerFactory},
 * {@code SchemaFactory}, {@code XPathFactory} {@code .new*} or {@code ::new*}, a bare {@code new*(}
 * under a static import of one of them), {@code XMLReaderFactory}, {@code newValidator(},
 * {@code WstxInputFactory}, {@code .xmlInputFactory(} (a StAX factory handed to Jackson), a Jackson
 * XML mapper or factory ({@code new XmlMapper(}, {@code XmlMapper.builder(} / {@code .xmlBuilder(},
 * {@code XmlFactory.builder(}, {@code new XmlFactory(}), {@code JAXBContext} or
 * {@code Unmarshaller}, read with comments, literal contents and imports blanked and whitespace and
 * line breaks tolerated. Every site needs one {@link #ALLOWED} entry (an entry per site, so a
 * file's count is exact).
 * </p>
 * <p>
 * The <b>shape rule is per site, in the site's scope</b> (RV-P00 H1): the innermost method,
 * constructor, lambda or initializer body holding it, found by brace matching on the comment- and
 * literal-blanked source, or, for a field initializer, its declaration. Each site owns the
 * hardening statements that follow it in its scope up to the next site that needs hardening, plus
 * the hardening of a method of the same file that it calls there or that encloses it as a call
 * argument ({@code harden(XMLInputFactory.newInstance())}; {@code this(...)} credits the file's
 * other constructors). So the surplus statements of a hardened factory never pay for another site,
 * in another method or in the same one. The statements must carry the hardening value, read with
 * every string literal's content blanked except the exact {@code disallow-doctype-decl} feature
 * name. A StAX site needs {@code SUPPORT_DTD} and {@code IS_SUPPORTING_EXTERNAL_ENTITIES} set to
 * {@code false} and an {@code setXMLResolver(} with a non-{@code null} argument; a DOM / SAX site
 * needs {@code disallow-doctype-decl} set to {@code true}, or {@code ACCESS_EXTERNAL_DTD} set to
 * {@code ""} together with {@code FEATURE_SECURE_PROCESSING} set to {@code true}; a
 * {@code TransformerFactory}, {@code SchemaFactory} or {@code newValidator(} site needs both of the
 * latter; an {@code XPathFactory} site needs secure processing. Jackson mappers and factories and
 * JAXB are roster-only (the mapper of a hardened StAX factory, or a tree mapper that parses no
 * text).
 * </p>
 * <p>
 * ⚠ Reach: the {@code .java} files under this module's {@code src/main/java}
 * ({@code projectBasedir}, which Surefire sets). A parser built by reflection, by a dependency, or
 * in a test is not seen, and a helper is credited by name, whatever it is handed. The stack-wide
 * twin is the meta repo's {@code check_xml_parsers.py}; {@code check_guard_copies.py} keeps every
 * copy of this class equal outside its constants block.
 * </p>
 */
class XmlParserSourceGuardTest
{

    /**
     * Every Java file under {@code src/main/java} of this module (fewer: the scan lost its reach).
     */
    private static final int MIN_MAIN_FILES = 87;

    /** A main file the scan must have read. */
    private static final String MAIN_ANCHOR = "src/main/java/net/cumba/corej/editor/run/RunService.java";

    /** The XML parser sites of this module, one entry per site: file, site, what it parses. */
    private static final List<Allowed> ALLOWED = List.of();

    private static final String NEW = "\\s*(?:\\.|::)\\s*new\\w*";

    /** Site name, its pattern, its kind (the hardening it needs). */
    private static final List<Site> SITES = List.of(
            new Site("XMLInputFactory.new", Pattern.compile("\\bXMLInputFactory2?" + NEW),
                    Kind.STAX),
            new Site("WstxInputFactory", Pattern.compile("\\bWstxInputFactory\\b"), Kind.STAX),
            new Site("xmlInputFactory", Pattern.compile("\\.\\s*xmlInputFactory\\s*\\("),
                    Kind.STAX),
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

    /** The one literal a hardening statement carries; every other literal's content is blanked. */
    private static final String DOCTYPE_FEATURE = "\"http://apache.org/xml/features/disallow-doctype-decl\"";

    private static final int DTD = 0;

    private static final int ENTITIES = 1;

    private static final int RESOLVER = 2;

    private static final int DOCTYPE = 3;

    private static final int SECURE = 4;

    private static final int EXTERNAL = 5;

    /** The hardening statements, indexed by {@link #DTD} to {@link #EXTERNAL}. */
    private static final List<Pattern> HARDENING = List.of(
            Pattern.compile("\\bSUPPORT_DTD\\s*,\\s*(?:false|Boolean\\s*\\.\\s*FALSE)\\b"),
            Pattern.compile(
                    "\\bIS_SUPPORTING_EXTERNAL_ENTITIES\\s*,\\s*(?:false|Boolean\\s*\\.\\s*FALSE)\\b"),
            Pattern.compile("\\bsetXMLResolver\\s*\\((?!\\s*null\\s*\\))"),
            Pattern.compile(
                    Pattern.quote(DOCTYPE_FEATURE) + "\\s*,\\s*(?:true|Boolean\\s*\\.\\s*TRUE)\\b"),
            Pattern.compile(
                    "\\bFEATURE_SECURE_PROCESSING\\s*,\\s*(?:true|Boolean\\s*\\.\\s*TRUE)\\b"),
            Pattern.compile("\\bACCESS_EXTERNAL_DTD\\s*,\\s*\"\""));

    private static final Pattern CLASS_HEADER = Pattern
            .compile("(?<![\\w.$])(?:class|interface|enum|record)\\s+[A-Za-z_$]");

    private static final Pattern ANONYMOUS = Pattern
            .compile("\\bnew\\s+[\\w$.]+\\s*(?:<[^;{}()]*>\\s*)?$");

    private static final Pattern THROWS = Pattern.compile("\\bthrows\\s+[\\w$.<>,?\\s]+$");

    private static final Pattern NAME_BEFORE = Pattern.compile("([A-Za-z_$][\\w$]*)\\s*$");

    private static final Pattern CALL = Pattern.compile("([A-Za-z_$][\\w$]*)\\s*\\(");

    /** Keywords the name patterns can read as a method name. */
    private static final Set<String> NOT_A_NAME = Set.of("if", "for", "while", "switch", "catch",
            "synchronized", "try", "return", "new", "else", "do", "finally", "static", "throw",
            "case", "default", "yield", "assert");

    /** The planted methods of the real-file arm, by the site each one builds. */
    private static final Map<String, String> REAL_PLANTS = Map.of("DocumentBuilderFactory.new",
            "static Object plantedDom() throws Exception"
                    + " { return DocumentBuilderFactory.newInstance(); }",
            "TransformerFactory.new",
            "static Object plantedTransformer() throws Exception"
                    + " { return TransformerFactory.newInstance(); }",
            "SAXParserFactory.new",
            "static Object plantedSax() throws Exception { return SAXParserFactory.newInstance(); }");

    private static final String SCOPE = "scope";

    private static final String CLASS = "class";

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
                        XMLInputFactory x = XMLInputFactory2.newDefaultFactory();
                        x.setProperty(XMLInputFactory.SUPPORT_DTD, true);
                        x.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
                        x.setXMLResolver( null );
                        log("XMLInputFactory.SUPPORT_DTD, false");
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
        planted.put("p/Surplus.java", """
                class Surplus {
                    void f() throws Exception {
                        var a = DocumentBuilderFactory.newInstance();
                        a.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                        a.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                        a.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                        var t = TransformerFactory.newInstance();
                    }

                    Object g()
                    {
                        return SAXParserFactory.newInstance();
                    }
                }
                """);
        planted.put("p/Foreign.java", """
                class Foreign {
                    Foreign() { this(new InputFactoryImpl()); }
                    Foreign(XMLInputFactory x) { f = XmlFactory.builder().xmlInputFactory(x); }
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
        planted.put("p/Hardened.java",
                """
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

                            static XMLInputFactory harden(XMLInputFactory x)
                            {
                                x.setProperty(XMLInputFactory.SUPPORT_DTD, false);
                                x.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
                                x.setXMLResolver(Hardened::refuse);
                                return x;
                            }

                            Hardened() { this(XMLInputFactory.newFactory()); }

                            Hardened(XMLInputFactory x) { f = XmlFactory.builder().xmlInputFactory(harden(x)); }

                            Object g() { return harden(XMLInputFactory.newInstance()); }
                        }
                        """);
        List<Allowed> allowed = List.of(new Allowed("p/MultiLine.java", "XMLInputFactory.new", "t"),
                new Allowed("p/StaticImport.java", "DocumentBuilderFactory.new", "t"),
                new Allowed("p/MethodRef.java", "XMLInputFactory.new", "t"),
                new Allowed("p/TrueValued.java", "XMLInputFactory.new", "t"),
                new Allowed("p/SecondSite.java", "DocumentBuilderFactory.new", "t"),
                new Allowed("p/SecondSite.java", "DocumentBuilderFactory.new", "t"),
                new Allowed("p/Surplus.java", "DocumentBuilderFactory.new", "t"),
                new Allowed("p/Surplus.java", "TransformerFactory.new", "t"),
                new Allowed("p/Surplus.java", "SAXParserFactory.new", "t"),
                new Allowed("p/Foreign.java", "xmlInputFactory", "t"),
                new Allowed("p/Foreign.java", "XmlFactory.builder", "t"),
                new Allowed("p/Decoder.java", "XMLDecoder", "t"),
                new Allowed("p/Hardened.java", "XMLInputFactory.new", "t"),
                new Allowed("p/Hardened.java", "XMLInputFactory.new", "t"),
                new Allowed("p/Hardened.java", "XMLInputFactory.new", "t"),
                new Allowed("p/Hardened.java", "TransformerFactory.new", "t"),
                new Allowed("p/Hardened.java", "xmlInputFactory", "t"),
                new Allowed("p/Hardened.java", "XmlFactory.builder", "t"),
                new Allowed("p/Gone.java", "SchemaFactory.new", "removed"));
        String stax = " is not hardened in its scope: SUPPORT_DTD=false (";
        String bare = "0), IS_SUPPORTING_EXTERNAL_ENTITIES=false (0), a non-null setXMLResolver (0)";
        String dom = " is not hardened in its scope: disallow-doctype-decl=true (0), or"
                + " ACCESS_EXTERNAL_DTD=\"\" (0) with FEATURE_SECURE_PROCESSING=true (0)";
        assertEquals(List.of("p/MultiLine.java:1: XMLInputFactory.new" + stax + bare,
                "p/StaticImport.java:2: DocumentBuilderFactory.new" + dom,
                "p/MethodRef.java:1: XMLInputFactory.new" + stax + bare,
                "p/TrueValued.java:3: XMLInputFactory.new" + stax
                        + "0), IS_SUPPORTING_EXTERNAL_ENTITIES=false (1), a non-null"
                        + " setXMLResolver (0)",
                "p/SecondSite.java:5: DocumentBuilderFactory.new" + dom,
                "p/Surplus.java:7: TransformerFactory.new is not hardened in its scope:"
                        + " FEATURE_SECURE_PROCESSING=true (0) and ACCESS_EXTERNAL_DTD=\"\" (0)",
                "p/Surplus.java:12: SAXParserFactory.new" + dom,
                "p/Foreign.java:3: xmlInputFactory" + stax + bare,
                "p/Decoder.java:1: XMLDecoder is forbidden",
                "stale entry: p/Decoder.java has no XMLDecoder site left (t)",
                "stale entry: p/Gone.java has no SchemaFactory.new site left (removed)"),
                violations(planted, allowed),
                "each plant reported once (a forbidden class also"
                        + " leaves its row stale: no row admits it), p/Hardened.java and"
                        + " p/Commented.java pass");
        String hardened = planted.get("p/Hardened.java");
        assertEquals(
                List.of("p/Hardened.java:3: XMLInputFactory.new is not on the roster",
                        "p/Hardened.java:8: TransformerFactory.new is not on the roster"),
                violations(Map.of("p/Hardened.java",
                        hardened.substring(0, hardened.indexOf("static XMLInputFactory")) + "}"),
                        List.of()),
                "an unrostered hardened site still reds");
    }


    /**
     * RV-P00 H1: a method with one unhardened site, planted into a REAL file of this module (the
     * first rostered file with a site that needs hardening, else {@link #MAIN_ANCHOR}) with its
     * entry added, is reported, though the file's hardened sites carry surplus statements.
     */
    @Test
    void theGuardReportsASitePlantedIntoARealFile()
    {
        Map<String, String> sources = sources();
        String host = ALLOWED.stream()
                .filter(a -> SITES.get(indexOf(a.site())).kind().compareTo(Kind.ROSTER) < 0)
                .map(Allowed::file).findFirst().orElse(MAIN_ANCHOR);
        assertTrue(sources.containsKey(host), "not scanned: " + host);
        String raw = sources.get(host);
        int at = blankComments(raw).lastIndexOf('}');
        int line = 2 + (int) raw.substring(0, at).chars().filter(c -> c == '\n').count();
        for (Map.Entry<String, String> plant : REAL_PLANTS.entrySet())
        {
            Map<String, String> planted = new LinkedHashMap<>(sources);
            planted.put(host,
                    raw.substring(0, at) + "\n    " + plant.getValue() + "\n" + raw.substring(at));
            List<Allowed> allowed = new ArrayList<>(ALLOWED);
            allowed.add(new Allowed(host, plant.getKey(), "planted"));
            String needs = plant.getKey().startsWith("Transformer")
                    ? "FEATURE_SECURE_PROCESSING=true (0) and ACCESS_EXTERNAL_DTD=\"\" (0)"
                    : "disallow-doctype-decl=true (0), or ACCESS_EXTERNAL_DTD=\"\" (0) with"
                            + " FEATURE_SECURE_PROCESSING=true (0)";
            assertEquals(
                    List.of(host + ":" + line + ": " + plant.getKey()
                            + " is not hardened in its scope: " + needs),
                    violations(planted, allowed), plant.getKey() + " planted into " + host);
        }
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


    /** The literal-blanked text with the import statements blanked: what the site scan reads. */
    private static String siteText(String aCode)
    {
        return blank(blankLiterals(aCode, false), IMPORT);
    }


    /** The sites of one file, in order of position. */
    private static List<Finding> findings(String aPath, String aCode)
    {
        // A literal or an import names a factory without building one: both are blanked first.
        String scan = siteText(aCode);
        List<int[]> hits = new ArrayList<>();
        for (int i = 0; i < SITES.size(); i++)
        {
            collect(SITES.get(i).pattern().matcher(scan), i, hits);
        }
        Matcher imports = STATIC_IMPORT.matcher(blankLiterals(aCode, false));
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
            out.add(new Finding(aPath, hit[0], line, SITES.get(hit[1])));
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


    /** The per-site shape rule of one file (see the class comment): one message per site. */
    private static List<String> shapeProblems(String aPath, String aCode, List<Finding> aFound)
    {
        List<Finding> need = aFound.stream().filter(f -> f.site().kind().compareTo(Kind.ROSTER) < 0)
                .toList();
        List<String> out = new ArrayList<>();
        if (need.isEmpty())
        {
            return out;
        }
        Structure structure = new Structure(siteText(aCode), blankLiterals(aCode, true));
        for (Finding f : need)
        {
            int[] scope = structure.scope(f.position());
            int end = scope[1];
            for (Finding next : need)
            {
                if (next.position() > f.position() && next.position() < end)
                {
                    end = next.position();
                }
            }
            Set<Integer> seen = new HashSet<>();
            seen.add(scope[2]);
            int[] h = structure.counts(f.position(), end, scope[2], seen,
                    structure.enclosingCalls(scope[0], f.position()));
            String where = aPath + ":" + f.line() + ": " + f.site().name()
                    + " is not hardened in its scope: ";
            Kind kind = f.site().kind();
            if (kind == Kind.STAX && (h[DTD] == 0 || h[ENTITIES] == 0 || h[RESOLVER] == 0))
            {
                out.add(where + "SUPPORT_DTD=false (" + h[DTD]
                        + "), IS_SUPPORTING_EXTERNAL_ENTITIES=false (" + h[ENTITIES]
                        + "), a non-null setXMLResolver (" + h[RESOLVER] + ")");
            }
            else if (kind == Kind.DOM && h[DOCTYPE] == 0 && (h[EXTERNAL] == 0 || h[SECURE] == 0))
            {
                out.add(where + "disallow-doctype-decl=true (" + h[DOCTYPE]
                        + "), or ACCESS_EXTERNAL_DTD=\"\" (" + h[EXTERNAL]
                        + ") with FEATURE_SECURE_PROCESSING=true (" + h[SECURE] + ")");
            }
            else if (kind == Kind.TRANSFORM && (h[EXTERNAL] == 0 || h[SECURE] == 0))
            {
                out.add(where + "FEATURE_SECURE_PROCESSING=true (" + h[SECURE]
                        + ") and ACCESS_EXTERNAL_DTD=\"\" (" + h[EXTERNAL] + ")");
            }
            else if (kind == Kind.XPATH && h[SECURE] == 0)
            {
                out.add(where + "FEATURE_SECURE_PROCESSING=true (" + h[SECURE] + ")");
            }
        }
        return out;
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
     * blanked: the site scan must not count a factory named in a message, nor the hardening scan a
     * statement quoted in one. With {@code aKeepDoctype} the exact {@link #DOCTYPE_FEATURE} literal
     * is kept, the one literal a hardening statement carries.
     */
    static String blankLiterals(String aCode, boolean aKeepDoctype)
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
                boolean doctype = aKeepDoctype && aCode.startsWith(DOCTYPE_FEATURE, i)
                        && j == i + DOCTYPE_FEATURE.length() - 1;
                if (!doctype)
                {
                    blank(out, i + 1, Math.min(j, n));
                }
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

    /** What a site needs to be hardened with (the kinds before {@code ROSTER} need hardening). */
    enum Kind
    {
        STAX, DOM, TRANSFORM, XPATH, ROSTER, FORBIDDEN
    }


    /** A kind of parser site: its name on the roster, its pattern, its kind. */
    record Site(String name, Pattern pattern, Kind kind)
    {
    }


    /** A site at a position and line of a file (path relative to the module directory). */
    record Finding(String file, int position, int line, Site site)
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


    /**
     * A brace pair of a source: its offsets, its parent's index (-1 for none), its kind
     * ({@code class}, {@code scope} or {@code block}) and the name of the method or constructor it
     * is the body of.
     */
    private static final class Block
    {

        private final int open;

        private final int parent;

        private int close;

        private String kind;

        private String name;

        Block(int aOpen, int aClose, int aParent)
        {
            open = aOpen;
            close = aClose;
            parent = aParent;
        }
    }


    /**
     * The brace structure of one source, read on its site text: every block with its parent,
     * whether it is a class body, and the SCOPES (a method, constructor or initializer body, that
     * is a non-class block directly in a class body, and a lambda body) with the name of the method
     * or constructor each belongs to; and the hardening text the counts are read on.
     */
    private static final class Structure
    {

        private final String scan;

        private final String hardening;

        private final List<Block> blocks = new ArrayList<>();

        private final Map<Integer, Integer> closeOf = new HashMap<>();

        Structure(String aScan, String aHardening)
        {
            scan = aScan;
            hardening = aHardening;
            Deque<Integer> stack = new ArrayDeque<>();
            for (int i = 0; i < scan.length(); i++)
            {
                char c = scan.charAt(i);
                if (c == '{')
                {
                    int parent = stack.isEmpty() ? -1 : stack.peek();
                    blocks.add(new Block(i, scan.length(), parent));
                    stack.push(blocks.size() - 1);
                }
                else if (c == '}' && !stack.isEmpty())
                {
                    blocks.get(stack.pop()).close = i;
                }
            }
            for (Block b : blocks)
            {
                classify(b);
                closeOf.put(b.open, b.close);
            }
            for (Block b : blocks)
            {
                if ("block".equals(b.kind)
                        && (b.parent < 0 || CLASS.equals(blocks.get(b.parent).kind)))
                {
                    b.kind = SCOPE;
                }
            }
        }


        private void classify(Block aBlock)
        {
            int start = 1 + Math.max(scan.lastIndexOf(';', aBlock.open - 1),
                    Math.max(scan.lastIndexOf('{', aBlock.open - 1),
                            scan.lastIndexOf('}', aBlock.open - 1)));
            String head = scan.substring(start, aBlock.open).stripTrailing();
            aBlock.kind = "block";
            if (head.endsWith("->"))
            {
                aBlock.kind = SCOPE;
                return;
            }
            if (CLASS_HEADER.matcher(head).find())
            {
                aBlock.kind = CLASS;
                return;
            }
            head = THROWS.matcher(head).replaceFirst("").stripTrailing();
            if (head.endsWith(")"))
            {
                int k = openParen(head, head.length() - 1);
                if (k >= 0 && ANONYMOUS.matcher(head.substring(0, k)).find())
                {
                    aBlock.kind = CLASS;
                    return;
                }
                head = head.substring(0, Math.max(k, 0));
            }
            Matcher m = NAME_BEFORE.matcher(head);
            if (m.find() && !NOT_A_NAME.contains(m.group(1)))
            {
                aBlock.name = m.group(1);
            }
        }


        private static int openParen(String aText, int aClose)
        {
            int depth = 0;
            for (int k = aClose; k >= 0; k--)
            {
                if (aText.charAt(k) == ')')
                {
                    depth++;
                }
                else if (aText.charAt(k) == '(')
                {
                    depth--;
                }
                if (depth == 0)
                {
                    return k;
                }
            }
            return -1;
        }


        /**
         * {start, end, scope index or -1} of the scope holding {@code aPos}: the innermost scope,
         * or the declaration around it when a class body holds it first (a field initializer).
         */
        int[] scope(int aPos)
        {
            for (int idx = blocks.size() - 1; idx >= 0; idx--)
            {
                Block b = blocks.get(idx);
                if (b.open < aPos && aPos < b.close && SCOPE.equals(b.kind))
                {
                    return new int[]
                    {
                            b.open, b.close, idx
                    };
                }
                if (b.open < aPos && aPos < b.close && CLASS.equals(b.kind))
                {
                    int start = Math.max(scan.lastIndexOf(';', aPos - 1), Math
                            .max(scan.lastIndexOf('{', aPos - 1), scan.lastIndexOf('}', aPos - 1)));
                    return new int[]
                    {
                            start, statementEnd(aPos, b.close), -1
                    };
                }
            }
            return new int[]
            {
                    0, scan.length(), -1
            };
        }


        private int statementEnd(int aPos, int aLimit)
        {
            int j = aPos;
            while (j < aLimit && scan.charAt(j) != ';')
            {
                j = scan.charAt(j) == '{' ? closeOf.get(j) + 1 : j + 1;
            }
            return j;
        }


        /** The names of the calls whose argument list holds {@code aPos} (within its scope). */
        List<String> enclosingCalls(int aStart, int aPos)
        {
            List<String> names = new ArrayList<>();
            int depth = 0;
            for (int k = aPos - 1; k > aStart; k--)
            {
                char c = scan.charAt(k);
                if (c == ')')
                {
                    depth++;
                }
                else if (c == '(' && depth > 0)
                {
                    depth--;
                }
                else if (c == '(')
                {
                    Matcher m = NAME_BEFORE.matcher(scan.substring(aStart, k));
                    if (m.find())
                    {
                        names.add(m.group(1));
                    }
                }
            }
            return names;
        }


        /**
         * The hardening counts the file's method {@code aName} (for {@code this}, the other
         * constructors) adds to a site of scope {@code aCaller} that calls it: the least over its
         * overloads.
         */
        private int[] credit(String aName, int aCaller, Set<Integer> aSeen)
        {
            String name = aName;
            if ("this".equals(aName))
            {
                name = aCaller >= 0 ? blocks.get(aCaller).name : null;
            }
            int[] best = null;
            for (int t = 0; name != null && t < blocks.size(); t++)
            {
                Block b = blocks.get(t);
                if (SCOPE.equals(b.kind) && name.equals(b.name) && t != aCaller
                        && !aSeen.contains(t))
                {
                    Set<Integer> seen = new HashSet<>(aSeen);
                    seen.add(t);
                    int[] got = counts(b.open, b.close, t, seen, List.of());
                    for (int k = 0; best != null && k < got.length; k++)
                    {
                        got[k] = Math.min(got[k], best[k]);
                    }
                    best = got;
                }
            }
            return best == null ? new int[HARDENING.size()] : best;
        }


        /**
         * The hardening counts of {@code [aStart, aEnd)} plus the credit of each call made there
         * and of each name in {@code aAround} (the calls enclosing a site).
         */
        int[] counts(int aStart, int aEnd, int aScope, Set<Integer> aSeen, List<String> aAround)
        {
            String text = hardening.substring(aStart, aEnd);
            int[] got = new int[HARDENING.size()];
            for (int k = 0; k < got.length; k++)
            {
                got[k] = (int) HARDENING.get(k).matcher(text).results().count();
            }
            List<String> names = new ArrayList<>();
            Matcher calls = CALL.matcher(scan.substring(aStart, aEnd));
            while (calls.find())
            {
                names.add(calls.group(1));
            }
            names.addAll(aAround);
            for (String name : names)
            {
                if (!NOT_A_NAME.contains(name))
                {
                    int[] credit = credit(name, aScope, aSeen);
                    for (int k = 0; k < got.length; k++)
                    {
                        got[k] += credit[k];
                    }
                }
            }
            return got;
        }
    }
}
