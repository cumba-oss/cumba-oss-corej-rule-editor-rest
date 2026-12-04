package net.cumba.corej.editor.run;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.cumba.corej.authoring.AuthoredRuleAssembler;
import net.cumba.corej.authoring.CorpusLicenseText;
import net.cumba.corej.authoring.PackageAssembler;
import net.cumba.corej.authoring.PackageAssembler.Triple;
import net.cumba.corej.authoring.PackageExporter;
import net.cumba.corej.authoring.PackageStandardsMap;
import net.cumba.corej.authoring.RuleFamily;
import net.cumba.corej.authoring.RuleIdMapPackaging;
import net.cumba.corej.core.RulePackageLoader;
import net.cumba.corej.core.RulePackageManifest;
import net.cumba.corej.core.model.Rule;
import net.cumba.corej.core.model.RulePackage;
import net.cumba.corej.editor.corpus.CorpusLayout;
import org.jspecify.annotations.Nullable;

/**
 * The package export inside the worker JVM (PLAN-feature-rule-editor-packaging PK-C3, PK-Q6): reads
 * the exported tree as the corpus generator reads {@code rules-src} (every {@code .yaml} under
 * {@code checks/} keyed by {@code Core.Id}, under {@code docs/} by {@code Core}), assembles and
 * writes the selected packages through the authoring API's {@link PackageExporter} — the corpus
 * build's own code, so the export and the gate cannot disagree — and validates as the build does:
 * the assembly-time refusals, then an engine load of every produced package through its manifest. A
 * valid export is zipped: the packages, {@code packages.json} and the corpus's {@code LICENSE} (its
 * bytes, as the corpus copies it). No {@code corpus} key (a trial export has no corpus build to
 * record) and no {@code source/} bundle (PK-C8).
 *
 * <p>
 * Runs in the worker only: the engine load compiles the user's expressions, which is what the
 * worker's isolation is for.
 * </p>
 */
public final class ExportExecutor
{

    /** A check or docs file that does not parse, or names no id. */
    static final String RULE_UNREADABLE = "RULE_UNREADABLE";

    /** Two check files (or two docs files) naming one id. */
    static final String DUPLICATE_RULE_ID = "DUPLICATE_RULE_ID";

    /**
     * A check or docs file filed under another family's directory than its id's family
     * ({@link RuleFamily#of}): the export copies only the selected families' directories, so it is
     * refused rather than silently left out of its package (lane-2 review M1).
     */
    static final String FAMILY_DIRECTORY = "FAMILY_DIRECTORY";

    /**
     * A check or docs file whose name (without {@code .yaml}) is not the id it names: the server
     * picks the files of an export by their directory, their name and the id the view's index knows
     * (confirmation look on the lane-2 fold, MEDIUM), so a file named for one rule and naming
     * another is refused rather than trusted.
     */
    static final String RULE_FILE_NAME = "RULE_FILE_NAME";

    /** A packaging input missing or unreadable: the standards map, the licence, the id map. */
    static final String PACKAGING_INPUT = "PACKAGING_INPUT";

    /** A produced package (or the manifest) the engine refuses to load. */
    static final String LOAD_FAILED = "LOAD_FAILED";

    /** A rule the engine loads with a load error of its own (reported, not refused). */
    static final String LOAD_ERROR = "LOAD_ERROR";

    /** The licence, corpus-relative. */
    static final String LICENSE = CorpusLayout.LICENSE;

    static final String CHECKS = "rules-src/checks";

    static final String DOCS = "rules-src/docs";

    /** The package tree's directory in the output directory. */
    static final String TREE = "tree";

    /** A zip entry's time: fixed, so one export's bytes do not depend on the clock. */
    private static final LocalDateTime ENTRY_TIME = LocalDateTime.of(1980, 1, 1, 0, 0);

    private ExportExecutor()
    {
    }


