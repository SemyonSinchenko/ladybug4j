# JVM Memory Contract

**Status:** early design contract  
**Goal:** Arrow-compatible off-heap batches that can be processed through FFM/Vector API without buffer copies, leaks, use-after-free or per-operator allocation

## 1. Key conclusion

The desired round trip is not:

```text
Arrow vectors → copied Arena arrays → SIMD → copied Arrow vectors
```

It is:

```text
Arrow-compatible buffers (one allocation/owner)
    ↕ borrowed MemorySegment views
Vector API loads/stores the same bytes
    ↕ same buffers
Arrow FieldVector/result view
```

“Arrow → Arena → Arrow” is therefore a **view/lifetime round trip**, not a data conversion. An `Arena` must not free memory owned by an Arrow `BufferAllocator`, and an `ArrowBuf` must not release memory owned by an Arena unless a deliberate foreign-allocation bridge gives it that ownership.

## 2. Ownership roles

Every native buffer has exactly one `MemoryOwner` and zero or more `BufferLease`s.

```java
sealed interface MemoryOwner extends AutoCloseable {
    long bytesReserved();
    boolean isAlive();
}

interface BufferLease extends AutoCloseable {
    MemoryOwner owner();
    MemorySegment segment();       // bounded view
    BufferLease retain();
}
```

Required rules:

1. Owner close is idempotent, marks the owner closed to new leases, releases its root reference, and defers physical release until all child leases close. Scope-close diagnostics report outstanding non-result leases as leaks.
2. A borrowed `MemorySegment` never outlives its lease.
3. Generated stages do not close input/output leases.
4. A batch closes its leases exactly once.
5. A result handed to a client retains its leases independently of the query arena.
6. An asynchronous task retains all buffers it can access before publication to another thread.
7. No raw address is persisted in a generated class or global cache.

## 3. Supported ownership modes

### 3.1 Arrow-owned (recommended first implementation)

A scoped Arrow `BufferAllocator` allocates `ArrowBuf`s. `ColumnView` creates bounded FFM views over their addresses for the duration of a retained Arrow buffer lease. Arrow's reference count is authoritative.

Advantages:

- natural construction of Arrow Java vectors;
- allocator limits/accounting and existing Arrow ecosystem support;
- no custom deallocator bridge initially.

Risks:

- the exact public API for obtaining an FFM segment varies by Arrow/JDK version;
- creating an unbounded segment from a raw address is unsafe;
- ArrowBuf/NIO wrappers can create Java objects even when bytes are zero-copy.

The feasibility phase must pin one Arrow version and implement this in one adapter module. Kernels must not depend directly on `ArrowBuf.memoryAddress()` or internal Netty APIs.

### 3.2 Arena-owned (experimental)

An FFM `Arena` allocates aligned native segments. Arrow exposure requires an adapter that wraps the same address and delegates final release to the arena/owner without double-free.

Use only if the chosen Arrow memory API supports a documented foreign buffer ownership hook. Otherwise Arena-owned memory may be used internally but conversion to ordinary Arrow Java can require a copy, violating the result-path goal.

### 3.3 Mapped/storage-owned

Read-only mapped native pages are owned by a mapping scope. Decoders can borrow them, but writable result vectors must not alias compressed/native database pages. An uncompressed, layout-identical fixed-width page may be exposed zero-copy only when:

- byte order and alignment match;
- validity representation matches or has a separate adapted bitmap;
- the page is pinned for the full batch/result lifetime;
- MVCC/checkpoint cannot replace the observed page under the lease.

This should be an optimization after the decoded path is correct.

## 4. Batch representation

`Batch` is the conceptual collection of `ColumnView`s plus one logical selection. In the normative native-shaped OpenSpec runtime, `ValueVector` supplies the `ColumnView` role, `DataChunk` is the batch/row domain, and `ResultSet` groups chunks and factorization domains; there is no second owning `Batch` hierarchy.

For each column, the view may contain:

- validity bitmap;
- fixed-width data;
- variable-width offsets;
- variable-width data;
- child views for nested values.

All offsets and lengths are checked when constructing the view. Generated code receives only validated views.

### 4.1 Validity polarity

Arrow validity bit `1` means valid. Native Ladybug's in-memory null mask bit `1` means null. The JVM internal contract adopts **Arrow validity polarity** to avoid inversion at every public boundary.

