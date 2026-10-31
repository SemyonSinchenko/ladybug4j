# Tasks

Prerequisite: change 44 (`44-add-distinct`) is implemented and archived.

## 1. Native captures and the reference interpreter

- [x] 1.1 Use the released `liblbug-linux-x86_64.tar.gz` at `v0.21.1` and verify its reported version. Extend `tools/generate-pipeline-fixtures.py` with the ordered-entry fields of design D10 (`ordered`, `full`). Exempt ordered entries from `canonical()`, and make `coverage()` check that native rows are ordered by the declared keys and that every `full` link resolves. Add the `order-*` queries of D10 and regenerate the pipeline manifest. Verify that `python3 tools/generate-pipeline-fixtures.py --check` passes and that `timeout 600s ./gradlew checkPipelineFixtures --no-daemon` passes offline.
- [x] 1.2 Fix `LogicalPlanInterpreter.order` so that a descending key puts nulls first (design D9). Add interpreter unit tests for the `planner/logical-query` scenarios "Interpreter null placement" and "Interpreter ties are stable". Find and correct any test or golden that relied on the old placement. Verify with `timeout 600s ./gradlew :main:test --tests '*Interpreter*' --tests '*NaiveMatcher*' --tests '*Planner*' --no-daemon`.

## 2. Run storage and key encoding

- [x] 2.1 Add the run builder of design D2:
  - payload columns in the `RowBuffer` hash-table layout;
  - factorized `large_list`-shaped column groups for unflat payload groups;
  - the int64 weight column and the key-record column;
  - all leased from `EXECUTION` through `ScratchBuffers`, with geometric growth and a sealed, immutable run.

  Verify with processor unit tests over hand-built result sets for one flat group, one unflat group, and several groups with an unflat payload group. Include multiplicity 0 and 3 and an empty unflat selection. Add "Run columns read as Arrow", wrapping the sealed columns as Arrow vectors without copying.
- [x] 2.2 Add the per-batch key-encoding kernels of design D3 for `BOOL`, `INT64`, `DATE`, and `STRING`: null bytes, descending inversion, and the string length byte. Verify with unit tests that unsigned comparison of encoded records gives the spec's "Mixed directions", "Every key type", "Null equal for a later key", and the nulls-last/nulls-first orders. Also cover `INT64` and `DATE` minimum and maximum, `""` versus `"\0"`, `"a"` versus `"a\0"`, and strings of 12 and 13 bytes with equal prefixes.

## 3. Sorting, merging, and the full-sort operators

- [x] 3.1 Implement the per-run sort of design D4:
  - LSD radix sort with constant-byte skipping and a leased scratch column;
  - insertion sort for runs of at most 64 rows;
  - the long-string tie-range pass with an allocation-free full comparator.

  Verify with unit tests for "String byte order" (including the two 20-byte strings sharing 15 bytes), many long strings sharing one prefix, a stable order of ties, and a randomized seeded comparison against a reference comparator over 10 000 rows of mixed keys and nulls.
- [x] 3.2 Add `OrderBySink` and `OrderByScan` for the full sort:
  - the worker sorts its run in `combine()`, and finalize publishes the runs by worker index;
  - the scan has a loser-tree merge with ties to the lower worker index, releases each run when exhausted, and has `maxParallelism` 1;
  - the window and batch emission of design D6, covering flat batches, one batch per factorized row, weights as multiplicity, and cut rows split as described.

  Verify with processor unit tests for "Skip and limit combinations", "Window inside an unflat group" (hand-built, plus one cut through two unflat groups), "Multiplicity in the window", "Unflat payload not flattened", and "Single-worker order is stable across runs".
- [x] 3.3 Map `LogicalOperator.OrderBy` without a limit to `ORDER_BY` and `ORDER_BY_SCAN`, and the `k` overflow case to the full sort with the scan's window. Add the mapper invariant checks and native `describe()` text of design D1. Verify with `PhysicalMappingTest` cases for "Full-sort pipelines", "Skip without limit", and "Overflowing window". Also check the explanation text against native's `OrderByPrintInfo` format.

## 4. Top-k

- [x] 4.1 Add the top-k mode of design D5:
  - threshold reduction and compaction;
  - the boundary record with full strings;
  - the boundary filter in the encoding kernel;
  - reduction to `k` in `combine()`;
  - limit 0 ending through change 44's ordinary end path.

  Add `PhysicalOperatorType.TOP_K_SCAN(53)` and map an order-by with a limit to `TOP_K` and `TOP_K_SCAN`, with `Skip:`/`Limit:` in `describe()`. Verify with tests for "Top-k explanation", "Limit cuts through a tie", "Top-k equals sort plus window" (seeded inputs with ties and nulls, including a null boundary key above the threshold), "Limit 0 keeps nothing", and "Large input, small k".
