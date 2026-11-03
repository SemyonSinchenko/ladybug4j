# Tasks

Design D6 fixes the order. Group 1 lays the grouped-owner foundation, and steps 1 to 3 (groups 2
to 4) each end with a local arena count against their target. A step that misses its target is
reported to the maintainer before the next group. Arena counts use the JVM handshake log method
of design "Evidence"; raw output goes to `.agents-memory/104-5/` only, and numbers with their exact
local scope go into design.md under a new "Session report".

## 1. Grouped buffers in the memory layer (D1)

- [x] 1.1 Add grouped allocation to the memory layer: a member record (owner, offset, bytes) and a layout helper that places members at 64-byte offsets with overflow-checked sums. The group is one `MemoryOwner` allocated through the shared vector allocator under the caller's governor and scope, zeroed once. A member's segment is an `asSlice` of a lease segment of the group owner. Add `common` tests for "Saved member segment after group release" in both lifetime modes, "Member access is bounded", and "Owner counters reconcile with groups", plus layout overflow and empty-member cases. Verify that they pass, and that `MemoryOwnerLeaseTest`, `MemoryOwnerRaceTest`, and `SegmentLifetimeModeEquivalenceTest` pass unchanged.
- [x] 1.2 Publication and transfer of members: exporting a member retains the group owner once and exports the member's range through `PublicationRetain.exportView`; result transfer moves the group as one owner. Add `common` tests for "Published member keeps the group alive" and "Result transfer moves the whole group". Verify that they pass, and that `PublicationExportViewTest` passes unchanged.
- [x] 1.3 Run `timeout 900s ./gradlew :common:test --no-daemon`. Verify that it is green; rerun known-flaky tests alone before attributing a failure to this change.

## 2. Hash-table chunks: one owner per chunk (step 1, D2)

- [x] 2.1 Give `RowBuffer.forHashTable` a borrowed-region form: its fixed-size buffers (validity, fixed-width and Boolean values, internal-ID table-ID and offset arrays, string offsets) are slices of a region the caller provides, with no owner of their own; string bytes stay owned and growable. `RowBuffer`'s other uses keep owned buffers. Update its publication path (`retainForPublication` of a buffer) to export slices of the borrowed region through the chunk owner. Verify that the `RowBuffer` unit tests and the result-collector tests pass unchanged.
- [x] 2.2 Size the chunk entry region in `HashTable$WorkerPartitions.writableChunk` for the chunk's hashes, chain links, list references, state slots, and every borrowed column buffer of its key and payload `RowBuffer`s, and hand the slices to them. Merged partitions keep the chunks as they are. Verify that `HashTableTest`, `HashTableFindOrAppendTest`, `HashTableMemoryTest`, `AggregateOperatorTest`, `DistinctOperatorTest`, `AggregateMemoryTest`, `AggregateAllocationTest`, and the hash-join and order-by tests pass unchanged, including "Heap independent of entry count" and the steady-state budgets.
- [x] 2.3 Add `processor` tests for the four "One allocation per chunk" scenarios: "Fixed-width and internal-ID keys" (owner count of one partition equals its chunk count), "String keys keep growable bytes", "Chunk columns read as Arrow", and "Partition release returns chunk bytes". Verify that they pass and that the first fails when 2.2 is reverted locally.
- [x] 2.4 Local measurement after step 1: bench-jar runs of q03 and q08 (1 thread, as in design "Evidence") with the handshake log, plus native high-water bytes per execution from `LdbcExecutionBenchmark` smoke or the memory status. Record arena closes per execution and native high-water in design.md "Session report". Verify that q08 creates at most 90 owners per execution; if not, stop and report to the maintainer before group 3.

## 3. Vectors (step 2, D3)

