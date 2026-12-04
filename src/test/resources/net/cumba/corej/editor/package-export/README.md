# The package-export golden (PLAN-feature-rule-editor-packaging P3, RV-Q42-Q43 M1)

`PackageExportTest` exports the packages of a branch holding `fixture/` (part of it as uncommitted changes) and
compares the zip with these trees byte for byte: `expected-release/` (the release shape) and `expected-full/` (the
DRAFT-inclusive shape). The expected side is produced by the **corpus driver**, not by the editor, so it is
independent of the editor's input mapping.

- `fixture/` — a corpus root in miniature: `rules-src/checks` / `rules-src/docs` (real corpus rules: CDISC-CG0027,
  CDISC-AD0685 with an ADaMIG companion, CDISC-AD0041 parked, COREJ-SDTM-0014, DRAFT-110004; plus COREJ-SDTM-0900,
  a COREJ rule whose SDTMIG 3.3 and 3.4 legs differ only in their `Scope` — Q11 finding F-P2-1), the corpus's
  `rules-src/package-standards.json`, `rules-src/LICENSE` and `rules-src/source-documents.yaml` (read only by the
  corpus driver's `source/` bundle step), and the id-map registers under `registers/rule-inventory/` with a
  synthetic post-baseline marker (`COREJ-SDTM-0898` unshipped, `COREJ-SDTM-0899` shipped ⇒ a `ruleIdMap` in the
  COREJ SDTMIG 3.3 / 3.4 packages and in `packages.json`).
- `expected-release/` — the driver's `rules-release/` without `source/` (excluded by name, PK-C8).
- `expected-full/` — the driver's `rules/`.

Generated 2026-12-03 from `cumba-corej-rules` `389cf3d6c16768db2a4c176a0803ba9afdac0dea` (PACK Q's corpus clone, a
scratch clone of it; the corpus driver's own test-scope assembly, before Q43 P2 made it a driver over the authoring
API — the P2 contract keeps its bytes) against the installed `cumba-corej-authoring` `fe4597ac` (the driver prints it),
JDK 25.0.5.1:

```
# in a clone of the corpus at that commit
mvn -o test-compile dependency:build-classpath -Dmdep.outputFile=cp.txt -Dmdep.includeScope=test
cp -r <this directory>/fixture/. <work>/ && cd <work>
java -Dcorpus.provenance=false \
  -cp <corpus>/target/test-classes:<corpus>/target/classes:$(cat <corpus>/cp.txt) \
  net.cumba.corej.core.expr.convert.RuleCorpusGenerator <work>/out/rules <work>/out/rules-release
rsync -a --exclude source <work>/out/rules-release/ expected-release/
rsync -a <work>/out/rules/ expected-full/
```

The driver resolves `rules-src` and the registers from the working directory. `-Dcorpus.provenance=false`: no
`corpus` key, as the editor writes none (PK-C8). Regenerate after a change to the fixture or to the packaging code.
