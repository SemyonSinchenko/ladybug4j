# Tasks

## 1. Interrupt-safe storage reads

- [x] 1.1 Add `NativeFile` in `storage` (design D1): FFM `open(O_RDONLY | O_CLOEXEC)`, `lseek(SEEK_END)` size, looped `pread` with bounded `EINTR` retry and `errno` capture, idempotent `close`, a normal downcall for native destinations and a `critical(true)` downcall for `byte[]` destinations; verify with `storage` unit tests for full reads, reads at the last page, a short read at end of file, a missing file (same `FormatException` text as `PageFile` today), a closed handle, and a read from a thread with a pending interrupt that succeeds and leaves the interrupt flag set
- [x] 1.2 Switch `PageFile` to `NativeFile`, keeping its lease, size, and diagnostic contracts; verify the existing `PageFile`, `BufferManager`, `PageRangeReader`, index, and node/CSR scan tests pass unchanged, and add a test that interrupts a reader thread repeatedly during whole-file page reads and then reads every page of the fixture again with byte-identical content
- [x] 1.3 Switch `WalInput` to `NativeFile`; verify the WAL inspection fixture tests pass unchanged and add the spec's "Interrupted inspection" scenario (pending interrupt and interrupt during record reads, equal reports, flag preserved, second inspection succeeds)
- [x] 1.4 Make a missing native-access permission or an unsupported OS/architecture fail at database open with a clear located `FormatException` (design Risks); verify with a unit test of the platform check and by confirming no native-access warning appears in the `storage` and `main` test logs
- [x] 1.5 Add a test that a database opens exactly one data-file descriptor for its lifetime (count `NativeFile` opens for the path) across open, concurrent queries, interrupts, and close; verify the "No handle churn" scenario
- [x] 1.6 Run a focused JMH smoke (smoke preset, GC profiler) of single-page reads through `FileChannel` versus `pread` for direct and heap destinations, record time and allocation per operation with exact scope in `openspec/changes/35-1-mid-run-follow-ups/measurements/page-read-smoke.md`, and verify that neither destination shows a regression beyond noise; if heap `pread` regresses, apply the design's fallback before continuing

## 2. Cooperative cancellation

- [x] 2.1 Replace `cancel(true)` in `Task` and `shutdownNow()` in `TaskScheduler.close` with flag-only stopping (design D2), keeping the bounded waits and diagnostics; verify `PipelineRuntimeTest` (join timeout, stuck scheduler close, interrupted coordinator) and `QueryCancellationHarnessTest` pass, and add a test that an abandoned worker is never interrupted (its interrupt flag stays clear until it observes cancellation)
- [x] 2.2 Map interrupts in the `BufferManager` page-load and frame-lock waits and in `RelTableScanState` to `CancellationException`, restoring the flag; verify with a test of the spec's "Interrupted page wait" scenario (`LBJ-processor-execution-cancelled`, the loader's page is published)
- [x] 2.3 Add an architecture test that rejects `cancel(true)`, `shutdownNow(`, and interrupting any thread other than the current one in main sources; verify it passes and that a canary source with each pattern fails it
- [x] 2.4 Add `main` end-to-end tests over the benchmark fixture: a query that times out while workers read pages, followed by a query with correct results; a caller interrupted during shared-state construction failing with cancellation or completing, with its flag set on return; and `Database.close` with a cancelled query still reading pages; verify each passes three times in a row run alone

## 3. Parameterized logical types and catalog decoding

- [x] 3.1 Turn `LogicalType` into the final class of design D3 with sealed `ExtraTypeInfo`, the factories, cached structural hash, contract-backed physical type with decimal precision bounds, and native `toString`; move every `new LogicalType(id)` caller to `of(id)`; verify with `common` unit tests covering every spec scenario of "Parameterized logical types", "Native layout of MAP and UNION types", "Structural type identity", "Native type names", and "Physical types and support come from the contract", and that `ExhaustiveSwitchArchitectureTest` passes
- [x] 3.2 Replace `LogicalTypeFrame.ExtraTypeInfo` with the common `LogicalType` and rewrite `CatalogReader.readLogicalType` as the recursive bounded decoder of design D4; verify with `storage` unit tests over synthetic frames: a round trip (encode as native does, decode, compare) of every extra-info shape including `STRUCT(a INT64[])[]`, and rejection of an oversized field count, an oversized name length, depth 33, a malformed `MAP` child, a `UNION` without its tag field, a zero `ARRAY` size, and a physical-code mismatch, each naming the entry and byte range
- [x] 3.3 Add `typed-decl-db` to `tools/generate-catalog-fixtures.py` with the pinned released `lbug_cli` `v0.21.1` (design D8), regenerate the catalog fixtures and manifest including the native type names, and verify `python3 tools/generate-catalog-fixtures.py --check` passes and a catalog compatibility test decodes every property to its recorded native name
- [x] 3.4 Check whether the fixture database opens: it did not (`non-constant segment declares no pages` on the LIST parent chunk), escalated to the maintainer, who chose to extend this change with open-time nested chunk validation (design D9, tasks 3.7–3.8); remove `NestedTypes` and its support entry, since no caller remains
- [x] 3.5 Bind parameterized property types and keep rejecting their use (design D5); verify `BinderOracleCorpusTest` and binder goldens are unchanged and add a binder test over the fixture snapshot that projecting `l` (`INT64[]`) and filtering on `d` (`DECIMAL(18, 3)`) fail with `LBJ-binder-unsupported-types` and the previous message
- [x] 3.6 Update the `LogicalTypeFrame` and common `LogicalType` contract scope texts and regenerate `support-matrix.json` with `writeSupportMatrix`; verify `SupportMatrixTest` passes and that no human-owned contract file or `contract.sha256` changed
- [x] 3.7 Extend `ChunkedNodeGroup.validateSegment` with the nested chunk rules of design D9 (zero-page nested parents, row-aligned size, offset, and struct field chunks, element and field types, recursive child checks); update the `NodeTable` scope text and regenerate `support-matrix.json` and `build-manifest.json`; verify with `ParameterizedTypeFixtureTest` (the fixture opens, and each parameterized column refuses a scan with no page load) and `NestedChunkValidationTest` (the spec scenarios of "Nested column chunk geometry" and "Nested child chunks match the declared type")
- [x] 3.8 Bound declared `u64` counts and lengths as unsigned in `PageRangeReader.readVectorCount` and `readString` and the two index-buffer length checks; verify with `CatalogTypeFrameTest` high-bit field-count and name-length cases

