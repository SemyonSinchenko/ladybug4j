# Design

## Context

Stages 01–04 provide the JDK 25/Arrow 19 toolchain, a sanctioned Arrow-to-FFM feasibility adapter in `spike`, the native-shaped placeholder contracts, and read-only F0/W0 storage behavior. Stage 05 must turn the placeholder vector hierarchy into the shared execution data model without introducing stage-06 catalog decoding or stage-16 scheduling. See `proposal.md` for motivation and `specs/common/vector-memory/spec.md` for behavior.

The pinned native counterparts use shared `DataChunkState`, mutable selection positions, flat/unflat state, per-vector null masks and auxiliary buffers, and `ResultSet.multiplicity`. Ladybug4j preserves those responsibilities but uses Arrow validity polarity, Arrow-compatible physical buffers, explicit leases, configurable capacity, and an additional bitmask selection form. The stage-01 spike proved Arrow-owned allocation through a bounded shared-arena FFM view under Vector API and Janino; it did not provide production scope, pooling, accounting, or factorization behavior.

## Goals / Non-Goals

**Goals:**

- Make `ValueVector`, `DataChunk`, `DataChunkState`, `SelectionVector`, and `ResultSet` executable, closeable native-shaped contracts with one physical buffer model.
- Establish one production ownership state machine for Arrow allocations, retained FFM views, scope transfer, cross-thread publication, and deterministic release.
- Supply reusable worker/pipeline storage, checked growth, memory limits, and metrics before storage scans and physical operators depend on them.
- Preserve native flat/unflat domains, multiplicity, and packed parent/child slices while making every stale-state and overflow condition testable.
- Move the sanctioned adapter into `common`; retain `spike` only as a build-support acceptance harness for the production boundary.

**Non-Goals:**

- No catalog/type decoding, native column decoding, CSR scanning, expression semantics, physical scheduler, or query execution from stages 06–16.
- No Arena-owned Arrow publication, mapped-page zero-copy optimization, spilling, or writable storage.
- No general nested/list/struct/map/union implementation. Internal ID is the one named two-buffer logical value; other nested layouts remain placeholders.
- No generated `CompiledStage` implementation. Janino tests exercise the borrow-only ABI shape, while the registered codegen contract remains a placeholder until stage 17.
- No scalar or SIMD expression library beyond small boundary probes needed to verify layout, tails, and zero-copy behavior.

## Decisions

### D1: Arrow owns production execution bytes; the sanctioned adapter moves to `common`

`common` adds the pinned Arrow memory/vector dependencies and the incubator-vector compile/test flags. Production allocation uses Arrow-owned `ArrowBuf`s. One package in `common.memory` is the only code allowed to extract an Arrow address and construct the bounded FFM segment; kernels, vector classes, generated code, storage, and processor code receive only leases and bounded segments.

The `spike` project remains a build-support test harness, depends on `common`, and loses its production adapter copy. Its address, Vector API, and Janino tests are redirected to the production API so the baseline smoke requirement continues to test the mechanism actually used. Architecture checks change the forbidden adapter-internals prefix from `spike.memory` to the new `common.memory` implementation package. `storage` still has no Arrow source reference.

Alternative considered: remove `spike` entirely. Rejected because the accepted baseline requires an independently named feasibility smoke, and retaining tests costs little while avoiding a second implementation.

Alternative considered: allocate with FFM arenas and wrap the address in Arrow. Rejected for this stage because Arrow 19 has no selected documented foreign-ownership bridge that proves single deallocation. Arena remains the lifetime mechanism for bounded views, never a co-owner of Arrow bytes.

### D2: One concrete owner state machine backs every production buffer lease

`MemoryOwner` is the one owning abstraction. Its initial backing is an adopted or newly allocated Arrow buffer; future mapped/page-pin factories must use the same state machine rather than define another native-buffer lease hierarchy. `BufferLease` is a final retained handle containing its own Arrow reference and shared FFM arena. A lease exposes only its allocation-bounded segment or checked slices, and is independently retainable from existing authority (`BufferLease.retain()`), so a consumer holding only a lease retains before publication without touching its owner; retains after owner closure loses the race fail deterministically.