Native scan decoders invert Ladybug null bits once while producing a batch. Codegen uses:

```text
active lanes = input selection ∧ all required validity masks ∧ predicate mask
```

A nullable output writes validity explicitly. Unused tail bits are zeroed before exposing a result to Arrow consumers.

### 4.2 Selection forms

```text
ALL(start, count)        contiguous range
INDEXED(int positions[]) sparse ordered positions
BITMASK(bits)            dense active-lane bitmap
```

A stage may switch representation based on density, but ownership remains in the batch scratch scope. No operator copies data merely to make selection contiguous unless a measured compaction barrier requests it.

## 5. Arena hierarchy

Suggested lifetimes:

```text
DatabaseOwner / root Arrow allocator
├── page-cache owners                         database lifetime
├── prepared-plan metadata                    prepared statement lifetime
├── QueryScope                                one execution
│   ├── worker scratch scopes                 one worker/execution
│   ├── reusable input/output batch leases    recycled during execution
│   └── sink owners                           until sink finalize/result handoff
└── ClientResultOwner                         until its stream and every taken batch close
```

Do not allocate each batch in a new confined Arena if batches cross worker threads. Use a shared owner or transfer-safe leases. Confined arenas are appropriate only for thread-local scratch that never escapes.

Closing `QueryScope` must fail tests if any non-result lease escaped. Client results must be independently closeable and should also have a `Cleaner` safety net that logs a leak; the cleaner is not the normal release mechanism.

## 6. Arrow–FFM–Arrow round trip

### 6.1 Input

1. Retain the source `ArrowBuf`s.
2. Validate buffer sizes against field type, offsets and row count.
3. Create bounded read-only/read-write `MemorySegment` views.
4. Build `ColumnView` without allocating data buffers.
5. Record the leases in the batch.

### 6.2 Kernel execution

- `ByteVector`/`IntVector`/`LongVector` loads and stores target segments directly with fixed byte order.
- Null/selection masks are loaded as words or vectors.
- Tail masks prevent out-of-bounds access.
- Variable-width data is borrowed; output allocation follows an explicit sizing contract.

### 6.3 Output

1. The output batch already owns Arrow-compatible validity/data/offset buffers.
2. Set logical value count and null count metadata.
3. Construct or reset an Arrow `FieldVector` to refer to those buffers through the sanctioned adapter.
4. Transfer/retain the buffer owner into `QueryResult`.
5. Close transient vector wrapper objects without releasing the transferred buffers.

At no step are data bytes copied solely because control crosses Arrow/FFM/Vector API.

## 7. Allocation model and costs

For a fixed-width nullable column of width `w` and capacity `N`:

```text
data bytes      = align(N * w)
validity bytes  = align(ceil(N / 8))
selection index = optional N * 4
```

At Ladybug's default `N=2048`:

| Type | Data | Validity | Indexed selection (if used) |
|---|---:|---:|---:|
| boolean bit-packed | 256 B | 256 B | 8 KiB |
| int32/float | 8 KiB | 256 B | 8 KiB |
| int64/double/internal offset | 16 KiB | 256 B | 8 KiB |
| `(offset, tableId)` internal ID | 32 KiB if stored as two longs/AoS; preferably two 16 KiB child buffers | 256 B | 8 KiB |

The byte cost is modest; allocation frequency is the danger. At one million batches, even “only” one data and one validity allocation per projected column means millions of native allocations and wrapper objects. Therefore:

- allocate a bounded pool of batch buffer sets per worker/pipeline;
- reset row counts, validity and variable-length cursors for reuse;
- grow geometrically and retain high-water capacity subject to query/global limits;
- release oversized exceptional buffers instead of permanently poisoning the pool;
- allocate no per-row objects on fixed-width paths.

### 7.1 Metadata/GC overhead

Off-heap data does not eliminate GC. Potential heap objects include:

- `FieldVector`, `ArrowBuf` and reference-manager wrappers;
- `MemorySegment` views;
- `ColumnView`, `Batch`, selection and lease objects;
- generated class metadata and class loaders;
- futures/tasks and local sink state.

The contract aims for O(columns + pipeline states) live heap objects per worker, not O(rows) and preferably not O(batches). Reuse `Batch`/`ColumnView` shells where safe. Never cache per-query generated class loaders indefinitely; use a bounded cache with unloadable entries.

