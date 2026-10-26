# Tasks

## 1. Measurement scaffolding

- [x] 1.1 Add `java-test-fixtures` to `common` and an `AllocationBudget` helper (per-thread allocated bytes via `com.sun.management.ThreadMXBean`, warmup, measured iterations, per-iteration bound, row-count-independence check) with a self-test that a known-allocating loop fails and a primitive loop passes; verify `timeout 300s ./gradlew :common:test --no-daemon`
- [x] 1.2 Add arena-created and arena-closed counters to `MemoryMetrics` and include them in lifecycle reconciliation; verify the instrumented-lifecycle test asserts creations equal closes at baseline

## 2. Owner-level arenas and checked-lifetime mode (D1, D2)

- [x] 2.1 Add `SegmentLifetimeMode { OWNER, CHECKED_LEASE }` as a `MemoryGovernor` constructor argument (default `OWNER`) and update governor construction sites; verify the build compiles and existing tests pass
- [x] 2.2 Move arena creation to `MemoryOwner` allocation/adoption in `OWNER` mode, share the segment across leases, and implement the release order (arena close before the final Arrow reference drop) for lease close, owner close, and publication retain close; keep per-lease arenas in `CHECKED_LEASE`; verify `MemoryOwnerLeaseTest` and `MemoryOwnerRaceTest` pass
- [x] 2.3 Parameterize the ownership, race, leak, scope, and pool suites in `common` and `processor` over both modes, moving saved-segment-after-lease-close assertions to `CHECKED_LEASE`; add tests for saved segment after physical release (fails in both modes), shared arena count per owner (≤ 1 in `OWNER`), and a race between saving a segment and the final close; verify the suites pass in both modes with identical results except arena counters

## 3. Lock-light governor and O(1) scopes (D3, D4)

- [x] 3.1 Replace the governor monitor with an `AtomicLong` outstanding budget admitted by CAS and atomic meter gauges; verify `MemoryGovernorTest` plus a new multi-threaded test asserting outstanding bytes never exceed the limit
- [x] 3.2 Add `WorkerMemoryCredit` (bounded chunk and cap, reclaim-and-retry-once on denial, return on close) and let allocation entry points accept an optional credit; wire worker-scope close to return credit on every path; verify tests for credit reuse, denial message naming held credit, and zero credit/current/reserved bytes after normal, failed, and cancelled `QueryCancellationHarness` runs
- [x] 3.3 Replace `MemoryScope` resident lists with slot arrays plus a free-slot stack, keeping leak diagnostics and result transfer behavior; verify `MemoryScopeTest`, `MemoryTransactionTest`, and a new test unregistering 50,000 residents in random order within a linear-time bound

## 4. Batch views, all-valid flag, primitive IDs (D7, D8, D11)

- [x] 4.1 Add `VectorView` and `ValueVector.view()` with one-time closed, generation, and bound checks, typed static row helpers, validity bit offset, and `mayHaveNulls`; document per-row accessors as test/API-boundary paths; verify view-vs-accessor equality tests over dense, null, tail, sliced (non-multiple-of-8 start), and unaligned vectors, and stale/closed/over-count rejection tests
- [x] 4.2 Add `openWriteView` for producers and the `mayHaveNulls` maintenance rules (set by `setNull`, word-at-a-time validity import, producer declaration; cleared by reset; inherited by slices) with a bulk all-valid fill helper; verify tests that a clear flag implies all-one validity bits in range and that reuse resets the flag
- [x] 4.3 Add `tableIdAt`/`offsetAt` and bulk `copyIds`, and switch `IndexRebuilder` and `RelTableScanState` off per-row `getId`; verify primitive-vs-object agreement tests, sliced/unaligned bulk-copy tests, and `timeout 300s ./gradlew :storage:test --no-daemon`
- [x] 4.4 Add the pooled fixed-width scan allocation-budget test (warm pool, many batches through views, per-batch bytes ≤ documented shell constant, 2,048-row vs 16-row independence, zero native allocation and arena creation per batch) in `common` and the equivalent `ResultSetPool` test in `processor`; verify both pass

## 5. Selections and packed slices (D5, D6, D10)