The state transition is:

```text
OPEN(root reference, leases >= 0)
  -- owner.close --> CLOSING(no new leases, root released)
  -- final lease.close --> RELEASED
```

Owner and lease close are idempotent. Lease creation/retain and owner close synchronize through one owner state so no retain can succeed after closure wins. Every lease gets an independently closable arena; closing it invalidates previously handed-out segments before releasing its Arrow reference. The owner stores the Arrow buffer and address, while public vector access obtains the segment through a live lease and never stores a raw address. Zero-byte logical regions use an explicit empty segment and no fake address.

The owner records a stable allocation ID, purpose, size, and scope for diagnostics. It never accepts an arbitrary public deallocator callback; additional backing kinds are added as audited factories so two libraries cannot both believe they own the same address.

Alternative considered: expose `ArrowBuf` from the lease. Rejected because it would let kernels bypass the audited boundary and would spread Arrow reference-count authority throughout execution code.

Publication narrowing: the one sanctioned channel from an owner to an Arrow boundary wrapper is `MemoryOwner.retainForPublication()`, returning a `PublicationRetain` that carries the retained `ArrowBuf` and exposes the buffer's address only through the audited internal package, on every read and never stored. The publication retain participates in the owner's lease state machine: it counts toward outstanding authority, so owner close defers physical release and the governor's release until the retain closes and reported bytes never drop while Arrow still holds a live reference. There is no public `(ArrowBuf) -> address` prober and no other path from an owner to an Arrow reference; kernels keep working through leases alone.

### D3: Scopes track responsibility; transfer creates independent result authority

`MemoryScope` is a concrete closeable tracker with a name and role (`QUERY`, `WORKER`, `POOL`, `SINK`, `PAGE_PIN`, or `RESULT`). Owners and retained leases register with exactly one scope. Child scopes close in reverse registration order. Closing a non-result scope closes resources it still owns and then raises a deterministic `MemoryLeakException` containing stable allocation IDs for leases that escaped normal close.

