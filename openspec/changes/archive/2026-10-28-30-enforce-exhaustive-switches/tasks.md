# Tasks

## 1. Inventory

- [x] 1.1 Write `sites.tsv` in this change directory: one row per `default` label in main code at the current HEAD (all Java subprojects, including `benchmark`), plus the three audited chains (`WalInspector.hasOpaqueVector`, `WalInspect.renderRecordLine`, `PlanPrinter.rewriteFields`). Columns: `file:line`, enclosing member, selector type, classification (`enum`, `sealed`, `closed-raw`, `open`), design D3 treatment, and the change 25 `defaults.tsv` row it continues (or `new`). Verify that the row count equals `grep -rnE "default ->|default:" --include=*.java */src/main/java | wc -l` plus 3, and that every `open` row has a primitive, boxed, `String`, `char`, or non-sealed class selector.
  - Result: 127 `default` rows (grep: 127) + 3 chain rows + 11 gate-only statement-switch rows (task 2.1) = 141 rows. Classification: 64 `enum`, 36 `sealed`, 4 `closed-raw`, 37 `open`. Open selectors: 20 `int`, 10 `String`, 4 `char`, 3 `Object`. Line numbers are HEAD lines, taken from the gate's own inventory before any edit; change 25 rows are matched by file and member.

## 2. Exhaustiveness gate

- [x] 2.1 Add the javac Tree API scanner and `ExhaustiveSwitchArchitectureTest` under `main/src/test/java/.../main/architecture/` per design D2, with the source roots of every Java subproject's `src/main/java` passed from `main/build.gradle.kts` as a system property and declared as test inputs. Add the canary self-test from the spec scenario "Gate detects its own canaries" and verify it passes. Run the gate against the tree, record its elapsed time here, and verify its report lists exactly the `enum` and `sealed` rows of `sites.tsv` plus any statement switches missing constants (add those rows to `sites.tsv`). Mark the tree test `@Disabled("enabled in task 5.1")` until the conversions land, so every intermediate tree builds.
  - Result: the gate analyzed 527 sources in 2.9 s (2.8 s for 528 after the change), well under the 60 s split threshold. Its report at HEAD listed exactly the 86 `enum`/`sealed` default rows plus 11 statement switches missing constants (all 11 also had a `default`). The canary self-test passes.
  - `@Disabled` was not needed: every conversion landed in the same working tree before the next build, so no intermediate tree carries the gate red.

## 3. Conversions over enums and sealed types

- [x] 3.1 Convert the `enum` and `sealed` rows in `planner` and `optimizer` (mainly `LogicalOperator`) per design D3, including the `PlanPrinter.rewriteFields` chain. Verify with `timeout 600s ./gradlew :planner:test :optimizer:test --no-daemon` and the planner/optimizer goldens in `:main:test --tests '*planner*' --tests '*optimizer*'`.
- [x] 3.2 Convert the `enum` and `sealed` rows in `function` and `expression` (including `CastRules`, `ScalarImplementation`, `ComparisonKernels`, `BoundValue`) per design D3. Verify with `timeout 600s ./gradlew :function:test :expression:test --no-daemon` and `:main:test --tests '*expression*'` (scalar differential tests included).
  - `VectorHashFunctions.hashIdsVector`: once the `default` is gone, javac does not treat a complete enum statement switch as exhaustive for definite assignment, so `from`/`to` are initialized to `0`. Every arm assigns both or returns.
- [x] 3.3 Convert the `enum` and `sealed` rows in `codegen` and `processor` per design D3. Verify with `timeout 600s ./gradlew :codegen:test :processor:test --no-daemon` and the generated-vs-scalar differential tests in `:main:test`.
  - `Capabilities.comparison`, `CodegenTemplates.flatValue`, and `flatValid` became `return switch` expressions for the same definite-flow reason. `CodegenTemplates.batchNode` initializes `truth`/`validity` to `null` because its `TO_DATE` arm returns early, so a switch expression cannot express it.
