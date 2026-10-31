# Tasks

Prerequisite: change 43 (`43-add-hash-aggregate`) is implemented and archived.

## 1. Native captures

- [x] 1.1 Fetch the released `liblbug-linux-x86_64.tar.gz` at `v0.21.1` and verify its version. Check in the fixture catalog and data which `Person` properties exist and which hold nulls. Then add the `distinct-*` queries of design D5, with each capped entry naming its uncapped entry, to `tools/generate-pipeline-fixtures.py`, and regenerate the pipeline manifest. Verify that `python3 tools/generate-pipeline-fixtures.py --check` passes and that `timeout 600s ./gradlew checkPipelineFixtures --no-daemon` passes offline.

## 2. Mapping and contract

- [x] 2.1 Split `PhysicalMapper.aggregate` into the shared hash-aggregate construction and the aggregate-specific part. Add `distinct(...)`, which maps `LogicalOperator.Distinct` to `HashAggregate` with no aggregates plus `HashAggregateScan`, and checks `QUERY` keys as a planner invariant (design D1). Verify with processor unit tests over hand-built result sets for the spec's "Duplicates and null as a value", "Multi-column keys of every key type", "Multiplicity ignored", and a repeated key (`RETURN DISTINCT p.ID AS a, p.ID AS b`). Also verify that the change 43 aggregate tests pass unchanged: `timeout 600s ./gradlew :processor:test --tests '*Aggregate*' --no-daemon`.
- [x] 2.2 Compute the cap with native's rule, make it immutable `HashAggregate` configuration, and append ` distinctLimit=<cap>` to `describe()` when it is set (design D2). Verify with `PhysicalMappingTest` cases for "Distinct pipelines", "Capped distinct explanation" (cap 3 for `SKIP 1 LIMIT 2`), "Limit 0 records no cap", a limit without a skip, and an aggregate with no cap.
- [x] 2.3 Turn `ProcessorContracts.DISTINCT` into an `IMPLEMENTED` entry with a scoped `supportedScope` and `IMMUTABLE_PLAN`, `EXECUTION_GLOBAL`, and `WORKER_LOCAL` ownership. Delete `Distinct.reject` and the `rejectDeferred` branch, and rewrite `Distinct`'s Javadoc and the `architecture-map.md` row without the withdrawn-stage reference (design D1). Update `PhysicalMappingTest`: the deferred-operator map and the modified "Aggregate plan rejected", which now uses an order-by over an aggregate and expects the order-by diagnostic. Also update `ProposalPlaceholderAuditTest`. Regenerate `benchmark-operator-variants.txt` with `-Dladybug4j.updateGoldens=true` and check that only the `DISTINCT` line changes. Verify that `timeout 600s ./gradlew :main:test --tests '*PhysicalMapping*' --tests '*PlaceholderAudit*' --no-daemon` passes.

## 3. Early stop

- [x] 3.1 Add `WorkerPartitions.entriesSinceReset()`, the per-batch cap check in `HashAggregate.LocalState.execute`, and `QueryProfile.Metric.AGGREGATE_LIMIT_STOPS` (design D2, D4). Verify with processor unit tests for:
  - "Capped result is a valid limit", with 1 and 4 workers;
  - "Early stop reads less input": cap 1, one worker, many morsels, one stop, fewer input rows;
  - "Fewer distinct values than the cap";
  - a reset forced before the count reaches the cap (`aggregateDirectorySlots = 16`, cap 12), showing no early stop and a correct result.
- [x] 3.2 Verify the ordinary end path of design D3 with tests for "Early stop releases its resources":
  - after an early stop over a scan and over a CSR extend whose morsel is unfinished, page pins, leases, owners, and governor bytes return to their baselines, and the query scope reports no leak;
  - the morsel events of the stopped worker's last morsel are committed: add
    `MorselTracker.workerFinished()` and call it at the normal end of a worker in `Task` and
    `StreamingTask` (design D3), and check it in `JfrEventsTest` for a capped distinct and for a
    streaming `LIMIT`;
  - a cancellation while one worker has stopped and another still pulls fails with the cancellation diagnostic and leaks nothing.

  Verify that `timeout 600s ./gradlew :processor:test --tests '*Aggregate*' --tests '*Distinct*' --no-daemon` passes.

## 4. Semantics across workers, memory, and allocation

- [x] 4.1 Add the sweep test "Distinct worker and partition sweep": a string and an internal-ID key, 1 and 4 workers, 1 and 16 partitions, and `aggregateDirectorySlots = 16`, with equal result multisets. Add "Distinct counters match work". Verify that both pass.
- [x] 4.2 Add distinct memory tests:
  - a distinct under a governor limit smaller than its partitions fails with `LBJ-processor-memory-limit`, with bytes, owners, and leases back at their baselines;
  - cancellation mid-sink and mid-scan.

  Verify that the tests pass and that the query scope reports no leak.
- [x] 4.3 Add the `ThreadMXBean` allocation-budget test of design D7 to `AggregateAllocationTest`: flat string and internal-ID keys at one tuple per batch, and an unflat key batch, both with a cap set. Verify that it stays within the documented shell constant.

## 5. End to end and clients

- [x] 5.1 In `NativeOracleTest`, add the `distinct-*` entry-list assertion and the comparison rules of design D5: multiset equality for uncapped entries; for capped entries, the row count, distinct rows, and inclusion in the uncapped entry. Add "LDBC distinct shapes run" for q05, q07, q08, and q10. Flip any remaining distinct-placeholder assertions in `ReadOnlyApiTest` and `ClientSessionTest`. Verify "Distinct oracle equality", "Capped distinct oracle", "Distinct executes", and "LDBC distinct shapes run" with 1 and 4 workers: `timeout 600s ./gradlew :main:test --no-daemon`.
- [x] 5.2 Remove `LBJ-processor-distinct` from the unsupported-feature map in `python/src/ladybug4j/errors.py`. Verify with `timeout 600s ./gradlew pythonTest --no-daemon`, including the test that checks the map against the placeholder diagnostics.

## 6. Support metadata and gates

- [x] 6.1 Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix` and `make build-manifest` (pass `JDK_HOME` in the container). Check that `Distinct` is `IMPLEMENTED` with its scope and that `Aggregate`'s scope is unchanged. Verify that the support-matrix and registry tests pass and that `contract.sha256` is unchanged.
- [x] 6.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Run known flaky tests alone before blaming the change.

## Workflow follow-up

- The maintainer commits from the host. Confirm with `git status --porcelain` that nothing of the change is left untracked, and that the committed tree builds on its own.
- Archive the change, syncing `processor/hash-aggregate` and `processor/pipeline-runtime`.
