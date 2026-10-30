# Tasks

## 1. Baseline measurement

- [x] 1.1 Before any code change, run `timeout 900s ./gradlew jmh -Ppreset=smoke -Pinclude='HashJoinBenchmark' --no-daemon` on the unmodified tree (GC profiler on), and copy time/op and B/op for every `(variant, sip)` cell, with the JDK, CPU, and preset, into a "Before" section of `measurements.md` in this change directory; verify the file exists and names the exact scope as a smoke run

## 2. One key hash and one key equality (`function.hash`)

- [x] 2.1 Add `KeyHash` with one scalar method per native overload (design D1). Make `VectorHashFunctions` call it, and add `INT8`, `INT16`, `UINT8`–`UINT64`, `FLOAT`, and `DOUBLE` to `computeHash`/`combineHash` as scalar loops. Verify with `function` tests: the existing native hash records still pass; hand-checked values derived from `hash_functions.h` cover each new type, including sign versus zero extension, `±0.0`, and NaN bits; and a scalar-versus-kernel test runs every type over `ALL`, `INDEXED`, and `BITMASK` selections with and without nulls.
- [x] 2.2 Add `KeyEquality` with one scalar method per type (floating-point `==`, strings through `StringKernels.equals`, internal IDs by both fields), and extend `VectorKeyEquality` to the same types through it. Verify with a seeded test that compares `VectorKeyEquality` with scalar `=` from `ScalarFunctions` on valid pairs of every type (REF-02), plus the floating-point scenario (`-0.0 = 0.0`, NaN unequal).
- [x] 2.3 Extend the `VectorHashFunctions` allocation test (or add one) so each new type's kernel shows no per-row allocation in steady state; verify `timeout 600s ./gradlew :function:test --no-daemon` passes

## 3. Hash-table core (`processor`)

- [x] 3.1 Add packed-Boolean column support to `RowBuffer` for hash-table use, with string byte stores sized from chunk capacity (design D6, D7, Risks). Verify with `RowBuffer` unit tests: append and `copyRows` round-trip Booleans with nulls across byte boundaries and at an unaligned start, and result-collector Booleans stay one byte per row (existing export tests unchanged).
- [x] 3.2 Add `joinPartitionBits` (`[0, 8]`, default 4) to `ExecutionOptions` and widen `joinChunkShift` to `[8, 46]`, with validation messages; verify with `ExecutionOptions` tests at both bounds and one past each
- [x] 3.3 Implement `HashTable` construction (key physical types, payload and list layouts, `stateBytes`, `NullKeys`, `uniqueKeys`, row limit). An unsupported key type fails with `LBJ-processor-hash-table` before any allocation. Verify with a unit test that the governor and scope are unchanged after the rejection.
- [x] 3.4 Implement `WorkerPartitions`: lazy per-partition chunk lists, chunks growing from 256 rows to `min(2^shift, 2^20)`, the entry region (hash, next, list refs, zeroed state), per-batch append of precomputed hashes with `NullKeys.SKIP`/`EQUAL`, per-partition list-group copies counted as `RESULT`, and the direct-variant facts (design D3, D4, D6, D8). Verify with unit tests: equal keys from several workers land in one partition, empty partitions hold zero bytes, and a list group is copied once for a flat key and once per receiving partition for an unflat key.
- [x] 3.5 Implement finalize: per-partition merge without copying, the row-reference and row-limit checks before any directory allocation, per-partition chained directories with the tag filter and the per-partition unique-key check, the global direct variant with `long` entries, and the `first`/`next` handle lookup with `-1` for no match (design D5). Verify with unit tests for:
  - multi-column mixed-type keys and every single key type;
  - duplicates and collisions under a forced constant hash, and absent keys;
  - `NullKeys.SKIP` and `NullKeys.EQUAL`;
  - one partition versus 16 partitions, and a forced-skew build;
  - four workers versus one worker;
  - no copied bytes at merge;
  - shift 31 (references above `2^31` resolve) and shift 46 (`JOIN_ROW_LIMIT`, with bytes, owners, and leases back at baseline);
  - state bytes surviving the merge, unwritten state reading zero.