## 4. Binder structure

- [x] 4.1 Add `BinderScope.copy()` and `saveScope`/`restoreScope` (design D6); verify with `binder` unit tests for the two spec scenarios of "Scope save and restore"
- [x] 4.2 Add sealed `BoundReadingClause`, the three-field `NormalizedQueryPart`, and the exhaustive reading-clause dispatch, and update every consumer (`planner`, `optimizer`, `main`, renderers, tests); verify the binding goldens, `BoundStatementRenderer` output, and `BinderScenarioTest` are unchanged
- [x] 4.3 Split projection binding into `bindProjectionBody(body, ProjectionKind)` with the `RETURN` wrapper and the `WITH` rejection; verify the binder corpus, examples, and goldens are unchanged
- [x] 4.4 Replace the `IllegalArgumentException` guard with the UNION and WITH `UnsupportedSyntax` codes and loop over single queries with a per-query scope clear; verify with tests over hand-built `RegularQuery` inputs (two single queries, one `QueryPart`) and that `UnsupportedSyntaxTest` parser expectations are unchanged

## 5. Planner structure

- [x] 5.1 Add the planning context with `enterNewContext`/`exitContext` and `planQueryGraphCollectionInNewContext` (design D7); verify with a planner unit test of the "Enclosing context restored" scenario
- [x] 5.2 Restructure `Planner` into `planRegularQuery` → `planSingleQuery` → `planQueryPart` → `planReadingClause` → `planMatchClause`, remove `singlePart`, and make `JoinOrderEnumerator`, `PlanValidator`, and `JoinOrderStep` iterate parts; verify `BenchmarkPlanGoldenTest`, `ReferencePlanTest`, `PlanAssemblyTest`, `JoinOrderTest`, `JoinOrderEnumerationTest`, `PlannerExamplesTest`, `OptimizerPipelineTest`, and explain goldens pass without regenerating any golden
- [x] 5.3 Implement `planRegularMatch` (push-down and pull-up split, correlated join node IDs, cross product or inner hash join) and the projection-body predicate filter; verify with planner unit tests over hand-built multi-part `NormalizedSingleQuery` inputs for the "Two parts thread the previous plan", "Projection-body predicate", "Correlated node", and "Pulled-up predicate" scenarios, and that `PlanValidator` accepts each plan
- [x] 5.4 Make a multi-query regular query reject with `UNION` after planning each single query, and update `UnsupportedPlansTest` and the planner placeholder audit; verify the "Hand-built union" scenario and that the optional-match rejection is unchanged
- [x] 5.5 Record the not-ported primary-key-lookup and seeded-chain shortcuts on a non-empty left plan in the architecture map's planner divergences, and remove "multi-part queries" from the `UnsupportedPlans` javadoc and the map; verify `ArchitectureMapTest` passes

## 6. Integration gates

- [x] 6.1 Run `timeout 600s ./gradlew :common:test :storage:test :processor:test :binder:test :planner:test :optimizer:test :main:test --no-daemon` and verify they pass (rerun known flaky tests alone before blaming the change)
- [x] 6.2 Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`, verify both pass, and run `git diff --check`
- [x] 6.3 Confirm with `git status --porcelain` that every implementation, test, fixture, manifest, measurement, spec, and regenerated `support-matrix.json`/`build-manifest.json` file of this change is present for the maintainer's commit

## Workflow follow-up

- The maintainer commits from the host; the container cannot commit.
- Archive the change after review, syncing `storage/page-access`, `storage/wal-read`, `storage/native-node-scan`, `processor/pipeline-runtime`, `common/vector-memory`, `catalog/native-metadata-read`, `binder/query-binding`, and `planner/logical-query` into `openspec/specs/`.
- The maintainer decides separately whether to raise the contract support level of LIST, ARRAY, STRUCT, MAP, and UNION to `CATALOG` (design Open Questions).