- [x] 4.2 Verify the limit-0 early end with tests: page pins, leases, owners, and governor bytes return to their baselines, the query scope reports no leak, and `JfrEventsTest` sees the last morsel's events committed.

## 5. Contract, profile, memory, and allocation

- [x] 5.1 Turn `ProcessorContracts.ORDER_BY` into an `IMPLEMENTED` entry with a scoped `supportedScope` and `IMMUTABLE_PLAN`, `EXECUTION_GLOBAL`, and `WORKER_LOCAL` ownership. Delete `OrderBy.reject` and the `rejectDeferred` branch. Rewrite `OrderBy`'s Javadoc and the `architecture-map.md` row without the stage-22 reference (design D1). Update the tests listed in design D11:
  - `PhysicalMappingTest`: the deferred map, and "Aggregate plan rejected" over an intersect;
  - `ProposalPlaceholderAuditTest`;
  - `BenchmarkFragmentEquivalenceTest.DEFERRED`;
  - `ClientSessionTest`'s unsupported example.

  Regenerate `benchmark-operator-variants.txt` with `-Dladybug4j.updateGoldens=true` and check that only the `ORDER_BY(TOP_K)` line changes. Verify that `timeout 600s ./gradlew :main:test --tests '*PhysicalMapping*' --tests '*PlaceholderAudit*' --tests '*FragmentEquivalence*' --tests '*ClientSession*' --no-daemon` passes.
- [x] 5.2 Add the `QueryProfile.Metric` entries of design D8 and record them in the sink and scan. Verify "Counters match work" and "Top-k counters" in processor tests.
- [x] 5.3 Add order-by memory and cancellation tests:
  - "Memory limit" for a full sort and for a top-k whose threshold state exceeds the limit, each failing with `LBJ-processor-memory-limit` with bytes, owners, and leases at their baselines;
  - "Heap independent of row count";
  - "Cancellation mid-sort", during append, during the radix sort of a large run, and during the scan merge.

  Verify that the tests pass and that the query scope reports no leak.
- [x] 5.4 Add the "Worker sweep" test (full sort and top-k, string and integer keys with ties, 1 and 4 workers), checked with a tie-aware order comparator. Verify that it passes.
- [x] 5.5 Add the `ThreadMXBean` allocation-budget test of design D12, covering the sink with every key type and an unflat payload group, the sort, the top-k boundary filter, and the scan. Verify that each stays within its documented shell constant and that governor allocations happen only at chunk and scratch growth.

## 6. End to end, clients, and evidence

- [x] 6.1 In `NativeOracleTest`, add the `order-*` entry-list assertion and the four tie-contract comparison rules of design D10. Add "LDBC ordered shapes run" for q11, q17, and q19, and "Ordered plans execute". Verify "Ordered oracle under the tie contract", "Window cut through a tie", "LDBC ordered shapes run", "Nulls last ascending", and "Nulls first descending" with 1 and 4 workers: `timeout 600s ./gradlew :main:test --no-daemon`.
- [x] 6.2 Add "Order kept across batches and workers": an ordered query over a result of several batches with four workers, read through the Arrow C stream, with the order checked on the concatenated batches. Verify that it passes in `main` and through the Python bridge test suite.
- [x] 6.3 Remove `LBJ-processor-order-by` from the unsupported-feature map in `python/src/ladybug4j/errors.py`. Switch the unsupported examples in `test_bridge_errors.py`, `test_cli_run.py`, and `test_tui_app.py` to the intersect triangle with `LBJ-processor-intersect`. Verify with `timeout 600s ./gradlew pythonTest --no-daemon`, including the test that checks the map against the placeholder diagnostics.
- [x] 6.4 Run the smoke JMH case of design D12 (`smoke` preset, GC profiler): a full sort of 1 M `INT64` rows and a top-10 over the same input. Keep the numbers in `.agents-memory/` and report them with their exact scope. Verify that the run completes within the smoke budget and allocates no per-row objects.

## 7. Support metadata and gates

- [x] 7.1 Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix` and `make build-manifest` (pass `JDK_HOME` in the container). Check that `OrderBy` is `IMPLEMENTED` with its scope. Verify that the support-matrix and registry tests pass and that `contract.sha256` is unchanged.
- [x] 7.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Run known flaky tests alone before blaming the change.

## Workflow follow-up

- The maintainer commits from the host. Confirm with `git status --porcelain` that nothing of the change is left untracked, and that the committed tree builds on its own.
- Archive the change: create `processor/order-by` and sync `processor/pipeline-runtime` and `planner/logical-query`.
