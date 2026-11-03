# Tasks

## 1. Confirm the scope

- [x] 1.1 Find every main-source path that writes a chunk's selection through `selectionWriter()`,
  `selectAll` or `SelectionEdits` after pulling a child:
  `rg -n "selectionWriter\(\)|selectAll\(|SelectionEdits\." --type java */src/main`. For each path,
  record in the PR description whether it restores before its next pull. Expected without a
  restore today: `Filter`, `NodeLabelFilter`, `GeneratedRegionState`. Expected with a restore:
  `Flatten`, `Skip`, `HashJoinProbe`. `Limit` ends its pipeline and is exempt, as in native. If any
  other operator rewrites a re-emittable input selection (for example `QueryPrimaryKeyLookup`),
  give it the D3 protocol in this change and list it.
- [x] 1.2 Write the failing regression first: `main/src/test/java/.../main/planner/FilterAcrossFlattenTest.java`
  (design D5). It runs these queries over `csr-scan/csr-deletes-db` through `Connection` and through
  `InMemoryQueries` on `CsrDeletesInMemory.storage()`:
  - `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a <> b RETURN count(*)` → 34;
  - the same pattern with `WHERE a.id < b.id` → 17;
  - the same pattern with `WHERE a.id > 3 AND a <> b` → 23.

  Put the hand counts in a comment. Run the first two in `CodegenOptions.Mode` `INTERPRETED`,
  `EAGER` and `TIERED` (see `CodegenModesTest` for how a database is opened with a mode). In
  `TIERED`, execute the prepared statement more than `tieredThreshold` times (or set a threshold
  of 1 and execute twice) and assert the count on every execution, so both the scalar and the
  compiled runs are checked; check through `explainCodegen()` whether `EAGER` compiled a region
  containing the filter. If neither query compiles one (for example, node comparison is not
  eligible), the region path is covered by task 2.3's test instead; say so in the PR description. Confirm that the test fails before the fix, and note the
  wrong values in the PR description.

## 2. Implementation

- [x] 2.1 D1 and D2: move `SelectionEdits.Saved` to `processor/.../processor/SavedSelection.java`
  (`public final`, `WORKER_LOCAL` Javadoc, public `save`/`restore`/`selected`/`position`). Make
  `ALL` saves O(1): record `start`/`count`, have `position(i)` return `start + i`, and do not fill
  the positions array. Switch `Flatten`, `Skip` and `HashJoinProbe` to it and remove the nested
  class. Add `processor/src/test/java/.../processor/SavedSelectionTest.java`: round-trips of
  `ALL` (start 0 and start > 0), `INDEXED`, `BITMASK`, empty and full-capacity selections, each
  through save → overwrite through `selectionWriter()` → restore, asserting form, domain and
  positions. Verify with `timeout 600s ./gradlew :processor:test --no-daemon`.
- [x] 2.2 D3: in `Filter.createLocalState`, when `!evaluator.isResultFlat()`, create a
  `SavedSelection` sized to `selectChunk.capacity()` and apply the restore → pull → save → select
  protocol with an `edited` flag (the `Skip` pattern). Apply the same protocol in
  `NodeLabelFilter.next()` for its ID chunk, only when that chunk's domain state is not `FLAT`.
  Update both classes' Javadoc to cite native `SelVectorOverWriter`. Keep the profile counters
  unchanged: `SCALAR_ROWS` still counts the input selection, which is now the full restored one.
- [x] 2.3 D4: in `GeneratedRegionState`, build one `SavedSelection` per domain that `publish()`
  refines, at construction, from the same data `publish()` iterates over. Before each pull, if the
  previous call published, restore those domains next to the `savedMultiplicity` restore. After
  each pull, save them. Set the flag in `publish()`. Add a test in
  `codegen/src/test/java/.../codegen/GeneratedRegionStateTest.java` (or `RegionHarness`) that
  feeds one region the same unflat batch under several flat tuples and asserts that each
  published selection equals the scalar `Filter`'s.
- [x] 2.4 Operator coverage for `NodeLabelFilter`: find a query whose EXPLAIN shows
  `NODE_LABEL_FILTER` above a `FLATTEN` of a sibling group. Use an in-memory `TestCatalog` with two
  node tables, for example an unlabeled end node. If one exists, add it to
  `FilterAcrossFlattenTest` with a hand count. If the binder or planner cannot produce the shape
  today, add a processor-level test with a hand-built child that replays one batch, and say so in
  the PR description.
- [x] 2.5 Metadata: add the `SavedSelection` support entry to `ProcessorContracts` (follow the
  pattern of the existing worker-local entries), its row in
  `docs/not-for-humans/architecture-map.md`, and its classification in `OwnershipMetadataTest`.
  Regenerate with `timeout 600s make support-matrix` and `timeout 600s make build-manifest`.
  Verify that `ProcessorContractsTest`, `SupportMatrixTest`, `ArchitectureMapTest`,
  `OwnershipMetadataTest` and `checkBuildManifest` pass.

## 3. Allocation and regression evidence

- [x] 3.1 Add the `WHERE a <> b` query to the steady-state allocation-budget test that covers
  filters (`main/src/test/java/.../main/ExecutionAllocationBudgetTest.java`, or the processor
  test it delegates to). Assert the per-batch budget of the hot-path rules. Verify with a focused
  Gradle run.
- [x] 3.2 Run `FilterAcrossFlattenTest`, `InMemoryQueriesTest`, `CodegenModesTest`,
  `BenchmarkFragmentEquivalenceTest`, the codegen differential tests (`:codegen:test`) and
  `:processor:test`. Verify that all pass and that 1.2's test now passes in every mode.

## 4. Verification

- [x] 4.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`,
  `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. The Python TUI failures under
  the container's Python 3.14 (`textual/filter.py`) are environmental and were seen in change 118.
  If they appear, list them separately and confirm that every Java task is green.
- [x] 4.2 Smoke only: run `make bench-run` on the LDBC SF0.1 database with two filtering
  regression queries (for example q01 and q09) in interpreted mode, before and after the change,
  with `ARGS="--forks 1 --runs 5"`. Report the medians as a smoke result, not a benchmark
  conclusion. If the SF0.1 database is missing, report that and skip this task.

## Workflow follow-up

- Change 118-add-id-function is paused at its tasks 2.3, 3.1 and 3.2. After this change is
  archived, it resumes with its `IdFunctionQueriesTest` (34 / 12 / 34) unchanged.
