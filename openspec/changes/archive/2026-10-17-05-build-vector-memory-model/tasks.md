# Tasks

## 1. Production memory boundary and build wiring

- [x] 1.1 Add the pinned Arrow memory/vector dependencies and incubator-vector configuration to `common`, add `spike`'s test dependency on `common`, refresh only the affected lockfiles, and verify `:common:dependencies`, `:common:compileJava`, and `:spike:compileTestJava` succeed without adding a runtime-project edge outside the approved graph.
- [x] 1.2 Relocate the sanctioned Arrow-address/FFM construction code from `spike` into one audited internal package in `common`, remove the duplicate production adapter, and verify source/bytecode boundary tests reject direct `ArrowBuf.memoryAddress()`, `MemorySegment.ofAddress`, raw-address persistence, or adapter-internal references everywhere else.
- [x] 1.3 Redirect the stage-01 address, bounds, Vector API, and Janino smoke tests to the production common boundary while retaining `spike` as test-only build support; verify identical address/byte visibility and that the smoke tests run under the production module flags.

## 2. Ownership, accounting, and scopes

- [x] 2.1 Implement stable memory-purpose/scope-role and copy-reason values plus thread-safe `MemoryMetrics` snapshots for every proposal counter; verify explicit-code tests are declaration-order independent and no API can record copied bytes without `DECODE`, `COMPACT`, `INTEROP`, `SPILL`, or `GROW` attribution.
- [x] 2.2 Implement the checked `MemoryGovernor` reserve/release/high-water state and allocation-size helpers; verify zero/positive limits, addition/multiplication/alignment overflow, denied reservation, failed-allocation rollback, concurrent reservations, and return to baseline under finite timeouts.
- [x] 2.3 Implement `MemoryOwner` and retainable `BufferLease` over Arrow-owned buffers with bounded and zero-length segments, idempotent close, independent lease arenas, and exactly-once physical release; verify owner-before-lease and lease-before-owner close order, retained slices, saved-segment invalidation, bounds, and allocator bytes at zero after final close.
- [x] 2.4 Make owner-close, lease-retain, and final-release transitions race safe; verify a bounded concurrent stress test permits no retain after closure wins, releases each allocation once, reconciles metrics, and never hangs.
- [x] 2.5 Implement named hierarchical `MemoryScope`s, reverse-order cleanup, stable leak diagnostics, and root-failure suppression; verify normal close is quiet, escaped non-result leases are reported with allocation/scope IDs after cleanup, and close remains idempotent.
- [x] 2.6 Implement all-or-nothing transfer into an independently retained result scope; verify query close leaves transferred buffers readable until result close and an injected mid-transfer failure rolls back result retains without losing query responsibility.

## 3. Physical layouts, validity, and vectors

- [x] 3.1 Implement validated `VectorLayout` metadata for bit-packed Boolean, checked fixed width, int32-offset UTF-8, named internal-ID components, and unsupported nested/extension forms; verify stable identities, default capacity 2,048, supported non-default capacities, exact buffer sizing, and every overflow or invalid width is rejected before reservation.
- [x] 3.2 Implement Arrow-polarity validity access, range fill/copy, native-null inversion, bit-offset slices, and publication-tail clearing; verify empty/all-valid/all-null/mixed masks, unaligned source and destination ranges, preserved adjacent bits, and counts not divisible by 8.
- [x] 3.3 Replace the `ValueVector` marker with the closeable concrete metadata shell for fixed-width and Boolean buffers, shared state, checked logical bases/counts, typed little-endian access, and independently retained zero-copy slices; verify empty, full, tail, unaligned, out-of-range, close-order, and use-after-close cases without per-row owner or wrapper allocation.
- [x] 3.4 Implement checked UTF-8 auxiliary offsets/data, byte-slice access, geometric cursor growth, and reuse reset; verify multibyte UTF-8 bytes, empty versus null values, zero-length data, malformed/non-monotonic/unterminated offsets, sliced bases, governor denial, and no stale logical bytes after reset.
- [x] 3.5 Implement the internal-ID vector's named table-ID/offset struct-of-arrays views and native AoS import in `(offset, tableId)` byte order; verify pinned little-endian bytes round-trip to logical `(tableId, offset)` values and ambiguous positional-child access is absent.
- [x] 3.6 Implement the nested/extension vector rejection path using the stable support diagnostic before any owner creation; verify allocation, governor, metrics, and allocator probes observe no side effect.

