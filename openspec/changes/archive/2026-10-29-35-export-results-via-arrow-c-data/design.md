# Design

## Context

See `proposal.md` for the motivation. The facts below shape the approach.

- A `QueryResult` owns a `CollectedTable` (`processor`): one `RowBuffer` per worker, each an
  off-heap struct-of-arrays table. Its column forms are:
  - fixed-width values (`INT64` 8 bytes, `INT32`/`DATE` 4 bytes);
  - `BOOL` as one byte per value, not Arrow bits;
  - `STRING` as Arrow-layout **int64** offsets plus bytes;
  - `INTERNAL_ID` as a table-ID array plus an offset array, both int64;
  - an Arrow-polarity validity bitmap per column.
  Buffers are zeroed on allocation and growth, and only appended rows set validity bits, so bits
  past the row count are zero. The rows are already flat: the result collector flattens
  factorized tuples and counts the copy as `CopyReason.RESULT`. No dictionary string ever reaches a
  result, because the collector copies the string bytes.
- Every buffer is an `ArrowBuf` under a `MemoryOwner`. `MemoryOwner.retainForPublication()`
  returns a `PublicationRetain`, the one sanctioned way to get an Arrow reference out of the memory
  layer. A live publication retain defers the owner's physical release and its governor
  accounting. `ArrowVectorView` (`common.vector`) is the existing zero-copy wrapper. It does not
  support UTF-8 or internal IDs, and it refuses any copy.
- The result's bytes sit in a `CLIENT_RESULTS` holder `result <executionId>`, and
  `QueryResult.close()` returns them. A result scope is standalone, not a child of the database
  scope, so `Database.close()` does not free result buffers. It only reports their holders as
  leaks through `MemoryManager.close()`.
- `arrow-c-data` 19.0.0 bundles `arrow_cdata_jni/x86_64/libarrow_cdata_jni.so`, which needs only
  glibc 2.14 symbols. Its JNI release path attaches an unattached calling thread to the JVM
  (the library contains the message "Failed to attach the current thread to a Java VM").
  Loading a JNI library on JDK 25 needs `--enable-native-access`, as `storage` and `benchmark`
  tests already pass for FFM.
- The `arrow-memory-core` 19.0.0 jar contains `ForeignAllocation` and
  `BufferAllocator.wrapForeignAllocation`. They wrap memory that Arrow does not free and call
  `release0()` when the last reference drops.
- Native `v0.21.1` exports `STRING` as `utf8`. The maintainer accepted `large_utf8` for Ladybug4j
  so string offsets stay zero-copy. The contract's `Types.ArrowFormat` keeps recording native's
  format. The export mapping is a separate fact owned by `main`, so no contract file changes.

## Goals / Non-Goals

**Goals:**
- One export path for query results and session tables, built on Arrow Java's
  `Data.exportArrayStream`.
- An exact release signal for every exported buffer, so `CLIENT_RESULTS` bytes drop exactly when
  the last consumer reference goes.
- Zero-copy buffers for every type except `BOOL`.

**Non-Goals:**
- No parameter import: the binder still rejects parameters, so a non-zero parameter address stays
  the `LBJ-main-client-parameters` placeholder.
- No Python code (change 36). The foreign-thread and GC-driven release stress cases that need
  pyarrow are owned by change 36. This change covers them from Java and from a native thread
  through FFM.
- No change to `RowBuffer` layouts.

## Decisions

### D1. Dependency and JVM flags

- Add `arrow-c-data = 19.0.0` to `gradle/libs.versions.toml` as an `implementation` dependency of
  `:main` only, and regenerate the `main` lockfile.
- `:main` tests and the `application` default JVM arguments add
  `--enable-native-access=ALL-UNNAMED`. The JMH task of `:main` adds it too if a benchmark touches
  export.
- The first export loads the JNI library. A load failure maps to `LBJ-client-internal` with the
  loader's message, before the stream is touched.

### D2. Release signal: foreign-allocation views over publication retains

Arrow Java's array exporter keeps its own references on the buffers it exports and drops them in
the array's `release`. It offers no user hook. So every exported buffer is a **view**:

- `PublicationRetain` gains one audited method,
  `exportView(BufferAllocator allocator, long offset, long length, Runnable onRelease)`.
- It returns an `ArrowBuf` created by `allocator.wrapForeignAllocation` over
  `[offset, offset + length)` of the retained buffer, after a bounds check.
- The `ForeignAllocation.release0()` only calls `onRelease`. It never frees memory, so Arrow and an
  arena never both believe they own the bytes.
- The address is computed inside `common.memory` and never leaves it.

Arrow's reference count on the view is authoritative. When the root that loaded a batch and the
exporter have both dropped their references, `release0` fires once, on whichever thread dropped
the last one. That thread may be an unattached native thread, which the JNI layer attached.