No portable byte count can be promised for Java object headers. Measure with JFR/JMH and native-memory tracking on the pinned JDK.

### 7.2 Arena allocation cost

Arena allocation is generally cheaper than one Java object per value but is not free: alignment, bounds bookkeeping, zeroing policy and cleanup actions remain. Shared arenas can add synchronization. The performance plan shall compare:

- Arrow allocator allocation/reuse;
- Arena allocation/reuse;
- segment-view creation per batch versus cached views;
- zeroed versus overwritten buffers;
- shared versus confined scratch scopes.

## 8. Variable-width and nested output

Strings/lists cannot always be produced in one fixed buffer. Kernels use one of:

1. **borrow/slice:** output references existing offsets/data when semantics permit;
2. **two pass:** first compute validity and byte/element lengths, prefix-sum offsets, allocate once, then fill;
3. **builder island:** append through a pooled variable-width builder, then publish buffers;
4. **dictionary result:** preserve/construct dictionary encoding when the consuming contract supports it.

A scalar island may write offsets/data while later SIMD blocks continue on fixed-width columns in the same batch. It does not force all columns through Arrow object APIs.

## 9. Alignment and byte order

- Database/WAL compatibility uses little-endian native fields.
- Arrow fixed-width buffers follow Arrow's specified little-endian representation.
- Allocate data to at least 64-byte alignment when practical; kernels must still support unaligned starts.
- Every vector load uses `index + species.length() <= logicalLength` or a tail mask.
- Offsets are validated as monotonic and within data buffer bounds.
- Slices carry a logical base offset; generated code must not assume buffer address starts at row zero.

## 10. Concurrency contract

- A writable output buffer has one worker at a time unless columns/ranges are explicitly partitioned.
- Read-only input can be shared with retained leases.
- Publishing a batch to another thread establishes a happens-before edge through the scheduler queue/state.
- A stage does not retain a batch after `run` returns unless its operator contract is a materializing sink and it first retains the lease.
- Page-cache pins and Arrow reference counts are never protected only by reachability.

## 11. Failure and cancellation

Generated stages may throw for semantic errors (overflow, invalid cast, UDF exception) or cancellation. The runtime uses structured cleanup:

```java
try (BatchLease in = source.next(); BatchLease out = pool.acquire()) {
    stage.run(in.batch(), out.batch(), context);
    consumer.accept(out.transfer());
}
```

On failure:

- all untransferred leases close;
- sink local state rolls back/discards uncommitted buffers;
- query scope closes;
- database/page-cache owners remain valid;
- no result wrapper references query-scope memory.

## 12. Prohibited patterns

- `MemorySegment.ofAddress(address)` without a bounded lifetime adapter;
- making both Arrow and Arena believe they own/free the same address;
- `FieldVector` allocation inside each expression operator;
- copying a whole batch to obtain a dense selection without a cost-model decision;
- relying on `Cleaner`/finalization for normal native release;
- storing `MemorySegment`, `ArrowBuf` or raw addresses in the global compiled-stage cache;
- closing an allocator while result vectors remain visible;
- silent allocator fallback from off-heap to heap arrays.

## 13. Instrumentation and acceptance tests

Expose per query/pipeline:

- native bytes reserved/committed/high-water;
- buffer allocation, resize, retain and release counts;
- bytes copied by reason (`decode`, `compact`, `interop`, `spill`);
- segment-view and Arrow-wrapper counts;
- batches reused versus allocated;
- leaked leases/arenas/ArrowBuf references;
- GC allocations and pauses.

The fixed-width round-trip proof passes only if:

1. input/output data addresses remain identical across their Arrow and kernel views;
2. no data-copy counter increments at stage boundaries;
3. allocator bytes return to baseline after result close;
4. use-after-close is detected in tests;
5. execution works under multiple workers and cancellation;
6. scalar and SIMD results match for offset slices, nulls and tails.

## 14. Open API decision

Before implementation, select a concrete JDK and Arrow Java release and write a 200-line spike that demonstrates the sanctioned ownership bridge. If Arrow Java cannot safely wrap Arena-owned memory without copying, choose Arrow-owned mode and use Arena only for non-Arrow scratch/mapped regions. The architecture must not depend on an unsupported internal API merely to preserve the phrase “Arena-owned.”