## 4. Selection representations and explicit conversion

- [x] 4.1 Replace the selection marker with reusable `ALL(start,count)`, off-heap `INDEXED`, and off-heap `BITMASK` representations; verify empty and non-empty iteration equivalence, ordered unique positions, range checks, non-zero contiguous starts, bitmap tails, and deterministic rejection of duplicate/descending/out-of-domain indexes.
- [x] 4.2 Implement explicit conversion into caller-supplied or pooled selection scratch without touching vector buffers; verify every form-to-form conversion preserves ascending positions and vector addresses while metrics record source, target, selected count, and metadata bytes.
- [x] 4.3 Add the separate explicit compaction accounting boundary and prohibit compaction from selection conversion and Arrow adapters; verify only an explicit compaction call increments `COMPACT` copied bytes and hidden-compaction guard tests fail on an injected copy.

## 5. Chunk and factorization-domain state

- [x] 5.1 Implement `DataChunkState` with capacity, row-domain count, shared selection, validated flat/unflat transitions, and single-value state; verify flat populated state selects exactly one position, unflat state accepts zero through capacity, and invalid transitions publish no partial state.
- [x] 5.2 Implement packed parent/child slices with retained parent selection and checked off-heap prefix offsets; verify zero-child parents, multiple parents, first-zero/monotonic/terminal invariants, count and allocation overflow, parent lifetime, and rejection before publication.
- [x] 5.3 Replace the `DataChunk` marker with the closeable one-domain vector container, requiring every inserted vector to share its exact state and capacity; verify mismatched state/capacity, duplicate/missing positions, deterministic close, and no second batch/column hierarchy.
- [x] 5.4 Implement chunk reset for reuse, including `ALL(0,rowCount)`, validity tails, auxiliary cursors, flatness policy, and packed-slice clearing; verify alternating empty/full/filtered/null/UTF-8/packed batches cannot observe stale state.

## 6. Result sets and checked multiplicity

- [x] 6.1 Replace `processor.ResultSet` with the closeable grouping of ordered chunks/factorization domains and positive multiplicity; verify in-scope tuple counts match the pinned native product behavior and checked multiplication rejects domain or multiplicity overflow instead of wrapping.
- [x] 6.2 Implement result-set reuse reset to multiplicity one and reset each present chunk without flattening or copying domains; verify repeated executions with changing selections, flatness, nulls, and packed slices cannot observe prior-batch state.
- [x] 6.3 Add hierarchy/borrow tests spanning `ValueVector` → `DataChunk` → `ResultSet` → the existing `CompiledStage` signature; verify the same objects cross the boundary, invocation changes no owner/lease counts, and codegen support remains a placeholder rather than implementing stage-17 behavior.

## 7. Bounded worker and pipeline reuse

- [x] 7.1 Implement common pool-slot generation guards and `DataChunkPool` with bounded acquisition, reusable owners/leases/selection buffers/metadata shells, deterministic return, and rejection after pool close; verify stale generation access, double return, retained publication, and active-slot leak diagnostics under bounded waits.
- [x] 7.2 Implement geometric fixed/variable-buffer growth under the governor with publish-after-success replacement and a normal retention ceiling; verify stable-shape loops perform bounded native and shell allocation, denial leaves the prior slot usable, and oversized exceptional storage is discarded on return.
- [x] 7.3 Implement `processor.ResultSetPool` on the same slot protocol without adding a second owning hierarchy; verify many alternating result shapes reuse bounded chunks/result shells, retain factorization invariants, and return allocator bytes to baseline on pool close.
- [x] 7.4 Add a short deterministic reuse stress suite for default and non-default capacities, nullable fixed-width, UTF-8, all selection forms, and packed slices; verify allocation/reuse/discard counters reconcile, conversion scratch is rewritten in place with no native allocation in steady state, and only caller-provided sources, batch-local packed-slice buffers, and the per-borrow chunk/vector shells allocate per batch.

## 8. Arrow publication and zero-copy proof

- [x] 8.1 Implement the fixed-width `ArrowVectorView` boundary wrapper using retained underlying Arrow data/validity buffers and correct field-node count/null metadata; verify wrapper close does not invalidate independent vector/result leases and no `FieldVector` is created by vector access, selection conversion, or expression-shaped code.
- [x] 8.2 Add the full Arrow → bounded FFM → Vector API → Janino borrow-only function → Arrow round-trip test for nullable and non-nullable fixed-width data; verify every observed data/validity address is identical, values match scalar access, and `INTEROP` copied bytes remain zero.
- [x] 8.3 Extend the round-trip test to empty input, offset slices, intentionally unaligned starts, nulls, and partial SIMD tails; verify no address is formed out of bounds, unused validity bits are zero, and allocator bytes return to baseline after every close order.

