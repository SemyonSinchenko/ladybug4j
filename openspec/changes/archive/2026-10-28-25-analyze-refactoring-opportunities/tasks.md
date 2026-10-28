# Tasks

## 1. Baseline and scripts

- [x] 1.1 Record the analyzed commit (`git rev-parse HEAD`) and create `scripts/`, `data/`, and a `report.md` skeleton with the sections listed in design D1, D3, D6, D7, and D8. Verify that `git status --porcelain` shows changes only under this change directory.
- [x] 1.2 Build the classes with `timeout 600s ./gradlew classes testClasses --no-daemon`. Write `scripts/loc.py` (a stdlib lexer that splits code, comment, and blank lines) and generate `data/loc.tsv` per module and package (design D2). Verify that the per-module raw-line totals match `wc -l` over the same files and that each data header names the commit and command.
- [x] 1.3 Write `scripts/type_facts.py` over `javap -p` (not `types.py`, which would shadow the Python stdlib `types` module). Generate `data/types.tsv` (kind, visibility, sealed, interfaces) and `data/single-impl-interfaces.tsv`, with main and test implementations in separate columns (design D2). Verify by spot-checking five entries against their sources, including one record, one sealed interface, and one nested type.
- [x] 1.4 Write `scripts/deps.py` over `jdeps -verbose:class`. Generate `data/fan.tsv` with fan-in and fan-out per package and per class (design D2). Verify that the module-level edges it derives equal `main/src/test/resources/dependency-edges.json`.

## 2. Inventory and hypotheses

- [x] 2.1 Generate `data/large-classes.tsv` for every main class over 600 LOC. For each class, write a responsibility breakdown in `report.md`: method groups, line spans, and the fields each group touches (design D3). Verify that the eight classes named in the proposal and every other class over 600 LOC have a breakdown with a verdict.
- [x] 2.2 Generate `data/dead-code.tsv`, `data/placeholders-unreferenced.tsv`, and `data/test-location.tsv`. The test-location file lists each test class, its module, the module it tests (from its imports), and a mismatch flag (design D2). Verify each dead-code candidate by hand with a grep for its class name in sources, codegen templates, and resources. Drop false positives, and record why each one was dropped.
- [x] 2.3 Give a verdict on the registry-ceremony and near-empty-module hypotheses. Count the data and code lines per `*Contracts` class and in `SupportMatrix`. For `graph` and `transaction`, list their contents, dependents, and the later changes that fill them (design D3). Verify that each verdict cites `data/` rows or `file:line` evidence.
- [x] 2.4 Classify every `Optional`, `StringBuilder`, and `synchronized` site in main code as `hot`, `cold`, or `uncertain`, with its call chain, in `data/hot-path-sites.tsv` (design D3). Verify that the row count equals a `grep -c` over main sources, and that every `hot` site appears as a REF candidate.
- [x] 2.5 Map each implemented scalar kernel to every implementation of its semantics, and classify each one (design D3). Verify that every implementation is either the oracle or a test reference, or else is backed by a named differential test or reported as a finding.

## 3. Exhaustiveness audit and Error Prone probe

- [x] 3.1 Generate `data/defaults.tsv` covering every `default` label in main code and every enum or sealed-type `if`/`else` chain of three or more branches, classified per design D4. Verify that the `default` row count matches the `grep` count, which is 157 at the baseline commit unless the commit differs, and that `report.md` gives the totals per module and classification.
- [x] 3.2 Run the Error Prone probe in `/tmp/ep-probe`, a copy exported with `git archive HEAD`, as design D5 describes. Record versions, flags, outcome, compile-time overhead, and findings in `report.md`, or record `NOT VERIFIED` with the verbatim failure. Cross-check the findings against `data/defaults.tsv`. Verify that the real tree has no changes outside this directory (`git status --porcelain`).

## 4. Contract surface and refactoring candidates

- [x] 4.1 Generate `data/contract-facts.tsv` with every type, format, codec, index, support-level, and limit fact. Each row records its definition sites, readers, pinning fixture test, and proposed home. Flag duplicates and disagreeing values (design D6). Verify that every `LogicalTypeId` constant, every codec ID, and every index kind in the source has a row.
- [x] 4.2 Write the human part of `report.md`: the proposed `Types`, `NativeFormat`, and `Limits` tables, and the recommended placement of the `contract` package with its effect on `dependency-edges.json` (design D6). Verify that every table row traces to a `data/contract-facts.tsv` row and that no `.java` file was created.
- [x] 4.3 Write the agent part of `report.md`: ranked `REF-nn` candidates in the design D7 format, covering every confirmed hypothesis and every `hot` site. Verify that each candidate fits one change, names the tests that preserve its behavior, states its ordering constraints, and flags any public-API impact.
- [x] 4.4 Fill the `Contradictions` section, or state that none were found (design D8). Verify that each entry quotes both texts with `file:line` and gives a recommended resolution.

## 5. Integration checks

- [x] 5.1 Rerun all scripts from a clean `data/` and confirm the output is identical (`diff -r`). Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon` to confirm the tree is unaffected. Run `git diff --check` and `git status --porcelain`, and confirm that only this change directory changed.
- [x] 5.2 Run `timeout 60s openspec validate 25-analyze-refactoring-opportunities`, and confirm it passes with `skip_specs`.

## Workflow follow-up

- Report every contradiction to the maintainer before declaring the change complete.
- The maintainer reviews `report.md`, decides which `REF-nn` candidates become changes, and inserts them into the order table in `openspec/README.md`.
- Archive the change after review. The archived `report.md` and `data/` are the inputs for changes 28–30.
