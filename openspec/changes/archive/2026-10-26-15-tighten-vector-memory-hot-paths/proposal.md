# Proposal

## Why

Stage 05 built a correct, well-tested ownership model, but several of its mechanisms put per-batch or per-row cost exactly where stages 18, 19, and 21 will run their inner loops. No allocation or timing measurement exists yet, so these costs are invisible:

- **Arena per lease.** Every `BufferLease` creates its own `Arena.ofShared()` (`MemoryOwner.createLease`) and closes it on lease close. Closing a shared arena performs a thread-local handshake whose cost grows with the number of threads. Pooled steady-state batches avoid it, but new selections (`SelectionVector.indexed`/`bitmask`), `PackedChildSlices` (two owners per batch on the packed-extend path), `ValueVector.slice`, and cross-thread `retain()` pay it per batch. Each allocation also enters the globally `synchronized` `MemoryGovernor`, and scope unregistration is an O(n) `ArrayList.remove`.
- **Selections are not writable in place.** `SelectionVector` exposes no positions or bitmask-word segment and is built only from heap arrays. A filter or a generated `VECTOR_MASKED` stage cannot refine a selection into reusable scratch or load bitmask words as a `VectorMask`. `nextPosition` on `INDEXED` binary-searches on every call, so iterating a selection is O(n log n).
- **Per-row accessors are not JIT-friendly.** Every `ValueVector` get/set performs a closed check, a volatile read of the pool generation, a row-index check, and `Math.multiplyExact` before the segment's own bounds check. The volatile read is an acquire inside the loop and prevents C2 from hoisting loads, eliminating range checks, or auto-vectorizing.
- **Objects per row and hidden compaction.** `ValueVector.getId` allocates an `InternalId` per row. `StringMorselKernels.evaluate` writes the i-th selected row's result to output row i: a compaction into a different row domain that is neither declared nor counted. The same kernel rescans the whole vector per batch generation, runs a separate policy pre-pass, and builds strings per morsel.

## What Changes

- **Arena per owner, not per lease.** A `MemoryOwner` holds one arena for its bounded view, closed only at physical release after the last lease closes. Lease close invalidates the lease handle and its accounting; it no longer creates or closes an arena. "A segment never outlives its lease" remains a contract. Production enforcement checks at batch/vector boundaries. A `checked-lifetime` test mode keeps per-lease arenas so tests still detect saved-segment misuse. Worker-confined scratch that is never published may use confined arenas. The design records the measured cost of both modes.
- **Governor and scope without global locks on the hot path.** Workers reserve memory in bounded local credit chunks against an atomic global budget, so a small allocation does not take a global monitor. Scope registration and unregistration become O(1). Accounting stays exact at scope close and on failure.
- **Writable, readable selections.**
  - Add an in-place selection writer over the state's reusable scratch: begin `INDEXED` or `BITMASK` with a checked capacity, write positions or words, then publish with ordering and uniqueness validated.
  - Expose read-only bounded segments for positions and bitmask words, with a documented zero bit offset for scratch-owned bitmasks.
  - Replace binary-search iteration with an O(1)-per-step cursor.
  - Allocating a selection from heap arrays remains a test convenience, not an execution path.
- **Batch-level checks, raw loops.** Provide a validated per-batch view (data, validity, offsets, table-ID, and offset segments plus row count) obtained once per batch after the generation, open, and bounds checks. Kernels, decoders, and generated stages loop over that view with primitive indices. Per-row accessors remain for tests and API boundaries and are documented as such. Add a `mayHaveNulls` flag so all-valid vectors skip validity reads, and document bit-offset handling for sliced validity.
- **No objects per row.** Add primitive internal-ID accessors (table ID and offset by row) and bulk copy helpers. `InternalId` is created only at API and result boundaries.
- **Position-preserving string kernels.** String predicates refine the input selection in the input row domain. String projections write outputs at input positions. Any compaction a consumer requires is explicit and counted by reason. Remove the per-batch full rescan, the separate pre-pass, and per-morsel string building.
- **Evidence.**
  - Add allocation-budget tests (JDK `ThreadMXBean` allocated bytes) asserting no heap allocation per row and zero native allocation and arena creation per batch for steady-state pooled fixed-width scans, selection refinement, and packed-slice reuse. Heap allocation per batch is zero for selection refinement and otherwise bounded by the documented per-borrow shell constant that the stage-05 fresh-shell rule requires.
  - Add a small, focused JMH suite with a pinned, locked version, runnable locally in minutes, covering accessor versus raw-view loops, selection iteration, and arena-mode cost.
  - Record the results in the design, using them to justify or revise stage-08 `StringKernelPolicy` rows that are still `unmeasured`.

## Non-goals

- No change to Arrow ownership authority, buffer layout, or validity polarity.
- No new vector types, spilling, or mapped storage views (stage 16 owns storage reads).

## Acceptance

All existing ownership, race, leak, and pool tests pass, plus checked-lifetime-mode tests for saved-segment misuse. Allocation-budget tests pass. Selection writer and cursor tests cover all three forms, tails, and slices. String kernels produce identical results in the input row domain with compaction reported as zero. Focused JMH results are recorded with their exact scope.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/vector-memory`: Owner-level arena lifetime with a checked-lifetime test mode, lock-light accounting, writable/readable selections, validated batch views, primitive ID access, and allocation budgets.
- `function/byte-strings`: Position-preserving kernel outputs, explicit counted compaction, and measured dispatch policy.

## Impact

Touches `common` memory and vector classes, `processor` `ResultSet` pooling, and `function` string kernels, plus their callers in `storage`. Every later execution stage depends on the batch-view and selection-writer APIs.