## 9. Cross-thread publication and failure cleanup

- [x] 9.1 Implement explicit read-only publication retain and checked writable-region tokens with one writer unless disjoint ranges are declared; verify queue publication establishes visible writes, a consumer can outlive the producer lease, overlapping writers are rejected, and disjoint writers stay in bounds.
- [x] 9.2 Add finite-timeout multi-worker tests racing publication, retain, pool return, owner close, and slot reacquisition; verify stale views fail, no slot is reused while published authority remains, metrics reconcile after joins, and no test uses an unbounded wait.
- [x] 9.3 Add a query-shaped cancellation harness that records the first failure, cancels and joins siblings within a finite timeout, closes untransferred input/output/scratch/result retains, and discards local state; verify no partial result escapes and native bytes/outstanding non-result leases return to baseline.

## 10. Support metadata, architecture records, and integration gates

- [x] 10.1 Register every new public memory/vector contract exactly once, promote only `ValueVector`, `SelectionVector`, `DataChunk`, and `ResultSet` behavior delivered by this stage, and retain query runtime, storage decode, nested values, operators, and generated stages as precise placeholders; verify support-coverage and side-effect probes agree with callable behavior.
- [x] 10.2 Update the architecture map and dependency scanner for production ownership in `common`, the retained test-only `spike`, new native/JVM contract mappings, and the unchanged storage/codegen restrictions; verify map coverage, default-deny Gradle edges, compiled-bytecode edges, and injected forbidden references all pass/fail as intended.
- [x] 10.3 Update the generated build-manifest feasibility record to point to the common production boundary and spike acceptance tests, regenerate `support-matrix.json` and `build-manifest.json`, and verify both regenerate idempotently and claim no capability above F0/W0.
- [x] 10.4 Run focused `:common:test`, `:processor:test`, `:spike:test`, architecture/support-registry tests, and `openspec validate 05-build-vector-memory-model --strict` under finite timeouts; then run `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, and `git diff --check`, and verify `git status --porcelain` contains no untracked stage-05 implementation, test, manifest, or specification files.

## Review hardening

- [x] R1 Replace the pooled-slot boolean guard with a generation token: every acquisition hands out fresh chunk/vector shells carrying an immutable expected generation over the slot's shared owners, leases, and scratch; the shared state checks the active flag; saved references from an earlier borrow fail even after reacquisition.
- [x] R2 Publish the physically remaining rows from a nonzero base instead of slicing `capacity` rows past the retained buffer, and reject windows smaller than the declared count; cover `setBaseAndCount(base > 0)` publication for nullable and non-nullable fixed widths.
- [x] R3 Reject contaminated validity tails at publication before any retain instead of republishing them through an `INTEROP`-counted scratch copy; producers clear tails with the window-aware `ValueVector.clearPublicationTail`, and the fixed-width acceptance keeps `INTEROP` copied bytes at zero.
- [x] R4 Route publication retains through the owner lease state machine (`PublicationRetain.close()`), so owner close defers physical release and the governor's bytes while an Arrow boundary view is open.
- [x] R5 Reallocate the state scratch when its parked representation is too small for a flat single-position install instead of writing past it.
- [x] R6 Close the previously owned packed-slice descriptor when `setPackedSlices` replaces it.
- [x] R7 Retain the parent-selection authority in `PackedChildSlices` (a retained snapshot closes with the descriptor); the caller's own reference may close during the batch.
- [x] R8 Make the result-transfer move one critical section under both scope monitors with an all-or-nothing rollback that never re-adds a closed owner to a live scope.
- [x] R9 Add `BufferLease.retain()` for retaining from existing lease authority, rejected after owner closure wins.
- [x] R10 Document the writable-token contract as checked discipline between tokens, not setter enforcement.
- [x] R11 Extend the source boundary scan to every runtime module and the bytecode scanner to member-level `ArrowBuf.memoryAddress` / `MemorySegment.ofAddress` rules outside the audited internal package.

## Workflow follow-up

- Archive the change only after implementation, review, verification, generated artifacts, and the atomic stage commit are complete.
- Verify the archived result against the approved proposal, specification, design, and task list.