    /**
     * Exports the job's selection: the report, and for a valid export the zip {@link ExportJob#ZIP}
     * in the job's output directory.
     *
     * @param aJob
     *            the job
     * @return the report ({@link ExportReport#DONE})
     * @throws IOException
     *             when the exported tree cannot be read or the output cannot be written
     */
    public static ExportReport execute(ExportJob aJob) throws IOException
    {
        long t0 = System.nanoTime();
        Path root = Path.of(aJob.inputRoot());
        Set<String> families = new HashSet<>();
        List<Triple> selection = new ArrayList<>();
        for (ExportJob.PackageRef p : aJob.packages())
        {
            families.add(p.family());
            selection.add(new Triple(p.family(), p.standard(), p.version()));
        }
        List<ExportReport.Problem> problems = new ArrayList<>();
        Map<String, JsonNode> checks = readTree(root, CHECKS, true, families, problems);
        Map<String, JsonNode> docs = readTree(root, DOCS, false, families, problems);
        PackageStandardsMap standards = null;
        String standardsText = text(root, PackageStandardsMap.FILE.toString().replace('\\', '/'));
        if (standardsText == null)
        {
            problems.add(
                    input(PackageStandardsMap.FILE.toString(), "required packaging input missing"));
        }
        else
        {
            try
            {
                standards = PackageStandardsMap.parse(standardsText,
                        PackageStandardsMap.FILE.toString());
            }
            catch (IOException e)
            {
                problems.add(input(PackageStandardsMap.FILE.toString(), e.getMessage()));
            }
        }
        CorpusLicenseText license = null;
        byte @Nullable [] licenseBytes = bytes(root, LICENSE).orElse(null);
        if (licenseBytes == null)
        {
            problems.add(input(LICENSE, "required packaging input missing"));
        }
        else
        {
            try
            {
                license = CorpusLicenseText.parse(new String(licenseBytes, StandardCharsets.UTF_8));
            }
            catch (IllegalArgumentException e)
            {
                problems.add(input(LICENSE, e.getMessage()));
            }
        }
        RuleIdMapPackaging idMap = null;
        try
        {
            idMap = RuleIdMapPackaging.parse(text(root, RuleIdMapPackaging.REGISTER_FILE),
                    text(root, RuleIdMapPackaging.BASELINE_FILE));
        }
        catch (IOException e)
        {
            problems.add(input(RuleIdMapPackaging.REGISTER_FILE, e.getMessage()));
        }
        if (standards == null || license == null || licenseBytes == null || idMap == null
                || !problems.isEmpty())
        {
            return report(problems, List.of(), Map.of(), List.of(), List.of(), t0);
        }

        PackageAssembler assembler = PackageAssembler.tolerant(checks, docs, standards);
        PackageExporter.Export export = PackageExporter.export(assembler, selection,
                aJob.includeDraft(), license, null, idMap);
        export.problems().forEach(p -> problems
                .add(new ExportReport.Problem(p.code(), p.ruleId(), p.file(), p.message())));
        Map<String, List<String>> parked = new TreeMap<>();
        export.parked().forEach(
                (id, triples) -> parked.put(id, triples.stream().map(Triple::fileName).toList()));
        if (!export.valid())
        {
            return report(problems, export.excluded(), parked, List.of(), List.of(), t0);
        }

        // a package's file name comes from authored Standards names: a name that is no plain
        // package file name (a separator, a control character) is refused before anything is
        // written — the engine's manifest reader refuses it too, and the zip must never carry it
        for (String file : export.tree().files().keySet())
        {
            if (!PackageExporter.MANIFEST_FILE.equals(file)
                    && !RulePackageManifest.isPlainPackageFileName(file))
            {
                problems.add(new ExportReport.Problem(LOAD_FAILED, null, file,
                        "no plain package file name (rules-<family>-<standard>-<version>.json):"
                                + " a Standards Name or Version holds a separator or a control"
                                + " character"));
            }
        }
        if (!problems.isEmpty())
        {
            return report(problems, export.excluded(), parked, List.of(), List.of(), t0);
        }
        Path out = Path.of(aJob.outputDir());
        Path tree = Files.createDirectories(out.resolve(TREE));
        for (Map.Entry<String, String> f : export.tree().files().entrySet())
        {
            Files.writeString(tree.resolve(f.getKey()), f.getValue(), StandardCharsets.UTF_8);
        }
        List<ExportReport.Problem> loadErrors = new ArrayList<>();
        List<ExportReport.Exported> exported = new ArrayList<>();
        load(tree, problems, loadErrors, exported);
        if (!problems.isEmpty())
        {
            return report(problems, export.excluded(), parked, List.of(), loadErrors, t0);
        }
        zip(export.tree().files(), licenseBytes, out.resolve(ExportJob.ZIP));
        return report(problems, export.excluded(), parked, exported, loadErrors, t0);
    }


