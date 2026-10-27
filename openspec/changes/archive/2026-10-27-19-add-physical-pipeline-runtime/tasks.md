# Tasks

## 1. Native facts, plan audit, and fixtures

- [x] 1.1 Re-read every native fact in design Context at `v0.21.1` with `git -C ladybug show v0.21.1:<path>`. That covers mapping and descriptors, the `children[0]` init/finalize recursion, cutting only at sinks, single-threaded tasks, finalize-once and first-error rules, node-scan morsels with `MORSELS_PER_THREAD_TARGET`, FTable scan morsels, extend drain and skip, source-mode extend, flatten, limit/skip counters, multiplicity reducer, result collector merge, primary-key scan, and the profiler. Record each one with path, line, and text in `fixtures/native-v47/pipeline/pipeline-fixture-manifest.json` `nativeFacts`, and record any correction in design.md. Verify that `python3 tools/generate-pipeline-fixtures.py --check` re-validates every cited line against the tag.
- [x] 1.2 Add a `:main` test that optimizes all 30 benchmark queries against `benchmark-small-db` statistics and lists every logical operator type and variant in the output (scan type, accumulate type, join type). Verify that every variant appears in the design D3 mapping table as implemented or as a named placeholder. Any variant missing from the table is a design gap, to be resolved in design.md before task group 3.
- [x] 1.3 Write `tools/generate-pipeline-fixtures.py` (design D15). It uses the released `liblbug` `v0.21.1` through `ctypes` on a temporary copy of `benchmark-small-db`, gives every subprocess and oracle call a timeout, and records canonical sorted result rows for the fixed hash-join-free query list, plus the asset URL and SHA-256. Verify that `--check` regenerates equal results, and that `--check-offline` passes without the checkout or the oracle and is wired into Gradle `check`.

## 2. Storage and transaction primitives

- [x] 2.1 Add `NodeTableScanState.openRange(start, end)` with alignment and bounds checks, and re-express the sequential scan through it (design D6). Verify with tests that range scans over every group and aligned sub-range of the node-scan fixtures concatenate to the sequential output, that misaligned and out-of-range ranges are rejected before page access, and that the stage-16 page-reuse and allocation-budget tests still pass with range reopening.
- [x] 2.2 Implement `ReadOnlyTransaction` and the read-view `Snapshot`, keeping write, MVCC, commit, and rollback as placeholders (design D13). Verify that a pending-WAL fixture is refused with no file modified, that close is idempotent, and that `TransactionContractsTest` and the placeholder audit rows for the write paths pass.

## 3. Operator model, mapper, and pipelines

- [x] 3.1 Replace the processor marker interfaces with the prototype/local/shared model (design D2): `PhysicalOperator`, `PhysicalOperatorType`, `OperatorLocalState`, `OperatorSharedState`, `Sink`, `ExecutionContext`, and `WorkerContext`. Add `catalog`, `storage`, and `transaction` to the `:processor` build. Verify that `checkDependencyEdges` passes with the edge table unchanged, and that prototypes are immutable and hash-cached in unit tests.
- [x] 3.2 Implement `PhysicalMapper` and `ResultSetDescriptor` for every row of the D3 table: implemented operators, root result collector, pushed-predicate placement, index access-mode check, and the deferred-operator placeholder classes with their `LBJ-processor-*` diagnostics. Verify with tests for deterministic IDs, root sink insertion, descriptors equal to the logical schema groups, each placeholder failing with no governor reservation or snapshot, and the unavailable access-mode diagnostic.
- [x] 3.3 Implement `Pipeline` decomposition and the three boundary kinds, plus `PhysicalPlan.explain()` (design D4). Verify that a scan–extend–filter–projection plan is one pipeline with two expression-stage regions split by the extend, that an accumulate plan forms a dependency pipeline, and that golden explanations pass for the benchmark fragments.

## 4. Sources and streaming operators

