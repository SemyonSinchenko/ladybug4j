# Design

## Context

See `proposal.md` for motivation and scope. This change produces no spec delta (`.openspec.yaml` sets `skip_specs: true`): it adds no capability and changes no constraint. Its output is evidence for the maintainer and input for changes 28–30.

**Current state (commit `9036582`, stages 01–21 archived):**
- 16 Gradle subprojects. Main/test Java LOC, measured with `wc -l` (raw lines, including comments and blanks): `storage` 20.2K/21.8K, `processor` 11.0K/5.3K, `common` 10.6K/10.1K, `planner` 6.6K/2.0K, `codegen` 6.0K/3.1K, `function` 4.9K/4.3K, `optimizer` 3.5K/26, `binder` 3.4K/169, `parser` 2.4K/2.0K, `expression` 2.1K/1.7K, `tools` 1.6K/0.5K, `main` 1.5K/16.1K, `catalog` 1.3K/0.3K, `transaction` 229/151, `graph` 61/26. `spike` has 1.1K test LOC and no main code; `benchmark` has no Java.
- The test LOC already suggests that optimizer and binder tests live in `main`, but this is not yet proof.
- Named oversized classes: `ValueVector` 1525, `Column` 1319, `PhysicalMapper` 1240, `LogicalOperator` 1197, `CodegenTemplates` 1176, `RelTableScanState` 1002, `CatalogReader` 1000, `StorageContracts` 673.
- Main code has 157 `default` labels, counted with `grep` for `default ->`/`default:`.
- `support-matrix.json` is produced from the `*Contracts` classes through `main.SupportMatrix`. `build-manifest.json` comes from `tools/generate-build-manifest.py`.
- Module edges are fixed in `main/src/test/resources/dependency-edges.json` and checked by `DependencyScannerTest` and `ArchitectureMapTest`.
- Dependencies are locked: `gradle.lockfile`, plus `gradle/verification-metadata.xml` for artifact verification. Error Prone is not a build dependency. Only its annotations appear transitively, in `build-logic`.
- `.git` is read-only inside the agent container, so `git worktree` cannot be used for scratch experiments.

## Goals / Non-Goals

**Goals:**
- Make every number and verdict in the report reproducible from a recorded commit with recorded commands.
- Give changes 28–30 concrete inputs: the contract placement, the table rows, and the classified `default` sites.
- Give the maintainer ranked refactoring candidates that can each be adopted as one change without further analysis.

**Non-Goals:**
- Editing any file outside this change directory, including build files, lockfiles, `docs/`, specs, and `support-matrix.json`.
- Writing the contract Java files. Changes 28–29 create them, and the maintainer owns them.
- Running benchmarks or JMH. The harness arrives in change 27, so hot-path claims here rest on static evidence only.
- Classifying test tiers (unit/golden/compatibility). Change 26 owns that. This change records only where a test lives compared with the module it tests.

## Decisions

### D1. Output layout inside the change directory

```text
25-analyze-refactoring-opportunities/
├── report.md          # the deliverable: human part, then agent part
├── data/              # generated raw tables (CSV/TSV), one file per inventory
└── scripts/           # analysis scripts that regenerate data/ from the tree
```

- `report.md` cites the `data/` files and summarizes them. It does not repeat them in full.
- Every `data/` file starts with a header comment that names the commit and the generating command.
- Scripts use the Python stdlib and JDK tools (`javap`, `jdeps`) only. They run under `timeout`, read the tree, and write only into `data/`.

*Alternative:* put the scripts under `tools/`. Rejected: that would be a repository change outside an analysis-only proposal, and the scripts are one-shot evidence that is archived with the change.

### D2. Measure type and dependency facts from bytecode, not regex

- LOC per package comes from source files. The count separates code, comment, and blank lines with a small lexer that handles `//`, `/* */`, and text blocks.
- Type facts come from `javap -p` over the compiled classes, produced by `timeout 600s ./gradlew classes testClasses --no-daemon`. These facts are: public vs package-private, interface vs class vs record vs enum, sealed, and implemented interfaces. Bytecode resolves nested types, records, and generics that a regex would miscount.
- Fan-in and fan-out at package and class level come from `jdeps -verbose:class` over each module's classes directory with the other modules on the class path.
- "Interface with exactly one implementation" means one implementing class across all main classes. Lambda or anonymous implementations count as implementations, and test-only implementations are reported separately. A test-only second implementation can justify a test seam (AGENTS.md).
- Dead-code candidates are main types with no inbound class edge from any other main or test class, excluding the public API entry points of `main`. A main type that only tests reach is listed as "test-only reachable". Every candidate is checked by hand before it enters the report.
- Placeholders that no change references are support-matrix `PLACEHOLDER` entries, and `UnsupportedFeatureException` sites, whose feature is not named in any proposal under `openspec/changes/2[5-9]*`–`83*`. The match is a keyword search over the proposals, and each hit is confirmed by hand.

*Alternative:* add a Java parser dependency (JavaParser) or ArchUnit. Rejected: a new dependency, even a temporary one, for numbers the JDK tools already give.

### D3. Hypotheses get a verdict only with cited evidence

Each proposal hypothesis gets `CONFIRMED`, `REJECTED`, or `PARTIAL`, with numbers from `data/` and `file:line` references.

- **Oversized classes:**
  - break each down by responsibility: method groups with their line spans and the fields each group touches;
  - say whether a split would separate independent state or only move code around;
  - if one class owns one coherent state machine, the verdict is `REJECTED` even when the class is large.