    /**
     * The engine load of the written tree (PK-Q6): the manifest through its reader, every package
     * it names through {@link RulePackageLoader}. A package that fails to load is a problem; a rule
     * loaded with an error of its own is a load error.
     */
    private static void load(Path aTree, List<ExportReport.Problem> aProblems,
            List<ExportReport.Problem> aLoadErrors, List<ExportReport.Exported> anExported)
    {
        RulePackageManifest manifest;
        try
        {
            manifest = RulePackageManifest.load(aTree);
        }
        catch (IOException | RuntimeException e)
        {
            aProblems.add(new ExportReport.Problem(LOAD_FAILED, null, PackageExporter.MANIFEST_FILE,
                    "the engine cannot read the manifest: " + e.getMessage()));
            return;
        }
        for (RulePackageManifest.Entry e : manifest.packages())
        {
            anExported.add(new ExportReport.Exported(e.file(), e.family(), e.standard(),
                    e.version(), e.ruleCount()));
            RulePackage pkg;
            try (var in = Files.newInputStream(aTree.resolve(e.file())))
            {
                pkg = RulePackageLoader.load(in);
            }
            catch (IOException | RuntimeException ex)
            {
                aProblems.add(new ExportReport.Problem(LOAD_FAILED, null, e.file(),
                        "the engine cannot load the package: " + ex.getMessage()));
                continue;
            }
            Map<String, Rule> rules = pkg.getRules();
            if (rules == null)
            {
                continue;
            }
            new TreeMap<>(rules).forEach((id, rule) ->
            {
                if (rule != null && rule.getLoadError() != null)
                {
                    aLoadErrors.add(new ExportReport.Problem(LOAD_ERROR, id, e.file(),
                            rule.getLoadError()));
                }
            });
        }
    }


    /** Writes the tree's files, then the licence's bytes as {@code LICENSE}. */
    private static void zip(Map<String, String> aFiles, byte[] aLicense, Path aZip)
        throws IOException
    {
        try (OutputStream file = Files.newOutputStream(aZip);
                ZipOutputStream zip = new ZipOutputStream(file, StandardCharsets.UTF_8))
        {
            for (Map.Entry<String, String> f : aFiles.entrySet())
            {
                entry(zip, f.getKey(), f.getValue().getBytes(StandardCharsets.UTF_8));
            }
            entry(zip, CorpusLicenseText.FILE, aLicense);
        }
    }


    private static void entry(ZipOutputStream aZip, String aName, byte[] aBytes) throws IOException
    {
        ZipEntry e = new ZipEntry(aName);
        e.setTimeLocal(ENTRY_TIME);
        aZip.putNextEntry(e);
        aZip.write(aBytes);
        aZip.closeEntry();
    }