- [x] 3.1 Add the grouping rule `MemorySizes.groupFits` with `GROUP_ROUNDING_ALLOWANCE` (design D3), with `common` tests for powers of two, the 16 384 + 256 case, the two 16 KiB arrays, and tiny buffers. In `ValueVector.allocate`, group the buffers of one vector under the rule: all of them when they fit, else the non-validity buffers when they fit, with the validity bitmap on its own owner. The auxiliary UTF-8 data buffer stays a separate growable owner, and `adoptBuffers` keeps one owner per adopted buffer. Segments of grouped buffers keep the sizes they had as separate owners. Update `ArrowVectorView` publication and `slice` to use member ranges, and keep `hasExtraAuthority` counting one lease per distinct owner. Add `common` tests for "Members read as fresh buffers" (every supported layout, compared with an ungrouped allocation's values, validity, and publication tails) and "Growth leaves the group" (UTF-8 data growth). Verify that they pass, and that the vector, selection, pool, Arrow round-trip, and `ExecutionAllocationBudgetTest` suites pass unchanged.
- [x] 3.2 Local measurement after 3.1, as in 2.4. Record arena closes per execution for q03 and q08 in design.md "Session report", together with the q03 owners that step 3 (group 4) is expected to remove (single-position selections and literal vectors, from the site table). Verify that the record states whether q03 meets its target of at most 16 owners per execution without a chunk-level factory.
- [x] 3.3 Chunk-level validity group, only if 3.2 shows that q03 misses its target without it (otherwise record in design.md that it was not needed and check this task): one call allocates the vectors a local state installs into its chunk, with their validity bitmaps in one group under the D3 rule and their value buffers grouped per vector as in 3.1. It is used by the `VectorLayouts.install` callers, `HashJoinProbe$ProbeState`, and `AggregateWorker` hash vectors. A vector that `install` rejects is closed, and its slice is released with the group. Verify that the operator, scan, and join tests pass unchanged, and that a test shows one validity owner for a local state's installed nullable vectors.

## 4. Small per-state buffers (step 3, D4)

Tasks 4.1 (single-position selections) and 4.2 (literal vector groups) are not built, by the
maintainer's decision of 2026-11-02 (design, "Decision: step 3 keeps only the shared staging
page").

- [x] 4.3 Read page misses directly into the claimed frame (design D4): each `BufferManager` block precomputes one writable `ByteBuffer` per frame, `load` reads the file page into the frame's buffer instead of a staging page, and `PagePins` allocates no staging page. Add a `storage` test that a failed or short read leaves no resident page and that the next pin of that page reads the correct bytes, and a test that opening pins allocates no native owner. Verify that the storage leak checks, `ScanAllocationBudgetTest`, `PooledScanAllocationBudgetTest`, and the page-cache tests pass unchanged.
- [x] 4.4 Local measurement after step 3, as in 2.4. Verify that q03 creates at most 21 owners per execution and q08 at most 90, and record both in design.md "Session report"; if either misses, stop and report to the maintainer before group 5.

## 5. Owner budget (D5)

- [x] 5.1 Add the "Owners per execution" scenario test in `main`: warm prepared executions of a two-hop query returning a few rows and of a grouped aggregate over a few groups, counting arena creations per execution in the default lifetime mode, asserted against a documented per-operator owner constant times the operator count. Define the constant as a named `static final` next to the existing per-execution heap budget, with Javadoc saying it is a test allowance, not a runtime limit, and set it from 4.4 with a small margin. Verify that the test passes and that it fails when 2.2 is reverted locally.

## 6. Integration and gates

- [x] 6.1 Run the instrumented-lifecycle, checked-lifetime, cancellation (`QueryCancellationHarnessTest`), and cleanup-on-every-path suites in both lifetime modes. Verify that every owner, lease, arena, and governor counter reconciles and that owned native bytes return to baseline.
- [x] 6.2 Run `timeout 900s ./gradlew :common:test :storage:test :processor:test :codegen:test :main:test --no-daemon`. Verify that it is green; rerun known-flaky tests alone before attributing a failure to this change.
- [x] 6.3 AWS gate for changes 104.3 and 104.5 (design D6): ask the maintainer for an instance and for the commit hashes of trees A (before change 104.3) and B (change 104.3). In one session, run phase 0 (calibration) once, then phases 2 and 11 of the kit (`LdbcExecutionBenchmark`, `full` preset, 1 thread) over trees A, B, and C (this change's tree), in that order, plus one handshake-log bench-jar run of q03 and q08 per tree. Record calibrations, scores, errors, labels under the change 104 5 % rule, heap per execution, and arena closes per execution for each tree in design.md "Session report". Verify H104.3 (A → B: q08 improves beyond its own error), H104.5 (B → C: q03 and q08 improve beyond their own errors), and that on neither step any query regresses beyond its own error; if any criterion fails, stop and report to the maintainer before archiving.
- [x] 6.4 Final gates: `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no support entry changed status. Verify that all are green and that `git status --porcelain` shows nothing belonging to the change left untracked.

## Workflow follow-up

- This change starts only after change 104.3 is archived (order table of `openspec/README.md`).
- Archive the change (`/openspec-archive-change`) after the maintainer accepts the session report, syncing the `common/vector-memory`, `processor/hash-table`, and `processor/pipeline-runtime` deltas.
- The maintainer commits from the host. The committed tree alone must build and pass its tests.
