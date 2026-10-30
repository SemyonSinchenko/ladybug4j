# Tasks

Prerequisite: change 42.1 (`INT128` result type) is implemented and archived.

## 1. Native captures

- [ ] 1.1 Fetch the released `liblbug-linux-x86_64.tar.gz` at `v0.21.1`, verify its version, and check the `Person`/`knows` property names in the fixture catalog. Then add the `agg-*` queries of design D11 to `tools/generate-pipeline-fixtures.py` and regenerate the pipeline manifest. Verify that `python3 tools/generate-pipeline-fixtures.py --check` passes and that `timeout 600s ./gradlew checkPipelineFixtures --no-daemon` passes offline.
- [ ] 1.2 Add the aggregate edge-value section of design D11, captured with `UNWIND` literal lists, with the asset URL and SHA-256 in the manifest. It covers AVG with `|sum| ≥ 2^64`, the double-rounding cases, SUM across the `INT64` range, and the overflow message. Verify that the generator's offline check covers the section.

## 2. Functions and binding

- [ ] 2.1 Register SUM, AVG, MIN, and MAX in `FunctionRegistry` for every native input type, with and without `DISTINCT`, implemented only for the proposal's types (design D7). Make `AggregateFunctionExpression.nullable()` follow the overload. Verify with binder tests for the spec's "Result types and nullability", "No native overload", and "Native overload over a type that is not QUERY" scenarios, and that the existing aggregate binding tests still pass.
- [ ] 2.2 Add `AggregateKind`, the state-column layouts, and the `updateEach`/`updateAll`/`combine` kernels for every kind and argument type, with checked 128-bit SUM and `AggregateOverflowException` (design D2, D9). Verify with `function` unit tests covering:
  - nulls and multiplicity;
  - `BOOL`, `INT64`, `DATE`, and `STRING` MIN/MAX ordering, including inline and out-of-line `Utf8View` strings and `é` versus ASCII;
  - SUM beyond `INT64` and the forced overflow;
  - a `ThreadMXBean` test showing no per-row allocation.
- [ ] 2.3 Implement `X87` and AVG finalize (design D8). Verify with hand-checked step tests (64-bit rounding of multiply, add, and divide, nearest-even ties, and both `CastInt128ToFloating` branches) and with a test that every native-captured AVG edge value from task 1.2 matches bit for bit.

## 3. Hash-table insert-or-find

- [ ] 3.1 Rename `joinPartitionBits` to `hashPartitionBits`, and add `aggregateDirectorySlots` (`[16, 2^22]`, default `2^16`) to `ExecutionOptions`, with validation (design D3). Verify the `ExecutionOptions` tests at both bounds and one past each, and that the join tests pass unchanged.
- [ ] 3.2 Implement `WorkerPartitions.findOrAppend` with the fixed worker directory, plus the reset-and-seal rule with continued chunk growth (design D3). Verify with `processor` unit tests:
  - each supported key type and a multi-column mixed key;
  - null equals null;
  - a forced constant hash;
  - forced resets producing runs whose entries are immutable after sealing;
  - directory bytes constant for ten times more groups than the capacity.
- [ ] 3.3 Implement `HashTable.finalizeRuns()` and per-partition run listing. Verify with unit tests: the runs list worker-then-seal order, no directory is built, and `releasePartition` after `finalizeRuns` releases the runs' bytes.

## 4. Operators

- [ ] 4.1 Implement the `HashAggregate` sink: the four factorization shapes of design D6, per-batch multiplicity, and distinct tables with group-hash partition bits (design D4). Verify with sink unit tests over hand-built result sets, comparing each shape with the explicitly flattened input. The tests also assert that no copied or flattened rows are recorded.
- [ ] 4.2 Implement `HashAggregateScan`'s per-partition merge, distinct merge, emission, and release (design D5). Verify with unit tests for:
  - "Null group", "Multi-column internal-ID and string keys", "Every function grouped and ungrouped", "DISTINCT forms", and "All-null group";
  - "Partition released after emission", checking governor bytes after each partition.
