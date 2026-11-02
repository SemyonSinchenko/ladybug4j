# Tasks

The design's open point fixes the order: step 1 (scratch sized to need) is built and measured
first; the statement pool (group 4) is built only if the gate in group 3 says it is still needed.

## 1. Scratch sized to need (step 1)

- [x] 1.1 Make the heap scratch of `RelTableScanState` lazy: `boundPositions`, `boundOffsets`, `servedParents`, `prefixOffsets`, `rowScratch`, `parentStart`, and `parentLength` start empty (or at a small documented initial size) and grow geometrically, capped at `Limits.DEFAULT_VECTOR_CAPACITY` (`+ 1` for `prefixOffsets`), to the largest bound batch or child count served. Growth happens once per batch at the batch boundary, before the inner loops, never per parent or per child, and keeps the existing bounds checks. Verify that `CsrScanDifferentialTest`, `CsrNegativeTest`, `CsrSyntheticExpansionTest`, `CsrFailureDisciplineTest`, `MidScaleCsrTest`, and `ScanAllocationBudgetTest` pass unchanged, including the exact-capacity, tail, and batch-spanning list cases.
- [x] 1.2 Apply the same rule to node-scan scratch: `NodeGroupScanState.positionScratch` and any other full-capacity heap array created per node scan state. Verify that `NodeScanFixtureDifferentialTest`, `MidScaleNodeScanTest`, `ScanCopyAccountingTest`, and `ScanAllocationBudgetTest` pass unchanged.
- [x] 1.3 Add the "Scratch follows the rows served" scenario test in `storage`: a relationship scan over bound batches of at most a few parents with short lists, then one full batch. Before the full batch, every scratch array has length at most the largest batch served (after rounding up to the growth step); after it, the arrays reach capacity once and do not grow again. Read the lengths through a package-private accessor used only by tests. Verify that the test passes.
- [x] 1.4 Do the same for the processor operator local states that the change 104 profiles name, where the heap arrays have batch capacity rather than data size: `HashJoinBuild$LocalState`, `HashJoinProbe`, `AggregateWorker`, `HashTable$WorkerPartitions` (heap directories only; native buffers belong to change 104.3), `OrderBySink`, and `ResultCollector`. Leave data-sized state (hash tables, aggregate entries, sort buffers) sized per execution under the memory manager. Verify that `AggregateAllocationTest`, `OrderByAllocationTest`, `ResultSetPoolAllocationBudgetTest`, and the hash join, aggregate, and order-by unit tests pass unchanged, and that steady-state per-batch budgets still hold.
- [x] 1.5 Run `timeout 900s ./gradlew :storage:test :processor:test --no-daemon`. Verify that it is green; rerun known-flaky tests alone before attributing a failure to this change.

## 2. Per-execution allocation budget

- [x] 2.1 Add a per-execution allocation-budget test in `main` for the "Short query allocation" scenario: prepare a two-hop query that returns a few rows over a committed fixture, warm it up, then measure per-thread allocated bytes (`ThreadMXBean`) over many executions on one worker, and assert the heap per execution stays within a documented per-operator constant times the plan's operator count. Define the constant as a named `static final` next to the code it bounds (as `RelTableScanState.COLUMN_OPEN_BUDGET_BYTES` does), with Javadoc saying it is a test allowance, not a runtime limit. Set it from the step-1 measurement with a small margin. Verify that the test passes, and that it fails when 1.1 is reverted locally (scratch at full capacity).

## 3. Measurement and decision gate

- [x] 3.1 Local attribution with the change 27 harness: `make jmh-smoke INCLUDE='LdbcExecutionBenchmark' JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` with the GC profiler, plus `JFR=true` for q03 and q08. Verify that `RelTableScanState.<init>` is no longer a top allocation site, and record heap per execution and the remaining worker and operator state creation share. Keep raw profiles in `.agents-memory/104-2/` only; put the numbers with their exact local scope in design.md "Session report".
- [x] 3.2 Decision gate (design, "Open points for planning"): stop and report the 3.1 numbers to the maintainer, together with the unresolved points that group 4 depends on (listed below), and a recommendation on whether the statement pool is still worth building. Verify that the maintainer's decision, with its date, is recorded in design.md as a decision.
  - If the pool is dropped: replace the MODIFIED "Worker-local and shared state" delta with no change to that requirement, drop its two scenarios, update proposal.md "What Changes" and "Capabilities" to match, and skip group 4.
  - If the pool is kept: record in design.md how the open points below are resolved before starting group 4.
  - Open points: (a) `PreparedStatement` is documented as `IMMUTABLE_PLAN`, holding no execution state, executable from several connections at once, and has no `close()`; the proposal pools shells per statement and accounts them "to the connection". (b) The "Cleanup on every path" requirement of `processor/pipeline-runtime` requires governor and scope balances to return to their pre-execution baselines; pooled shells that keep `PagePins` or `DecodeScratch` native leases would break that, and native buffer pooling belongs to change 104.3. (c) proposal.md lists `storage/native-csr-scan` and `storage/native-node-scan` deltas that do not exist; the ADDED "Per-execution allocation of a prepared statement" requirement may cover them.

## 4. Statement shell pool (dropped at 3.2)

Dropped by the maintainer's decision of 2026-11-02 (design, "Decision: no statement shell pool");
the spec delta and proposal were updated to match, and no group 4 task applies.

## 5. Integration and gates

- [x] 5.1 AWS gate: ask the maintainer for an instance, then run a calibration and `LdbcExecutionBenchmark` with the `full` preset as in the design baseline. Compare with the baseline table under the change 104 5 % rule, and record results, labels, and heap per execution in design.md "Session report". Verify that q03 and q08 improve and that no query regresses beyond its own error; if one does, stop and report to the maintainer before archiving.
- [x] 5.2 Final gates: `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no support entry changed status. Verify that all are green and that `git status --porcelain` shows nothing belonging to the change left untracked.

## Workflow follow-up

- Archive the change (`/openspec-archive-change`) after the maintainer accepts the session report, syncing the `processor/pipeline-runtime` delta (the ADDED requirement only, after the 3.2 decision).
- The maintainer commits from the host. The committed tree alone must build and pass its tests.