- [x] 3.6 Implement `releasePartition` and `close` (design D10). Verify with unit tests: releasing one partition lowers governor bytes by its size while lookups into other partitions still work; close after a partial release releases each owner once; and a failure injected while one of several workers appends leaves no leak report and native bytes at baseline.
- [x] 3.7 Add tests for the Arrow layout, memory, and object count. Wrap a partition's key, payload, and hash buffers as Arrow vectors without copying and compare them with the appended values. Verify a governor limit below the build state fails with `LBJ-processor-memory-limit` and returns to baseline. Verify live heap objects for 1 000 and 100 000 entries differ only by the chunk-count term.
- [x] 3.8 Add `ThreadMXBean` allocation-budget tests for steady-state append and lookup batches with `INT64`, `STRING`, and `INTERNAL_ID` keys, asserting the documented shell constant and governor allocations only at chunk boundaries. Verify `timeout 600s ./gradlew :processor:test --tests '*HashTable*' --no-daemon` passes.

## 4. Hash join on the core

- [x] 4.1 Switch `HashJoinBuild` to `HashTable` with `NullKeys.SKIP`, hashing flat keys through `KeyHash` and unflat keys through `VectorHashFunctions` (design D2, D9); delete `JoinHashTable`, `MAX_ROWS`, and `idHash`/`combine`. Port `JoinHashTableTest` to the core, and replace its self-referential hash expectation with `KeyHash` values pinned by section 2. Verify the ported tests pass.
- [x] 4.2 Switch `HashJoinProbe` to `long` entry handles, with the unflat path through `VectorKeyEquality` and the flat path through `KeyEquality`, and keep `JOIN_TABLE_BYTES` (summed over partitions), the variant name, and the match and flatten counters. Verify that `HashJoinTest`, `SemiMaskerTest`, `HashJoinPipelineTest`, and `MaskConsumerTest` pass unchanged, including `everyFlatAndUnflatBuildKeyArrangementHashesLikeTheProbe`, except the two native-allocation assertions that relied on one preallocated full-size chunk (`HashJoinTest.theBuildSinkStaysWithinTheShellBudgetPerBatch`, `MaskConsumerTest.bothMaskConsumersStayWithinTheShellBudgetPerBatch`); task 4.4 restates them for geometric chunks (design D4).
- [x] 4.3 Add join tests for the delta scenarios:
  - the same join with `joinPartitionBits` 0 and 4 and with one and four workers gives equal multisets;
  - a dense two-key build names the chained variant;
  - the direct/chained variant agreement and the dense-duplicate case still hold;
  - the row limit (test row limit, plus shift 46) fails with the row-limit diagnostic at baseline bytes;
  - a shift-31 build matches its probe tuples.
  Verify all pass.
- [x] 4.4 Add a `ThreadMXBean` build allocation-budget test (flat key, unflat key, list groups) and re-run the existing probe allocation test against both variants. Restate the two build-side native-allocation assertions of `HashJoinTest` and `MaskConsumerTest` as "native allocations only at chunk boundaries": with one partition, the extra owners of a larger build equal the owners per chunk times the extra chunks its row count opens. Verify both stay within their documented constants.
- [x] 4.5 Run `timeout 600s ./gradlew :processor:test :main:test --no-daemon`, and verify they pass, including the LDBC hash-join fragment equivalence and the native pipeline fixture tests.

## 5. Contracts, support metadata, and measurement

- [x] 5.1 Update `ProcessorContracts.HASH_JOIN` scope text, add the `HASH_TABLE` entry, and update the `ExecutionOptions` support text (design D11). Regenerate `support-matrix.json` and `build-manifest.json` with the documented Gradle tasks. Verify that `ProcessorContractsTest`, `SupportRegistryTest`, and `main.SupportMatrixTest` pass, and that `contract.sha256` is unchanged.
- [x] 5.2 Re-run the task 1.1 JMH smoke command and add an "After" section to `measurements.md`, with the same cells and a before/after comparison. Investigate and explain any time or B/op regression beyond run-to-run noise, and record the decision on the `int` direct flavor (design Risks). Verify the file holds both sections and the decision.

## 6. Integration gates

- [x] 6.1 Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`, verify that both pass, and run `git diff --check`. For a known-flaky test (see project memory), rerun it alone and compare with baseline before blaming the change.
- [x] 6.2 Confirm with `git status --porcelain` that every implementation, test, spec, measurement, and regenerated manifest file of this change is present for the maintainer's commit, and that no file under `ladybug/` or `docs/` changed.

## Workflow follow-up

- The maintainer commits from the host; the container cannot commit.
- Archive the change after review, syncing `processor/hash-table` (new) and `processor/id-hash-join` into `openspec/specs/`.