**Alternatives:**
- Slice the publication-retained `ArrowBuf` directly. Rejected: the exporter's references share
  the owner's ledger, and nothing tells Ladybug4j when they drop.
- Track child-allocator byte counts. Rejected: Arrow accounts a shared ledger only to its owning
  allocator, so the count does not fall when the exporter releases.
- Write an FFM exporter. Rejected: it is a non-goal of the proposal.

### D3. `ExportedResult` lifetime

One `ExportedResult` (package-private, `main.client`) per export holds the following:

- the closeable source: the `QueryResult` for a handle, or the table owner for a session table
  (D7);
- one publication retain per exported owner buffer, taken once at export start;
- the export's own `MemoryGovernor`, scope, and owners (D5);
- an `AtomicLong` count of live tokens, plus a `volatile boolean cancelled`.

The tokens are one for the stream, plus one per live view. Each `exportView` increments the count
before it returns the view, and each `onRelease` decrements it. The `ArrowReader.close()` that the
stream release triggers drops the stream token. The transition to zero happens exactly once, and
the thread that makes it closes the following, in order: the views' publication retains, the
export's owners, scope, and governor, and then the source. It never waits on a lock that is held
across execution or I/O. The owner and scope monitors are held only for bounded bookkeeping. A
close failure in a callback cannot propagate to the consumer, so it is recorded in the database's
memory metrics as a release failure and logged once. It is never rethrown.

### D4. Batches and buffers

- The `ArrowReader` subclass `ResultStreamReader` walks the worker tables in order. It cuts each
  one into batches of at most `EXPORT_BATCH_ROWS = 65,536` rows, a multiple of 64, and a batch never
  spans two worker tables. Every batch therefore starts at a byte-aligned validity bit and an
  8-byte-aligned value offset, which Arrow Java needs because it always exports with offset 0.
- For every batch, it creates views and loads them through one reused `VectorSchemaRoot` and one
  `VectorLoader`. The `ArrowRecordBatch` is closed after the load. Per-batch heap allocation is a
  constant per column: the views, the field nodes, and the record batch. There is no native
  allocation.
- Buffers per column:

  | Logical type | Arrow | Buffers (all views) |
  |---|---|---|
  | `INT64` | `int64` | validity `[s/8, ⌈(s+n)/8⌉)`, values `[8s, 8(s+n))` |
  | `INT32`, `DATE` | `int32`, `date32` | validity, values `[4s, 4(s+n))` |
  | `BOOL` | `bool` | validity, the packed bitmap of D5 sliced like validity |
  | `STRING` | `large_utf8` | validity, offsets `[8s, 8(s+n+1))`, bytes `[0, offsets[s+n])` |
  | `INTERNAL_ID` | `struct<offset, table>` | struct validity; per child an all-valid bitmap of D5, and values from the offset and table-ID arrays |

- String offsets stay absolute. The first offset of a batch is generally non-zero, which the Arrow
  format allows. A test pins that Arrow Java's importer reads such a batch correctly.
- The null count comes from a word-at-a-time popcount over the batch's validity range.
- The mapping is one exhaustive switch over `LogicalTypeId`. Every type without a row in the table
  throws the new placeholder `LBJ-main-arrow-export-type` before anything is allocated or written.
- `cancelled` is checked once per `loadNextBatch`. When it is set, the reader throws an
  `IOException` whose message starts with `LBJ-processor-execution-cancelled`. Arrow Java's stream
  exporter turns that into the `get_next` error code and `get_last_error` text. A task verifies
  that behavior.

### D5. Export-owned bytes and the one copy

At export start, a `MemoryGovernor.child(memory, CLIENT_RESULTS, "export <id>", queryLimit, 0,
metrics)` and a `RESULT` scope own every buffer the export allocates:

- for each `BOOL` column of each worker table, one bitmap of `⌈rows/8⌉` bytes, packed
  word-at-a-time and counted once as `CopyReason.INTEROP`;
- for each worker table with an `INTERNAL_ID` column, one all-valid bitmap that every ID column's
  `offset` and `table` children share. The children are non-nullable, but Arrow Java's loader
  needs a validity buffer for each `BigIntVector`. It writes constant bits, so it is not a copy of
  result data and is not counted as one;
- for session tables, every column buffer (D7).

The export's copies are counted in its own `MemoryMetrics`. When the export is handed to the
consumer (`ExportedResult.commit`), they are added to the database's `MemoryManager`, whose memory
status reports `export_interop_copy_bytes` and `export_copied_bytes`; an export that fails before
the consumer gets the stream reports nothing, so a lost race between two exports of one handle
counts no copy.