- [ ] 4.3 Implement `SimpleAggregate` and `SimpleAggregateScan` (design D5). Verify with unit tests for the ungrouped functions, ungrouped `COUNT(DISTINCT)`, and "Ungrouped empty input" (one row `0, 0, null, null`).
- [ ] 4.4 Map `LogicalOperator.Aggregate` in `PhysicalMapper` to the native operator pairs, and replace the `AGGREGATE` placeholder with the implemented contract entry (design D1). Verify with `PhysicalMappingTest` for "Grouped aggregate pipelines", "Ungrouped aggregate pipelines", and the modified "Aggregate plan rejected", and with the updated `benchmark-operator-variants.txt` golden.
- [ ] 4.5 Add the aggregate profile counters. Verify "Counters match work" and that the counters are equal with one and with four workers.

## 5. Semantics across workers, memory, and allocation

- [ ] 5.1 Add the sweep tests: 1 and 4 workers × 1 and 16 partitions, plus forced directory resets (`aggregateDirectorySlots = 16`), with equal result multisets. Verify that `timeout 600s ./gradlew :processor:test --tests '*Aggregate*' --no-daemon` passes.
- [ ] 5.2 Add the memory tests: "Memory limit" (`LBJ-processor-memory-limit`, with bytes, owners, and leases back at baseline), "Sum overflow" cleanup, failure injected in one of several workers, cancellation mid-sink and mid-scan, and "Heap independent of group count". Verify that they pass and that the query scope reports no leak.
- [ ] 5.3 Add the `ThreadMXBean` allocation-budget tests for the sink and the scan (design D12), and the "State columns read as Arrow" test that wraps a partition's key, hash, and state columns, including `Utf8View`, as Arrow vectors without copying. Verify both stay within the documented shell constant.

## 6. End to end and clients

- [ ] 6.1 Flip the placeholder assertions to execution in `ReadOnlyApiTest`, `PhysicalMappingTest`, `ClientSessionTest`, `ProposalPlaceholderAuditTest`, and `NativeOracleTest`, which keeps q30's intersect failure. Add `INT128` and `DOUBLE` rendering to `NativeOracleTest`. Verify "Aggregate oracle equality" with 1 and 4 workers, and "LDBC aggregate shapes run", with `timeout 600s ./gradlew :main:test --no-daemon`.
- [ ] 6.2 Update the Python tests that assert the aggregate placeholder (`test_bridge_errors.py`, `test_errors.py`, `test_tui_app.py`) to use a construct that is still unsupported, such as `ORDER BY`. Also update `errors.py` if it lists the aggregate diagnostic. Add one pytest that `COUNT(*)` and `SUM` import through Arrow with `int64` and `decimal128(38, 0)` types. Verify with `timeout 600s ./gradlew pythonTest --no-daemon`.

## 7. Support metadata, measurement, and gates

- [ ] 7.1 Update the contract scope text for `Aggregate`, the function registry, the new kernels entry, and the hash-table insert-or-find path, plus the `architecture-map.md` row. Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix` and `make build-manifest`. Verify the support-matrix and registry tests pass and `contract.sha256` is unchanged.
- [ ] 7.2 Add `main` `AggregateBenchmark` and run `timeout 900s ./gradlew jmh -Ppreset=smoke -Pinclude='AggregateBenchmark' --no-daemon` (design D12). Record time/op, B/op, machine, and scope in a "Measurements" section of this `design.md`, labelled as a smoke run.
- [ ] 7.3 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Check known flaky tests alone before blaming the change.

## Workflow follow-up

- The maintainer commits from the host. Confirm with `git status --porcelain` that nothing of the change is left untracked.
- Archive the change, syncing `processor/hash-aggregate` (new), `processor/pipeline-runtime`, and `binder/query-binding`.