- **Registry ceremony:** count the lines in each `*Contracts` class that are data (entries) and the lines that are code (builders, validation). Check whether `SupportMatrix` could read a data table instead.
- **Near-empty modules (`graph`, `transaction`):** list what they contain, who depends on them, and which later change (69–74, 68) would fill them. A module with a scheduled filler is a keep or merge question for the maintainer, not an automatic merge.
- **`Optional`/`StringBuilder`/`synchronized` sites:**
  - classify every site as `hot` or `cold`. The hot-path definition is the one in AGENTS.md: per row, value, edge, page, or steady-state batch, plus plan-time enumeration loops;
  - decide by the enclosing method and its callers, traced through `jdeps` edges and the source;
  - a `hot` site becomes a REF finding.
- **One scalar oracle:** for each implemented scalar kernel, list every implementation of its semantics: the `function` kernels, the `expression` evaluators, the `codegen.runtime` helpers, and test reference evaluators. Each duplicate is classified as one of:
  - the oracle;
  - a test-only reference;
  - generated-path support that must stay equal (backed by its differential test);
  - an unjustified second oracle.

### D4. Exhaustiveness audit format

`data/defaults.tsv` has one row per `default` label in main code, and one row per `if`/`else if` chain of three or more branches that compares an enum constant (`==`) or tests a sealed subtype (`instanceof`). Each row records:
- `file:line`;
- the switch kind: statement or expression;
- the subject type and whether it is an enum, a sealed type, or an open domain (`int`/`byte` code, `String`, `char`);
- what the `default` branch does: throw, return a value, or fall through;
- the classification: `open-domain`, `hides-exhaustiveness`, or `closed-primitive`. `closed-primitive` is a raw code switch whose domain a contract table will close in change 29;
- the contract table it will depend on, if any;
- the action recommended for change 30.

The report gives the counts per module and per classification.

### D5. Error Prone probe runs in a scratch copy

- Export the tree with `git archive HEAD | tar -x -C /tmp/ep-probe`. This avoids writes to `.git` and the real tree.
- In the copy:
  - disable dependency verification and locking;
  - apply `net.ltgt.errorprone` with pinned versions;
  - enable only `MissingCasesInEnumSwitch` and `UnnecessaryDefaultInEnumSwitch` as errors, with the JDK 25 `--add-exports`/`-XDcompilePolicy` flags Error Prone documents;
  - run `timeout 900s ./gradlew compileJava --no-daemon`.
- Record the Error Prone and plugin versions, the flags, the outcome, the compile-time overhead (one timed run with the probe and one without), and every finding. Cross-check the findings against `data/defaults.tsv`.
- If artifacts cannot be downloaded or compilation fails for tool reasons, record the failure verbatim and mark the probe `NOT VERIFIED`. Change 30 then takes its architecture-test fallback.

*Alternative:* try it in the real build and revert. Rejected: it would touch lockfiles and verification metadata, which are outside this change's scope.

### D6. Contract-surface inventory and proposed tables

- `data/contract-facts.tsv` lists every cross-cutting fact: logical type identity and support, physical type, width, alignment, Arrow mapping, storage version, page size, node-group size, magic, endianness, null-mask polarity, padding, codec IDs, index kinds, support levels, batch capacity, string limits, and timeouts. Each row records:
  - the value;
  - every definition site (`file:line`);
  - every reader (fan-in);
  - the fixture test that pins it;
  - the proposed home: `Types`, `NativeFormat`, `Limits`, or "stays next to its decoder", following the AGENTS.md rule for structure-specific offsets.
- Duplicate definitions and values that disagree are flagged. A disagreement is a contradiction under D8.
- The human part of `report.md` shows the proposed `Types`, `NativeFormat`, and `Limits` tables as Markdown tables and Java-shaped sketches inside the report. They are not `.java` files.
- The report also recommends where the `contract` package lives: a package in `common` or its own bottom-layer subproject. The recommendation states its effect on `dependency-edges.json`. Change 28 follows this placement.

### D7. Refactoring candidates are change-sized and ranked

Each candidate in the agent part is a `REF-nn` entry with:
- a title;
- the evidence (links into `data/`);
- the scope and the modules it touches;
- the argument that behavior is preserved, naming the existing tests that prove it;
- a risk level (low/medium/high) with its reason;
- the estimated diff size as a LOC range;
- ordering constraints against the order table, for example "before 28" or "after 52 because it moves tests 53 migrates".

Candidates are ranked by expected benefit over risk.

A candidate must fit one change and must not pull in a capability from a later change. A REF that needs a public API change says so explicitly, because that requires a `CHANGELOG.md` entry. The report does not number the changes; the maintainer does that.

### D8. Contradictions stop the analysis item, not the change

The analysis may find a contradiction: code violating a main-spec requirement, two contract facts that disagree, or a support-matrix claim the code cannot perform. Such a finding goes into a `Contradictions` section of the report with both texts quoted and a recommended resolution. The maintainer is told about it before the change is reported complete. Nothing is fixed in this change.

## Risks / Trade-offs

- [The numbers go stale as soon as changes 26+ land] → Record the analyzed commit in the report and in every `data/` header. The scripts are archived, so later changes can rerun them.
- [Static hot/cold classification misjudges a site] → Cite the call chain for each `hot`/`cold` verdict. Sites without a clear call chain are marked `uncertain` and listed for the JFR check after change 27.
- [Dead-code detection misses reflective or Janino-generated references] → Grep codegen templates and resource files for class names before listing a candidate. Generated stages reference only `codegen.runtime` helpers.
- [The analysis turns into refactoring] → No edit outside the change directory. Completion checks `git status --porcelain`.
- [The Error Prone probe needs network access and a large dependency download] → Run it in the scratch copy under a timeout, and record `NOT VERIFIED` instead of retrying indefinitely.

## Migration Plan

Not applicable. Nothing is deployed, and rollback means deleting the change directory.
