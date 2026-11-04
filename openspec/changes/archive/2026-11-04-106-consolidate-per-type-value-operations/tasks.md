# Tasks

Read `design.md` D1–D9 and the "Switch sites before and after" table first. This is a refactor:
moved loops keep their bodies, offsets, null handling and write order. Every group must leave the
whole build compiling and its listed tests green; when a group changes a signature, it updates every
caller in every module (main, tests, test fixtures, JMH) in that same group. Run commands from the
repository root under the stated timeouts. If an existing test fails and the cause is not a slip in
the move, stop and report it; do not edit the test's expectation.

## 1. Baseline

- [x] 1.1 Before changing code, run the smoke JMH cases of D9 with the GC profiler:
  `timeout 3600s make jmh-smoke INCLUDE='OrderByBenchmark|HashJoinBenchmark|AggregateBenchmark|VectorIdHashBenchmark'`
  (narrow the regex if this exceeds the timeout, and record what was run). Keep raw output in
  `.agents-memory/106/`. Verify: `design.md` has a `## Measurements (smoke)` section with time/op and
  alloc/op per case labelled "before", the machine, and the exact command. Task 7.2 fills "after".

## 2. Closed enums and kernel definitions (`function`)

- [x] 2.1 Create package `function.row` with `package-info.java`, `ValueForm` and `KeyType` (D1),
  including `ValueForm.of(VectorLayout)` (messages as in D1) and `KeyType.ofOrNull`/`of`.
  Exhaustive switches, no `default`. Verify: new `ValueFormTest` (every `VectorLayout` form and fixed
  width 1/2/4/8/16 maps; width 12 throws `unsupported fixed width 12`; `UNSUPPORTED` throws) and
  `KeyTypeTest` (each of the 13 admitted physical types maps to the documented form; each of the 11
  other `PhysicalTypeId` constants gives `null`; the two sets cover `PhysicalTypeId.values()`).