- [x] 5.1 Give `DataChunkState` double-buffered scratch and a reusable `SelectionWriter` (`beginIndexed`/`beginBitmask`, checked capacity, validated publish, bitmask tail clearing, swap on success, prior selection kept on failure); verify writer tests for refinement from each form to each form, invalid positions, over-capacity writes, tail bits, and empty/full selections
- [x] 5.2 Add read-only `positionsSegment()` and `bitmaskWords()` with documented width, order, and zero bit offset; mark heap-array constructors as test conveniences and move production callers to the writer; verify segment tests including vector-sized block loads within bounds and rejected writes
- [x] 5.3 Add `SelectionCursor` with constant-time steps for all three forms; verify cursor-vs-`nextPosition` equivalence over empty, full, sparse, tail, and sliced cases and a linear-iteration test for large `INDEXED` selections
- [x] 5.4 Make packed child slices a view over state-owned reusable buffers with a validated writer, keeping `validate(...)` as a copying test helper; verify `PackedChildSlicesTest` and `DataChunkStateTest`, including reuse clearing stale slices
- [x] 5.5 Add selection-refinement and packed-slice reuse allocation-budget tests asserting zero heap, native, and arena allocation per batch after warmup; verify both pass

## 6. Position-preserving string kernels (D12)

- [x] 6.1 Add precomputed `Decision` objects per policy row and record them by reference; remove per-morsel string building; verify `StringKernelPolicyTest` and that counters still report reason and matrix row
- [x] 6.2 Replace compacting `evaluate` with `project` (results at input positions, input selection published for the output) and `filter` (survivors through the `SelectionWriter`) over a reusable kernel context; remove the `EncodingFacts` whole-vector rescan and the separate pre-pass, dispatching from batch-level facts with `UNKNOWN` → scalar; update `StringMorselKernelsTest` and `StringDifferentialHarnessTest` to assert identical values in the input row domain across `ALL`, `INDEXED`, and `BITMASK`, null handling, cancellation between morsels, and zero `COMPACT` counters
- [x] 6.3 Add an explicit counted compaction helper recording `CopyReason.COMPACT` rows and bytes; verify a test that compacted values equal the sparse selected values and counters match
- [x] 6.4 Add a string kernel allocation-budget test (warmed `project` and `filter`, no growth with row count, no `String` allocation) and a test that an `UNKNOWN`-fact batch examines no bytes outside selected rows; verify `timeout 300s ./gradlew :function:test --no-daemon`

## 7. Focused JMH and recorded results (D13, D14)

- [x] 7.1 Pin `jmh-core` and `jmh-generator-annprocess` 1.37 in `libs.versions.toml`, update lockfiles and `verification-metadata.xml`, and add a `ladybug4j.jmh` convention plugin with a `jmh` source set and a bounded `jmhSmoke` task (not wired into `check`); verify `timeout 300s ./gradlew :common:jmhSmoke --no-daemon` runs a trivial benchmark and `checkNoDynamicVersions` passes
- [x] 7.2 Add the `common` cases (accessor vs view, selection iteration forms, lifetime modes single- and multi-threaded, governor monitor vs CAS vs credit) and the `function` string cases; verify each `jmhSmoke` run finishes within its timeout and reports time and allocation per operation
- [x] 7.3 Append a "Measurements" section to this change's design with machine, JDK, JMH options, results, and smoke-scope labeling; tune the credit chunk size if indicated; verify the section exists and states its scope
- [x] 7.4 Update `StringKernelPolicy` rows covered by the measurements (enable where the margin holds, otherwise scalar with a reason naming the measurement; uncovered rows stay `unmeasured`); verify `StringKernelPolicyTest` and the vector/scalar differential tests pass with the new matrix

## 8. Integration gates

- [x] 8.1 Regenerate `support-matrix.json` and `build-manifest.json` if their inputs changed, run `git diff --check`, `timeout 300s ./gradlew checkFormat --no-daemon`, and `timeout 300s ./gradlew check --no-daemon`; verify all pass and record which heavy validations were intentionally not run

## Workflow follow-up

- Run `/openspec-verify-change`, then archive the change and sync the `common/vector-memory` and `function/byte-strings` deltas.
- Commit the stage atomically from the host (implementation, tests, archived change, synced specs, regenerated manifests) and verify the committed tree builds on its own.