Result handoff is an explicit transfer operation: it retains each owner into a `RESULT` scope before unregistering the corresponding query responsibility, and the move of the ownership records runs as one critical section under both scope monitors (the result scope's first - the only nested scope order), so a result-scope close observes the move all-or-nothing: a close racing the move rolls the moved records back and closes the created retains, leaving the query fully responsible. If any retain fails, already retained result leases close and the query remains responsible for the original set. Closing the query therefore cannot invalidate a completed handoff. Stage 05 tests this with a small result-buffer holder; `main.QueryResult` remains a placeholder until its owning runtime stage.

Scope closure closes owners and then every lease that escaped normal close, so no native memory outlives a closed non-result scope, and afterwards raises the deterministic `MemoryLeakException` naming the escaped allocations. `RESULT` scopes neither close nor report their outstanding leases: the result holder owns them. Closed owners unregister from their scope, so a retired owner can never block or poison a later transfer.

A `Cleaner` is not used in the normal hierarchy. The future client result may add log-only cleaner diagnostics, but correctness and release tests use explicit close.

Alternative considered: mark arbitrary leases as “result” to suppress leak reports. Rejected because a flag could hide an accidental escape; transfer between named scopes is the only exemption.

### D4: The memory governor reserves before allocation and metrics reconcile at quiescence

A thread-safe `MemoryGovernor` owns a hard byte limit and checked reserve/release accounting. Allocation and growth reserve the complete aligned target - the pinned Arrow-rounded capacity, mirrored in `MemorySizes` - before calling Arrow, so rounding overhead can never push live bytes past the limit; an allocator that ever hands out a different capacity fails the allocation deterministically. Failed allocations and failed scope registrations roll the reservation, the accounting, and the buffer back. Growth allocates and validates replacement buffers before publishing them and closing old owners, so denial leaves the old vector usable. Addition, multiplication, alignment, and geometric growth use checked arithmetic.

`MemoryMetrics` uses low-contention counters and immutable snapshots for current/reserved/high-water bytes; owner allocation/release; lease retain/release; resize; segment view; Arrow wrapper; page pin; pool allocation/reuse/discard; selection conversion; compaction; and copied bytes. `CopyReason` has stable explicit names (`DECODE`, `COMPACT`, `INTEROP`, `SPILL`, `GROW`); there is no unattributed increment method. `GROW` attributes the bytes a geometric buffer growth carries to its replacement allocation, so no copied byte escapes reason accounting. Exact equality is asserted only after workers are joined.

Page-pin counters and scope roles are implemented now so later mapped storage uses the same model. The existing stage-03 `PageFile.Lease` remains a bounded file-range/read authority, not a native-buffer lease; it is not falsely wrapped until a mapped page allocation exists.

### D5: `ValueVector` is one concrete metadata shell over layout-specific buffers

The stage-02 interface becomes a final closeable class rather than an interface/implementation/factory stack. It contains immutable logical type metadata, a validated physical `VectorLayout`, capacity, logical base/count, shared `DataChunkState`, and the leases required by that layout. A vector slice retains those leases and carries adjusted logical offsets; it never copies bytes. Closing a vector closes its own retained handles once.

`VectorLayout` describes a small finite set of physical forms without using Java or Arrow ordinals:

- bit-packed Boolean;
- fixed-width little-endian values with a checked byte width;
- UTF-8 with int32 offsets and byte data;
- internal ID with named uint64 table-ID and offset buffers;
- unsupported nested/extension form, which rejects before allocation.

Nullable layouts have an Arrow-polarity, least-significant-bit-first validity buffer. Non-nullable vectors need no synthetic validity allocation. UTF-8 access returns byte slices, not per-row `String`s; offset validation checks `(capacity + 1) * 4`, monotonicity, terminal bounds, and slice base. Internal-ID accessors are named `tableIds` and `offsets`; native AoS import reads `(offset, tableId)` and writes those buffers. The existing `TypeDescriptor` remains logical metadata and gains no unverified native numeric codes.

`AuxiliaryBuffer` is a small sealed metadata role for UTF-8 cursor/data and internal-ID component views. General nested children are not created. Reset zeroes logical cursors/offset zero and validity state but need not clear overwritten data bytes; lengths and validity make stale bytes unreachable.

Alternative considered: one subclass per logical type. Rejected because behavior differs mainly by a finite physical-layout switch, and a hierarchy would invite duplicate ownership paths.

### D6: Views are validated once, but all public range formation remains checked

Construction validates every lease size against capacity, width, validity bits, offsets, and data extent. Every length/offset multiplication and addition is checked before allocation or `asSlice`. Slices retain the original owner, carry row and bit offsets, and support unaligned starts. A masked Vector API tail is formed only after proving the base address is valid and the maximum lane is within the bounded logical region; no mask is used to justify an out-of-bounds base.

Validity import has one named native-null-to-Arrow-validity operation. It inverts only the requested range, preserves adjacent destination bits, and clears publication tail bits. This utility does not read a native database itself, so it does not pre-empt stage 07.

Alternative considered: normalize every slice into zero-based copied buffers. Rejected because it hides compaction and violates the zero-copy and explicit-selection contracts.

### D7: `SelectionVector` owns representation, not column data

The stage-02 interface becomes a reusable closeable selection object with `ALL`, `INDEXED`, and `BITMASK` forms. `ALL` is `(start,count)` metadata. `INDEXED` uses a little-endian off-heap int32 buffer. `BITMASK` uses an off-heap LSB-first bitmap. Indexed positions are strictly increasing and in-domain; bitmask iteration is ascending. Empty selections are valid in every form.

Conversions write into caller-supplied or pooled selection scratch, record source/target/count/bytes in metrics, and never move vector bytes. A destination whose parked representation already fits the target form is rewritten in place, so stable-shape conversion loops perform no native allocation after their first batch; representations that do not fit take the transactional allocation path. Packed-slice offset buffers stay batch-local by design: a descriptor owns its buffer and releases it at reset. A separate explicit compaction API records `COMPACT` bytes and reason; no adapter or conversion calls it implicitly. Reset returns to `ALL(0,rowCount)` and zeroes exposed bitmask tails.

Alternative considered: mirror native `STATIC`/`DYNAMIC` only. Rejected because the approved JVM contract requires bitmask selection for dense SIMD filtering; the mapping to native responsibility remains documented.

### D8: `DataChunkState` is the shared factorization-domain state

`DataChunkState` owns one reusable scratch selection, capacity, row-domain count, `FLAT`/`UNFLAT` state, and optional `PackedChildSlices`. Every vector inserted into a chunk must reference the chunk's exact state object. The state starts as the pinned native freshly-constructed state (empty unfiltered domain); a flat state selects exactly one position with a count of zero or one; an unflat state's published count must equal its selected position count; and every installed selection's domain must fit the batch capacity, checked eagerly at `setSelection`. Selections installed by callers stay the caller's responsibility and are never closed by the state or its chunk. The scratch morphs between `ALL` and single-position `INDEXED` in place, parking its metadata buffer instead of releasing it, so stable-shape pool loops perform no native selection allocation. Mutations validate these invariants before publication.

`PackedChildSlices` retains the parent selection authority needed for the current batch and owns an off-heap prefix-offset selection-sized buffer: producers hand in a plain `long[]` of entries, validation runs entirely before any allocation, and the validated content is copied into a buffer the descriptor owns and releases at `close()` - which a batch reset or chunk close invokes. Validation requires `parentCount + 1` entries, first zero, monotonic values, and terminal child count equal to the child selection count. It is synchronous batch state: reset and pool return clear it, and retaining it across a materialization boundary requires an explicit copy attributed as compaction/materialization by that later operator.

`DataChunk` is the closeable batch shell: fixed capacity, ordered vectors, exact shared state, and one acquisition generation. It validates inserts and closes each vector/selection lease once. `reset(rowCount)` restores all-valid output state, `ALL(0,rowCount)`, the default unflat state, empty auxiliaries, and no packed slices; a producer re-declares a single-value flat batch after the reset (recorded resolution: the pinned native `resetForReuse` preserves `isSingleState`, but this Java contract keeps reset shape-independent and requires the flat declaration again, so no hidden flatness survives a batch boundary).

### D9: `ResultSet` becomes the processor-owned grouping, with checked tuple counts

`processor.ResultSet` becomes a concrete closeable shell over ordered `DataChunk`s and a positive multiplicity defaulting to one. Scope-specific tuple count follows the pinned native responsibility (`getNumTuples(dataChunksPosInScope)`): the caller passes the set of chunk positions in scope, the product multiplies exactly those selected chunk-domain sizes and then multiplicity, using checked unsigned-compatible Java `long` arithmetic and rejecting overflow, empty scopes, unknown positions, and duplicates. The no-argument variant is the degenerate full scope. Factorization domains remain separate; tuple counting does not flatten or duplicate vectors.

`resetForReuse()` restores multiplicity to one and resets every present chunk, matching the native reuse intent while additionally clearing Arrow validity tails, all selection forms, and packed-slice metadata. Processor continues to depend only on common; no reverse dependency is introduced.

Alternative considered: move `ResultSet` into common. Rejected because its native owner and existing architecture contract are processor, and common must not depend upward.

### D10: Pool slots retain owners and reuse storage under generation checks

`DataChunkPool` in common and `ResultSetPool` in processor are bounded per-worker/per-pipeline pools, not global caches. A slot owns root buffer owners, the shared state with its reusable scratch, and one generation token. Acquisition advances the token and hands out fresh chunk and vector shells that capture it immutably while sharing the slot's owners, leases, and cached segments (no new native authority per borrow); return retires the token. Every accessor of a saved chunk or vector reference compares its immutable expected generation against the token, so references from an earlier borrow fail with a stale-batch diagnostic even after the slot is reacquired - a reusable active flag cannot provide this, because a reacquisition revalidates saved references. The state is one shared object per slot (it owns the reusable scratch) and checks the active flag instead, which rejects the returned window; reaching batch state except through the borrowed chunk is out of protocol. Access through an earlier `PooledBatch` generation fails on the handle. Cross-thread retain increments the active generation's authority, and a slot cannot be reacquired until all published retains return.

Stable-shape reuse performs no native allocation. Variable buffers grow geometrically (minimum requested capacity, then a checked growth factor) under the governor. Pool policy has a normal retention ceiling; buffers grown beyond it are closed on return and the slot is rebuilt at normal size on a later acquisition. Pool close rejects acquisition, waits only through a bounded diagnostic close path, and reports active generations as leaks rather than blocking indefinitely.

The pools reuse selection buffers and metadata storage as well as data bytes: each state's scratch selection and parked metadata buffer are part of the slot shell, and conversions rewrite a parked representation in place when it fits the target form. The chunk and vector shell objects are deliberately not reused: every acquisition hands out a fresh shell set over the slot's shared owners, leases, and cached segments, because stale-reference rejection is identity-based - a reused shell would be the same object as the live generation and could not reject references saved from earlier borrows. The shells are small short-lived Java objects, so a borrow allocates O(vectors) heap metadata and no native authority. A public lease is independently retainable from existing authority; resettable generation handles stay package-private so callers cannot reopen a closed lease.

Alternative considered: allocate fresh lease and owner objects for every batch. Rejected: repeated batches must perform no native allocation and create no new native authority, so leases and owners stay shared per slot. The fresh per-borrow shell objects required for stale-reference safety (above) are the deliberate exception: heap metadata only, bounded per borrow, with all native storage reused.

### D11: Arrow publication is an explicit boundary wrapper

An `ArrowVectorView` adapter is created only at import/export/result boundaries. For supported fixed-width vectors it retains the exact data and validity Arrow buffers through the sanctioned `PublicationRetain` channel, sets field-node count/null metadata from the vector's declared logical count, and creates the Arrow `FieldVector` wrapper without copying. The data buffer handed to Arrow is the full physical window, so boundary address identity and the zero-copy data path are unchanged. Validity tails: the wrapper slices the parent bitmap zero-copy; when the bits above the declared count in the final shared byte are already zero (every batch declared through a chunk reset, and every tail-respecting producer), publication copies nothing. A contaminated shared tail byte - a slice whose parent rows continue past the exposed count - is rejected deterministically before any retain: repairing it would either copy bytes or mutate the parent's borrowed bytes, and the validity contract already requires zero unused bits above the exposed count. Producers clear the tail with the window-aware `ValueVector.clearPublicationTail` before publishing such a slice. No byte is ever copied. Wrapper close releases only its retained Arrow references and any scratch; transferred result leases remain authoritative. Vector and expression code never allocates a `FieldVector`.

The fixed-width acceptance test records base addresses for Arrow, FFM, Vector API, a Janino-compiled borrow-only function, and the exported Arrow view. It covers nullable/non-nullable data, offset slices, intentionally unaligned slices, empty rows, and non-species-width tails, and requires `INTEROP` copied bytes to stay zero. UTF-8 publication is deferred beyond the fixed-width proof unless Arrow Java can represent the logical slice without offset normalization; internal UTF-8 storage is still Arrow-compatible.

Alternative considered: expose Arrow vectors as the kernel API. Rejected because wrapper allocation and Arrow method dispatch would enter each expression/operator and obscure bounded FFM access.

### D12: Concurrency and cancellation are tested as memory behavior, not a scheduler preview

Stage 05 provides retain/transfer/close primitives and bounded scope cleanup, not the stage-16 task scheduler. Multi-worker tests use finite-timeout executors and queues to prove retain-before-publication, happens-before visibility, one-writer enforcement, concurrent close, sibling cancellation, root-error retention, and allocator return to baseline. Every future scheduler must use these same primitives.

A writable vector admits a single writer token unless the caller explicitly partitions disjoint checked ranges. Tokens gate their holders: opening an overlapping token is rejected, and a closed token rejects every check. Raw setters stay bounds-checked only - a writer without a token is not rejected - so the single-writer rule is a checked discipline between tokens, not setter enforcement; `WritableRegion.checkWrite` is the per-row gate. Read-only views may be retained across threads. Test cleanup cancels siblings, waits with a finite timeout, closes untransferred resources, and publishes no result holder after failure.

### D13: Support metadata changes only for behavior delivered here

The common catalog adds implemented ownership, scope, metrics, layout, validity, auxiliary, state, pool, and Arrow-boundary contracts. Existing `ValueVector`, `SelectionVector`, and `DataChunk` entries become `IMPLEMENTED` for the declared layouts. `processor.ResultSet` becomes `IMPLEMENTED`; scheduling, operators, query results, storage decoders, and `CompiledStage` stay placeholders. Unsupported nested vectors receive a precise common diagnostic and fail before owner creation.

The architecture map records the relocated adapter, new public contracts, and the retained test-only role of `spike`. `support-matrix.json` and `build-manifest.json` are regenerated from code. The manifest's feasibility outcome points at the production common adapter plus spike acceptance tests rather than the removed spike implementation path.

## Risks / Trade-offs

- [Arrow 19 address access still relies on an unsafe-memory implementation detail inside the sanctioned package] → keep it isolated, preserve boundary tests, and reject any use from kernels or generated code through bytecode/source checks.
- [A `MemorySegment` can be saved by caller code after retrieval] → each lease has its own arena, so lease close invalidates saved segments; APIs document that segment authority never exceeds the lease.
- [Scope leak reporting during another failure can hide the root cause] → preserve the root failure and attach cleanup/leak failures as suppressed diagnostics.
- [Pool generation reuse can admit stale-view access] → each acquisition hands out fresh chunk/vector shells carrying an immutable expected generation, and the guard token advances at every return and acquisition; the shared state checks the active flag for the returned window; concurrency tests race return, retain, and reacquire.
- [Saved references to the shared slot state survive a reacquisition] → the state owns the reusable scratch and cannot carry a per-borrow generation; it rejects access in the returned window, and batch state is documented as reachable only through the borrowed chunk.
- [Strict selection validation costs time] → validate at construction/publication boundaries, not once per selected row; hot iteration sees a validated representation.
- [Arrow wrappers may create unavoidable heap metadata] → count wrappers separately, create them only at boundaries, and gate fixed-width acceptance on zero byte copies rather than zero wrapper objects.
- [UTF-8 slices may not be publishable through Arrow Java without offset normalization] → keep bounded Arrow-compatible buffers internally and limit stage acceptance to fixed-width zero-copy; any later normalization is explicit and counted.
- [Off-heap metrics can drift under concurrent failure] → owner state transitions update counters exactly once and tests compare snapshots after all bounded joins complete.
- [Stage 05 contracts may constrain later page-cache owners] → owner backing is internal and auditable; later stages add a factory while preserving the owner/lease state machine, not a compatibility shim.

## Migration Plan

Replace the stage-02 marker interfaces and all current compile-time callers in one change. Move adapter production code from `spike` to `common`, redirect spike tests, update dependency-policy fixtures and manifest generation, then implement processor `ResultSet` against the new common classes. There is no external API or durable format to migrate. Rollback is a source revert; all Arrow allocators and pools are closed by tests before rollback, and no native database artifact is modified.