- [x] 2.2 Add `function.kernel.HashDefinitions` (D3) with the bodies of `KeyHash`, and
  `ComparisonDefinitions.equalsFloat`/`equalsDouble`. Add `function.kernel.OrderKeyDefinitions`
  (`normalizeInt64`, `normalizeInt32`, `normalizeBool`, bodies taken from `OrderKeys.encode`'s arms).
  Update the `bodies=` value in `KernelDescriptorsTest.kernelVersionsArePinned` and nothing else in
  that pin. Verify: `DefinitionsTest` gains cases: every `HashDefinitions` method equals the
  `KeyHash` method it replaces on the `KeyHashTest` pinned values (run this before 2.3 deletes
  `KeyHash`); `equalsFloat`/`equalsDouble` on `-0.0`/`0.0` (true) and NaN (false);
  `OrderKeyDefinitions` against hand-computed patterns. `timeout 600s ./gradlew :function:test
  :function:checkKernelBodies --no-daemon` passes, and the descriptor lines of the pin are unchanged.
- [x] 2.3 Delete `KeyHash` and `KeyEquality`. Move every caller (`VectorHashFunctions`,
  `VectorKeyEquality`, `HashJoinBuild`, `HashJoinProbe`, `AggregateWorker`, `HashTable`, tests such as
  `KeyHashTest` and `HashTableTest`, `VectorIdHashBenchmark`) to `HashDefinitions`,
  `ComparisonDefinitions` and `NativeFormat.HASH_NULL`. Rename `KeyHashTest` only if its name no longer
  fits; keep every pinned value. Update `FunctionContracts.KEY_HASH`/`KEY_EQUALITY` (contract names
  and scope texts, same IDs and statuses), the `VECTOR_HASH_FUNCTIONS`/`VECTOR_KEY_EQUALITY` scope
  texts, and the four rows of `docs/not-for-humans/architecture-map.md` (D3). Verify: `rg -n
  'KeyHash\b|KeyEquality\b' --type java` finds nothing except the `KEY_HASH`/`KEY_EQUALITY` constant
  names; `timeout 900s ./gradlew :function:test :processor:test --no-daemon` and `timeout 600s
  ./gradlew :main:test --tests '*ArchitectureMapTest*' --tests '*Support*' --no-daemon` pass.
- [x] 2.4 Switch `VectorHashFunctions` and `VectorKeyEquality` to `KeyType` (D4): `computeHash`,
  `combineHash`, `equalsAt` take `KeyType`; per-type loops call the definitions; `requireKeyLayout`
  becomes the `ValueForm` check; the 11-constant lists disappear. Leave the Vector API internal-ID
  path and `KernelCoverageTest`'s pin as they are. Add `function.row.KeyHashing.hashAt(KeyType,
  VectorView, int)`. Callers in `processor` convert with `KeyType.of` once at construction. Verify:
  `VectorHashFunctionsTest`, `VectorIdHashTest`, `VectorKeyEqualityTest` and `KeyHashTest` pass
  unchanged except for the parameter type; a new `KeyHashingTest` checks `hashAt` equals the vector
  kernel at the same position for every `KeyType`, with nulls, over all selection forms, and that a
  steady-state loop of `hashAt` allocates nothing (`AllocationBudget`).

## 3. Value-form owners and `RowBuffer` (`function.row`, `processor`)

- [x] 3.1 Before moving any loop, add the golden test that appends one row of every form and one
  null row to a hash-table chunk and asserts the exact validity/values/offsets/bytes (hash-table
  scenario "Stored row bytes are pinned"), and run it against the unchanged `RowBuffer`. Then add
  `FixedWidthValues`, `BooleanValues`, `Utf8Values`, `InternalIdValues` (D2) by moving
  the bodies of `RowBuffer.appendFixed`, the append arms, `copyRows` (range and gather),
  `copyStrings`, `gatherStrings`, `appendRows`, `copyValidity` and `getFixed`, plus the per-value
  loads and copies D2 lists. One switch per batch method, before its loop. Verify: a new
  `ValueOwnersTest` round-trips every form (null, empty string, boundary values, width 16) through
  store, load, range copy and gather over every selection form, including a sliced/unaligned output
  view and a tail that is not a multiple of 64.
- [x] 3.2 Replace `RowBuffer.Kind` by `ValueForm` (resolved once per column in the constructor) and
  make every per-form loop in `RowBuffer` delegate to the owners. Update `ResultBatch`, `SortRun`,
  `RunSort`, `OrderBySink`, `OrderByScan`, `FactorizedTableScan`, `ResultCollector`, the
  `ResultBatches` test fixture and the tests. Verify: `RowBufferBooleanTest`, `RowBufferWidthTest`
  (same message), `ResultBatchPublicationTest`, `ResultStreamTest`, `HashTableChunkAllocationTest`
  and `HashTableMemoryTest` pass unchanged, and the golden test of 3.1 still passes.
- [x] 3.3 Move `QueryPrimaryKeyLookup.copy` to the owners' single-value vector-to-vector copy.
  Verify: the existing primary-key lookup tests pass (`rg -l QueryPrimaryKeyLookup --type java
  '*/src/test/*'` lists them), and `timeout 900s ./gradlew :processor:test --no-daemon` passes.

## 4. Hash table equality and admission (`processor`)

- [x] 4.1 Admit keys with `KeyType.ofOrNull` (D7 table, row 1), keep the same rejection diagnostic,
  and store a `KeyType[]`. Replace the direct-variant `PhysicalTypeId` checks. Verify:
  `HashTableTest.anUnsupportedKeyTypeFailsBeforeAnyAllocation` passes unchanged and is extended to
  every non-key `PhysicalTypeId`, asserting the same set as `VectorHashFunctions`/`VectorKeyEquality`
  reject (hash-table scenario "Same rejection everywhere").
- [x] 4.2 Rewrite `storedKeyEquals`, `probeKeyEquals` and `keysEqual` over `KeyType` as D4 says:
  one switch each, arms of one owner load per side plus one `ComparisonDefinitions.equals*` call,
  one shared null-outcome helper. Verify: `HashTableTest`, `HashTableFindOrAppendTest`,
  `AggregateOperatorTest`, `DistinctOperatorTest`, `HashTableMemoryTest` (allocation budget) pass
  unchanged; a new seeded test compares all three table paths and `VectorKeyEquality` with the
  comparison definitions for every `KeyType` (scenario "Every equality path agrees").

## 5. Gather, join and aggregates (`processor`, `function.aggregate`)

- [x] 5.1 Rename `JoinPayloads` to `TableColumnGather` with the `part` parameter of D6, taking
  `ValueForm` instead of `(Kind, width)`; route its loops through the owners' per-value accessors.
  Update `HashJoinProbe`. Verify: `HashJoinTest` (including both allocation-budget tests) and
  `HashJoinPartitionTest` pass unchanged.
- [x] 5.2 Replace `HashAggregateScan.writeKey` by `TableColumnGather` (D6) and `AggregateMerge.applyValue`'s
  per-row switch by a per-column one. Verify: `AggregateOperatorTest`, `DistinctOperatorTest`,
  `AggregateMemoryTest`, `AggregateAllocationTest` pass; a new test asserts the scan's
  `BYTES_COPIED` equals the real-width sum for each accepted key type (scenario "Every key form
  copied out").
- [x] 5.3 Add a join test with one payload column of every value form, including `FIXED_16`
  (an `INT128` layout), with nulls and empty strings, probed with unflat and flat keys, and a
  steady-state allocation check over it (id-hash-join scenarios). Verify: the test passes; its
  16-byte column is the case that the removed `unsupported fixed width 16` branch used to fail.
- [x] 5.4 Replace `AggregateFunction.Value` by `KeyType`, hoist the per-row `switch` out of
  `updateEach`/`updateAll` (one loop per type), use the comparison definitions for `BOOL`/`INT64`/
  `INT32` and `ScalarFunctions.compareBytes` in `compareToStored` (D5). Use `KeyHashing.hashAt` in
  `AggregateWorker` and delete `scalarHash`. Verify: `AggregateFunctionTest` (including
  `updatesAllocateNothingPerRow`), `AggregateEdgeValuesTest`, `AggregateOperatorTest` and
  `AggregateAllocationTest` pass unchanged; a new seeded `MIN`/`MAX` test checks agreement with the
  comparison definitions, including 12-byte and shared-prefix strings (hash-aggregate scenario); the
  `PhysicalMapper` rejection text for an unsupported `MIN`/`MAX` argument is unchanged (existing
  mapper test, or add one).

## 6. ORDER BY (`processor`)

- [x] 6.1 First add a golden test that pins today's encoded bytes for every order-key type (value,
  extremes, null; ascending and descending; strings of 0, 11, 12, 13 and 20 bytes), run against the
  unchanged `OrderKeys`. Then remove `OrderKeys.KeyKind` (D8): `formOf(LogicalTypeId)`,
  `orderKeyBytes(ValueForm)`, encoders in the owners calling `OrderKeyDefinitions`, string reads
  through `Utf8Values`. Update `PhysicalMapper`, `RunSort`, `OrderByTestPlans`, `OrderByBenchmark`
  and the tests. Verify: the golden test still passes; `SortRunTest`, `OrderByOperatorTest`
  (including `seededMixedKeysMatchTheReferenceComparator`), `OrderByMemoryTest` and
  `OrderByAllocationTest` pass unchanged; the mapper still rejects other key types with the same
  diagnostic (order-by scenario "Other types still rejected").

## 7. Pinned sites and final gates

- [x] 7.1 Add the architecture test of D7 in `main/src/test/.../architecture/` using `SwitchScanner`:
  it lists the "after" sites by file and method and fails on an unlisted or a missing site (hash-
  table scenario "New site fails the build"). Verify: it passes, and fails when a scratch switch over
  `ValueForm` is added to `HashTable` locally (revert the scratch edit).
- [x] 7.2 Re-run the task 1.1 JMH command and fill the "after" columns of `## Measurements (smoke)`.
  Verify: the section has both columns; any case slower than "before" beyond its error bars, or with
  more alloc/op, is called out in `design.md` and reported to the lead, not silently accepted.
- [x] 7.3 Regenerate `support-matrix.json` and `build-manifest.json` (`make support-matrix
  build-manifest`) and confirm `git diff support-matrix.json` shows only the four scope-text changes,
  with no status change. Verify: `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s
  ./gradlew check --no-daemon` and `git diff --check` pass; `git status --porcelain` lists every new
  file of this change, and nothing outside the files this change touches.

## Workflow follow-up

- The operator commits from the host; the lead verifies the committed tree builds on its own.
- Archive the change after review, syncing the five spec deltas.