- [x] 3.4 Convert the `enum` and `sealed` rows in `binder`, `catalog`, `common`, `parser`, `main`, `tools`, and `benchmark`, and the `WalInspector`/`WalInspect` chains, per design D3. Verify with each module's `test` task under `timeout 600s`, and that `tools.WalInspectTest` and `storage.wal.WalInspectorTest` outputs are byte-identical.
- [x] 3.5 Run the gate (temporarily without `@Disabled`, locally) and verify it reports no `enum` or `sealed` violation and no statement switch missing a constant.

## 4. Raw codes and open domains

- [x] 4.1 Replace the `ColumnPredicate` int codes with a package-private storage enum carrying the native `ExpressionType` code, and switch on it with no `default`. Verify with the storage zone-map and predicate tests, and that rendered predicate text is unchanged.
  - `ColumnPredicateKind` (package-private). The public int constants and `compare(int, long)` stay the API boundary, and the code is decoded once there with the same `IllegalArgumentException` text. The old `EXPR<n>` rendering fallback was unreachable (no predicate with another code can be constructed) and is gone.
- [x] 4.2 Convert every remaining `closed-raw` row in `storage` and `common` to a boundary decode through the contract enum lookup followed by an exhaustive enum switch (design D3). Verify with `timeout 600s ./gradlew :common:test :storage:test --no-daemon`, including the fixture tests that assert unknown-code `FormatException` text unchanged.
  - The only remaining raw site was `StorageMetadataReader.readColumnChunkData`. It now switches on `LogicalTypeUtils.physicalByCode`; `readLogicalType` already rejects unknown physical codes with the located `FormatException`, so error points and text are unchanged.
- [x] 4.3 In `JoinPayloads` and `RowBuffer`, make the 1-byte width explicit and make the default throw a deterministic exception naming the width (or validate the width once at construction, design D4). Add a unit test that an unsupported fixed width fails, and verify the hash-join and row-buffer allocation-budget tests stay green.
  - Per-row `case 1` explicit, and the default throws `IllegalStateException("unsupported fixed width " + width)`. Construction-time validation was not chosen: `VectorLayout.fixedWidth` admits widths up to `Limits.MAX_FIXED_BYTE_WIDTH`, so a 16-byte column with no rows would newly fail. `appendFixed` already throws for such widths, so the read-side defaults are unreachable and no working path changes. Test: `processor` `RowBufferWidthTest`.
- [x] 4.4 Review every `open` row: its default throws or returns an "unknown" value, never a closed-domain member. Fix any that does not, and record the verdict per row in `sites.tsv`. Verify the format and WAL inspector tests that render unknown raw codes are unchanged.
  - One more fix: `CodegenTemplates.column` returned `MemorySegment` from its default for the `d`/`t`/`q`/`n`/`o` prefixes. They are now listed, and the default throws. Verdicts are in the `verdict` column of `sites.tsv`.

## 5. Gate on and integration

- [x] 5.1 Remove `@Disabled` from `ExhaustiveSwitchArchitectureTest` and verify it passes on the tree and fails when a `default` arm is added to a `LogicalTypeId` switch (manual check, reverted).
  - Manual check: a `default -> false;` added to `LogicalTypeUtils.isNested` made the gate fail with `common/.../LogicalTypeUtils.java:145 LogicalTypeId default over enum`; the file was restored.
- [x] 5.2 Verify no dependency change: `git diff --stat` shows no lockfile or `gradle/verification-metadata.xml` edit, no contract file or `contract.sha256` edit, and `support-matrix.json`/`build-manifest.json` regenerate identically.
  - Result: no lockfile, `gradle/verification-metadata.xml`, contract file, or `contract.sha256` in `git status`. `generateBuildManifest` and `:main:writeSupportMatrix` leave both files unchanged.
- [x] 5.3 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`; record results here. Run `timeout 60s openspec validate 30-enforce-exhaustive-switches --strict` and verify it is valid.
  - Result: `checkFormat` passed; `check` passed (BUILD SUCCESSFUL in 3m 40s, 2455 tests, 0 failures, 0 skipped); `git diff --check` clean; `openspec validate --strict` valid.

## Workflow follow-up

- Maintainer commits from the host; confirm `git status --porcelain` shows nothing of this change left untracked and that the committed tree builds on its own.
- Archive the change and sync the `common/contract-surface` delta.