    /**
     * Every {@code .yaml} under {@code aDir} of the tree, keyed as the corpus generator keys it
     * ({@code Core.Id} for a check, {@code Core} for a docs sidecar). A file that does not parse or
     * names no id is a problem when its family directory (the first segment under {@code aDir}) is
     * a selected family — the corpus build fails on it too; it is left out otherwise, since it
     * reaches no selected package. A file whose family directory is not its id's family
     * ({@link RuleFamily#of}), or whose name is not its id, is left out, and a problem
     * ({@link #FAMILY_DIRECTORY}, {@link #RULE_FILE_NAME}) when either family is selected; such a
     * file still counts for {@link #DUPLICATE_RULE_ID}, which is a problem when its id's family or
     * its directory is selected. These three are the editor's export conventions, stricter than the
     * corpus build: that keys every file by its id alone, with no file-name, directory or duplicate
     * guard (a second file naming an id silently replaces the first). The real corpus meets them —
     * every file's stem is its id, its directory its family, no id twice.
     */
    static Map<String, JsonNode> readTree(Path aRoot, String aDir, boolean aChecks,
            Set<String> aFamilies, List<ExportReport.Problem> aProblems)
        throws IOException
    {
        Path dir = aRoot.resolve(aDir);
        Map<String, JsonNode> out = new HashMap<>();
        if (!Files.isDirectory(dir))
        {
            return out;
        }
        Map<String, String> fileOf = new HashMap<>();
        List<Path> files;
        try (Stream<Path> walk = Files.walk(dir))
        {
            files = walk.filter(p -> p.toString().endsWith(".yaml") && Files.isRegularFile(p))
                    .sorted().toList();
        }
        for (Path p : files)
        {
            String rel = aRoot.relativize(p).toString().replace('\\', '/');
            Path inDir = dir.relativize(p);
            String directory = inDir.getNameCount() > 1 ? inDir.getName(0).toString() : null;
            boolean selected = directory != null && aFamilies.contains(directory);
            String key;
            JsonNode node;
            try
            {
                node = AuthoredRuleAssembler
                        .readYamlTree(Files.readString(p, StandardCharsets.UTF_8));
                if (node == null)
                {
                    throw new IllegalArgumentException("an empty document");
                }
                key = aChecks ? PackageAssembler.checkKey(node) : PackageAssembler.docKey(node);
            }
            catch (IOException | RuntimeException e)
            {
                if (selected)
                {
                    aProblems.add(new ExportReport.Problem(RULE_UNREADABLE, null, rel,
                            "the file cannot be read as a rule's " + (aChecks ? "check" : "docs")
                                    + ": " + e.getMessage()));
                }
                continue;
            }
            String family = RuleFamily.of(key);
            boolean reached = selected || aFamilies.contains(family);
            boolean misfiled = false;
            if (directory != null && !directory.equals(family))
            {
                // the server copies the selected families' directories and, of the others, the
                // files named into a selected family or naming an id of one: a rule filed under
                // another family than its id's would leave, or wrongly join, a package unseen —
                // refused when it reaches one
                misfiled = true;
                if (reached)
                {
                    aProblems.add(new ExportReport.Problem(FAMILY_DIRECTORY, key, rel,
                            rel + " is filed under " + directory + " but " + key + " is of family "
                                    + family + ": move it to " + aDir + "/" + family + "/"));
                }
            }
            String stem = p.getFileName().toString();
            stem = stem.substring(0, stem.length() - ".yaml".length());
            if (!stem.equals(key))
            {
                misfiled = true;
                if (reached)
                {
                    aProblems.add(new ExportReport.Problem(RULE_FILE_NAME, key, rel,
                            rel + " is named " + stem + " but names " + key + ": rename it to "
                                    + key + ".yaml"));
                }
            }
            String first = fileOf.putIfAbsent(key, rel);
            if (first != null)
            {
                if (reached)
                {
                    aProblems.add(new ExportReport.Problem(DUPLICATE_RULE_ID, key, rel,
                            "both " + first + " and " + rel + " name " + key));
                }
                continue;
            }
            if (!misfiled)
            {
                out.put(key, node);
            }
        }
        return out;
    }


    private static @Nullable String text(Path aRoot, String aPath) throws IOException
    {
        return bytes(aRoot, aPath).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }


    private static Optional<byte[]> bytes(Path aRoot, String aPath) throws IOException
    {
        Path p = aRoot.resolve(aPath);
        return Files.isRegularFile(p) ? Optional.of(Files.readAllBytes(p)) : Optional.empty();
    }


    private static ExportReport.Problem input(String aFile, @Nullable String aMessage)
    {
        return new ExportReport.Problem(PACKAGING_INPUT, null, aFile.replace('\\', '/'),
                String.valueOf(aMessage));
    }


    private static ExportReport report(List<ExportReport.Problem> aProblems,
            List<String> anExcluded, Map<String, List<String>> aParked,
            List<ExportReport.Exported> anExported, List<ExportReport.Problem> aLoadErrors,
            long aStartNanos)
    {
        return new ExportReport(ExportReport.DONE, null, null, aProblems, anExcluded,
                new LinkedHashMap<>(aParked), anExported, aLoadErrors,
                (System.nanoTime() - aStartNanos) / 1_000_000);
    }
}
