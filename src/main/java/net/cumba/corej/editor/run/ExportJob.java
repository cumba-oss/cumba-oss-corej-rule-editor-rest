package net.cumba.corej.editor.run;

import java.util.List;

/**
 * What a package-export worker needs (PLAN-feature-rule-editor-packaging PK-C3): the branch's
 * packaging inputs exported under the workspace lock into a server-owned scratch tree laid out as
 * the corpus is ({@code rules-src/checks/**}, {@code rules-src/docs/**},
 * {@code rules-src/package-standards.json}, {@code rules-src/LICENSE}, the two id-map registers
 * under {@code registers/rule-inventory/}), the selection, and where the zip goes — all by value or
 * by server-chosen absolute path. Written to the worker's stdin as JSON, like {@link RunJob}.
 *
 * @param inputRoot
 *            the absolute exported tree, the corpus root of the export
 * @param packages
 *            the selected packages
 * @param includeDraft
 *            {@code false} for the release shape (an unreleased family's package is left out),
 *            {@code true} for every selected family
 * @param outputDir
 *            the absolute directory the worker writes the package tree and the zip into (it exists,
 *            empty)
 */
public record ExportJob(String inputRoot, List<PackageRef> packages, boolean includeDraft,
        String outputDir)
{

    /** The file name of the zip in {@link #outputDir}. */
    public static final String ZIP = "export.zip";

    /** The selection copied. */
    public ExportJob
    {
        packages = List.copyOf(packages);
    }

    /**
     * A package identity on the wire.
     *
     * @param family
     *            the rule family ({@code CDISC}, {@code COREJ}, …)
     * @param standard
     *            the standard name ({@code SDTMIG}, {@code TIG-SDTM}, …)
     * @param version
     *            the standard version ({@code 3.4})
     */
    public record PackageRef(String family, String standard, String version)
    {
    }
}