A denied reservation fails the export with the managed memory error before the stream is touched.
The `export <id>` holder closes when its bytes return, at the zero transition of D3.

### D6. Handle states and exporting

- `ClientSession.State` gains `EXPORTED`. `exportStream` validates a non-zero address, resolves the
  handle, and builds the `ExportedResult` with the result still owned by the entry. It then CASes
  `SUCCEEDED → EXPORTED` and only then calls `Data.exportArrayStream(exportAllocator, reader,
  ArrowArrayStream.wrap(address))`.
- A failure before or during that call closes the partial export, moves the state back to
  `SUCCEEDED`, and leaves the address untouched. Arrow writes the struct last.
- Any other state fails with `LBJ-client-invalid-state`.
- `closeResult` and session close on an `EXPORTED` entry remove the entry and close its connection.
  They do not close the `QueryResult`, which the export owns from the CAS onwards.
- `cancel` on `EXPORTED` sets `ExportedResult.cancelled` and returns.
- `ArrowArrayStream.wrap` creates a temporary Java wrapper that is not stored anywhere, so no
  consumer address survives the call.

### D7. Session tables through the same path

`ClientTable` stays the internal heap builder and becomes package-private. Its public
`MainContracts` entry is removed. After that change the public methods are:

- `catalog(long streamAddress)`;
- `completions(String text, int cursor, long streamAddress)`;
- `explain(String query, int mode, long streamAddress)`;
- `profile(long handle, long streamAddress)`;
- `memoryStatus(long streamAddress)`.

Each method builds its table as before. `TableExport` then writes the table into Arrow-layout
owners under the export governor of D5:

- `INT64` values;
- `BOOL` bits;
- `STRING` int64 offsets plus bytes;
- validity for every column, with zeroed tails.

The method exports those owners as one source through the same reader. The table owner is the
source that D3 closes. The memory-status table is read before its own export reserves anything,
so it never lists itself.

### D8. Database close with live exports

`MemoryManager.Holder` gains `markLiveExport()`. `MemoryManager.close()` leaves marked holders out
of its leak list, and releases after close are already accepted. `ExportedResult` marks the result
holder and its `export <id>` holder when the CAS of D6 succeeds. Result scopes do not belong to the
database, and the allocators belong to the process (D9), so exported buffers stay readable after
`Database.close()`. `Database.close()` itself needs no change. The spec delta for `common/memory-manager` records the change to the leak rule.

### D9. Export allocator

Exported views and Arrow's C structs and private data come from one process-wide allocator,
`ArrowExport.allocator()`. It is a `RootAllocator` of its own, like the one in `VectorAllocators`.
Foreign-allocation views do not need the root of the buffers they view. Its size is unlimited
because `MemoryManager` is the budget authority. It is process-wide because exports may
outlive their session and their database. The JVM is the only bound, and the JVM must outlive live
exports. Tests assert that its allocated bytes return to their value before the export once
everything is released. Per-export child allocators are not used: the exporter frees its private
structs after it closes the buffers, so no callback could close such an allocator safely.

### D10. Support matrix

`ArrowExport` owns the mapping table of D4. `SupportMatrix` adds an `arrowExport` object to each
type row, with the fields `level` (`A0`), `format`, and `copy` (`ZERO_COPY` or `INTEROP`).
Unmapped types get `null`. Further changes:

- add `MainContracts` entries for the export (`supported`) and the type placeholder
  `LBJ-main-arrow-export-type`;
- withdraw `LBJ-main-client-export`;
- regenerate `support-matrix.json`.

## Risks / Trade-offs

- [`large_utf8` differs from native's `utf8`] → The maintainer accepted it. The spec states the
  difference, and change 36's Python layer may cast where it needs native's schema.
- [The JNI release path might not attach threads, or might attach and never detach] → Task 4.3
  calls release from a `pthread_create` thread through FFM. The thread's start routine is the
  release function pointer, which is ABI-compatible on x86-64 System V. The task also checks that
  the thread ends detached. If either check fails, stop and fall back to the proposal's one
  attached release thread, which needs a design revision.
- [Callback-time close failures cannot be reported to the consumer] → They are counted and logged,
  and the leak tests assert zero failures.
- [Export metadata in the Arrow allocator is not counted in `MemoryManager`] → It is a constant per
  live batch per column, and tests bound it by asserting the allocator returns to its baseline.
- [Absolute string offsets with a non-zero start may surprise an importer] → They are pinned by an
  Arrow Java import test here and by pyarrow in change 36. If an importer rejects them, the fallback
  rebases offsets per batch as a counted copy, which would need a spec change.
- [The process-wide export allocator is global state] → It owns no data or lifetime decisions,
  only Arrow's bookkeeping. This matches the existing process root in `VectorAllocators`.