- [x] 4.1 Implement `ScanNodeTable` with `NodeScanMorsels`, plus `PrimaryKeyScanNodeTable`, `DummyScan`, and `EmptyResult` (design D6). Verify exact-once offset coverage with 1, 2, and 8 workers over multi-group, partial-last-group, fewer-groups-than-workers, and multi-table cases; that only non-empty batches are emitted; that the primary-key scan returns at most one row and reports its mode; and that an allocation-budget test passes.
- [x] 4.2 Implement `ScanRelTable` for forward, backward, and both directions with continuation and empty-batch skipping (design D7). Verify on `csr-scan-db` that the degree 2047, 2048, and 2049 lists are emitted exactly once in adjacency order, that both directions emit every edge once, that packed slices and an unflat neighbour group are preserved, and that an allocation-budget test passes.
- [x] 4.3 Implement `Filter`, `NodeLabelFilter`, and `Projection` over the stage-18 evaluators, created once per worker (design D5). Verify that selections are refined in place with their form preserved, that factorized groups are untouched, that no copy is counted, and that an allocation-budget test passes across all selection forms.
- [x] 4.4 Implement `Flatten`, `Skip`, `Limit`, and `MultiplicityReducer` (design D8). Verify that flatten emits every selected row once without copying and restores the selection; that the limit and skip totals are exact with 1 and 8 workers, including an overshooting batch; that the multiplicity reducer re-emits with multiplicity 1; and that allocation-budget tests pass.

## 5. Sinks, scheduler, cancellation, and profile

- [x] 5.1 Implement `ResultCollector`, `CollectedTable`, `FactorizedTableScan`, and flat-column `Accumulate`, with `CopyReason.RESULT` and result-scope transfer (design D11). Verify multiplicity expansion and flattening counts, combine and finalize ordering, single-worker deterministic order across repeated runs, accumulate → dependent-scan coverage with several workers, governor growth denial without a partial result, and that a result stays readable after query-scope close until it is itself closed.
- [x] 5.2 Implement `TaskScheduler`, `QueryProcessor`, and `ExecutionOptions` with finite timeouts (design D9, D10). Verify with test-fixture sinks that finalize runs exactly once after every combine, that dependent pipelines start only after finalize, and that the scheduler closes with a bounded join.
- [x] 5.3 Add the failure, cancellation, and timeout tests. A failing operator at batch *k* with 4 workers yields the first error with its operator and pipeline IDs. External cancellation yields the stable cancellation diagnostic. A test-only operator that ignores cancellation yields the timeout diagnostic. Verify that after every case, native bytes, page pins, leases, and the snapshot return to their baselines, and that the query scope reports no leak.
- [x] 5.4 Implement `OperatorProfile` and `QueryProfile` with worker-local counters merged after the join (design D12). Verify that the counters match the work on a scan–extend–result plan, that row, expansion, and morsel totals are independent of worker count, and that profiling does not change the per-batch allocation budget.
- [x] 5.5 Update `ProcessorContracts` and `TransactionContracts` with every new public type and placeholder, and the `OwnershipMetadataTest` rows for the stateful entries. Verify that `ProcessorContractsTest`, `TransactionContractsTest`, and `OwnershipMetadataTest` pass.

## 6. Main API and end-to-end equivalence

- [x] 6.1 Implement the read-only `Database`, `Connection`, `PreparedStatement`, and `QueryResult` (design D14), marked `PARTIAL`. Verify that opening `benchmark-small-db` and executing a filter query returns typed rows; that a hash-join query fails at prepare with the stage-20 diagnostic; that `interrupt` cancels; and that database close joins the workers within its timeout.
- [x] 6.2 Add the test loader that builds an `InMemoryGraph` from `benchmark-small-db` through the stage-07 and stage-09 scans, and the fragment extractor with its golden fragment list (design D15). Verify that every fragment of the 30 optimized plans executes with 1 and 4 workers, and that its multiset equals `LogicalPlanInterpreter` on the loaded graph.
- [x] 6.3 Add the native-oracle test over `pipeline-fixture-manifest.json`. Verify that each fixed query maps without a deferred operator and that its result multiset equals the captured native result with 1 and 4 workers.
- [x] 6.4 Run one focused, bounded JMH smoke case (scan → extend → result on `benchmark-small-db`) with the GC profiler. Record time and allocation per operation, with the exact scope, in design.md implementation notes, without presenting it as a benchmark conclusion.

## 7. Documentation and gates

- [x] 7.1 Update the placeholder audit rows for the deferred processor operators, `docs/architecture-map.md`, `AGENTS.md`'s current-state paragraph, and the regenerated `support-matrix.json` and `build-manifest.json`. Verify that `ProposalPlaceholderAuditTest`, `ArchitectureMapTest`, and `SupportMatrixTest` pass.
- [x] 7.2 Run the gates: `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, and `git diff --check`. Verify that all pass. Report that no full JMH suite, large fuzz budget, or AWS benchmark was run.

## Workflow follow-up

- Archive the change once review is satisfied, syncing the `processor/pipeline-runtime` spec.
- Deliver the implementation, fixtures with manifests, archived documents, and regenerated matrices in one atomic commit from the host, and verify that the committed tree builds on its own.
