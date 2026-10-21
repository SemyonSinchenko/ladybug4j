# vector-memory Specification

## Purpose

Defines the off-heap vector, selection, factorization, ownership, reuse, and observability contracts shared by storage scans, execution operators, generated stages, and client results.

## Requirements

### Requirement: Single native-shaped runtime hierarchy
The runtime SHALL use `ValueVector` as its column and buffer view, `DataChunk` as one batch and row/factorization domain, and `ResultSet` as the grouping of chunks and domains. Generated stages SHALL borrow these views directly, and the system MUST NOT introduce a second owning batch or column hierarchy.

#### Scenario: Pipeline data uses one hierarchy
- **WHEN** a chunk is passed from a source through an operator or generated-stage boundary into a result set
- **THEN** the same vector and chunk hierarchy is used without adapting it into another owning batch or column model

### Requirement: Configurable bounded capacity
Each chunk and vector SHALL have a positive checked capacity, with 2,048 as the compatibility default. Logical counts, selections, slices, and writes MUST remain within capacity, and generated behavior MUST treat capacity as runtime or versioned configuration rather than an unkeyed constant.

#### Scenario: Default and non-default capacities
- **WHEN** equivalent chunks are created with the default capacity and a supported non-default capacity
- **THEN** both enforce their declared bounds and produce equivalent logical behavior

#### Scenario: Capacity arithmetic overflows
- **WHEN** a requested capacity, element width, offset count, or aligned byte size overflows or exceeds the memory limit
- **THEN** allocation is rejected before reserving or accessing memory

### Requirement: Arrow-compatible off-heap layouts
Fixed-width data, nullable validity, UTF-8 offsets and bytes, and internal-ID components SHALL reside in little-endian Arrow-compatible off-heap buffers. Views SHALL carry explicit logical offsets and bounded lengths, support slices and unaligned starts, and allocate no object per row on fixed-width paths.

#### Scenario: Sliced unaligned fixed-width view
- **WHEN** a fixed-width vector is sliced at a valid unaligned byte position and accessed within its logical row range
- **THEN** values and validity are read from the bounded slice in little-endian order without copying its data

#### Scenario: Malformed variable-width offsets
- **WHEN** UTF-8 offsets are non-monotonic, exceed the data buffer, omit the terminal offset, or overflow checked arithmetic
- **THEN** the view is rejected before any out-of-range access

#### Scenario: Empty UTF-8 values
- **WHEN** a vector contains empty and null UTF-8 values with a zero-length data region
- **THEN** offsets and validity distinguish the values without requiring a non-empty data allocation

### Requirement: Arrow validity semantics
Internal validity SHALL use Arrow polarity, where bit `1` is valid. Import of native Ladybug null bits SHALL invert them exactly once, nullable outputs SHALL write validity explicitly, and unused bits beyond the logical capacity or exposed value count MUST be zero.

#### Scenario: Native null-mask import
- **WHEN** native null bits containing null and non-null positions are imported into a vector
- **THEN** each bit is inverted once into the corresponding Arrow-validity bit

#### Scenario: Validity tail publication
- **WHEN** a nullable result whose count is not a multiple of 8 is exposed
- **THEN** every validity bit above the exposed count is zero

### Requirement: First-class selection forms
Selections SHALL preserve contiguous `ALL(start,count)`, ordered unique `INDEXED` positions, and ascending-position `BITMASK` forms. Every position MUST be within the row domain. Conversion between forms SHALL be explicit and measured, and conversion MUST NOT compact column data.

#### Scenario: Equivalent selection forms
- **WHEN** the same ordered positions are represented as `ALL`, `INDEXED`, and `BITMASK` where each form is applicable
- **THEN** iteration yields the same positions in the same order

#### Scenario: Invalid indexed selection
- **WHEN** indexed positions are duplicated, descending, negative, or outside the row domain
- **THEN** the selection is rejected before a consumer accesses vector data

#### Scenario: Selection conversion without compaction
- **WHEN** a selection is converted from bitmask to indexed form
- **THEN** vector data addresses remain unchanged and the conversion metrics record the operation and its metadata cost

### Requirement: One owner and retainable lease model
Every native buffer SHALL have exactly one memory owner and zero or more leases. A lease SHALL be the authority for a bounded `MemorySegment` view and SHALL be independently retainable. Owner and lease close operations MUST be idempotent, and access through a closed lease MUST fail deterministically.

#### Scenario: Owner closes before retained leases
- **WHEN** an owner closes while retained leases remain
- **THEN** new leases are rejected, existing leases remain valid, and physical release occurs only after the final lease closes

#### Scenario: Lease closes before segment access
- **WHEN** a caller accesses a segment previously obtained from a closed lease
- **THEN** the access fails rather than reading released memory

#### Scenario: Concurrent final release
- **WHEN** an owner and its retained leases close concurrently
- **THEN** the allocation is physically released exactly once with no successful lease creation after owner closure

#### Scenario: Retain from an existing lease
- **WHEN** a consumer retains an open lease and closes the original
- **THEN** the retained lease keeps the buffer readable until it closes, and physical release waits for the final outstanding authority

### Requirement: Explicit scope and result transfer
Query, worker, reusable-batch, sink, page-pin, and client-result lifetimes SHALL use the common owner/lease model. Scope closure SHALL diagnose outstanding non-result leases. A result handoff SHALL retain or transfer its buffers independently so query-scope cleanup cannot invalidate the result before explicit result close.

#### Scenario: Query closes after result handoff
- **WHEN** result buffers are transferred and the query scope then closes
- **THEN** the result remains readable until result close and its buffers are released afterwards

#### Scenario: Non-result lease escapes a scope
- **WHEN** a query or worker scope closes with an outstanding non-result lease
- **THEN** closure reports a leak identifying the scope and lease while still performing deterministic cleanup

### Requirement: Borrow-only generated stages
A generated stage SHALL receive validated bounded vector, chunk, and result-set views. It MUST NOT own, close, persist, or retain their leases, buffers, segments, Arrow wrappers, or raw addresses beyond the call.

#### Scenario: Stage invocation preserves ownership
- **WHEN** a generated-stage-shaped function reads and writes borrowed fixed-width views and returns
- **THEN** owner and lease counts are unchanged and the caller remains responsible for their lifetime

### Requirement: Safe cross-thread publication and cancellation
A task SHALL retain every buffer before publication to another thread, and publication SHALL establish a happens-before edge. On failure, timeout, or cancellation, sibling work SHALL be stopped and joined with a finite timeout, untransferred leases and pins SHALL close, local sink state SHALL be discarded, and no partial result SHALL escape.

#### Scenario: Published batch outlives producer scope
- **WHEN** a producer retains and publishes a read-only batch before closing its local lease
- **THEN** a consumer can read it until the consumer lease closes

#### Scenario: Cancellation during multi-worker use
- **WHEN** one worker fails while other workers hold input, output, and scratch leases
- **THEN** siblings stop within the configured timeout, every untransferred lease closes exactly once, and native bytes return to the pre-query baseline

### Requirement: Reusable bounded buffer pools
Per-worker or per-pipeline pools SHALL reuse vector, chunk, result-set, selection, and metadata storage across batches. Growth SHALL be geometric, overflow checked, and admitted by a memory governor. Exceptional oversized buffers SHALL NOT permanently raise the retained pool size beyond policy.

#### Scenario: Repeated same-shape batches
- **WHEN** a worker processes many batches of a stable schema and capacity
- **THEN** native allocation and the retained set of buffers, selections, and metadata shells remain bounded rather than increasing with batch count, and each borrow hands out one fresh shell set per chunk and vector over the reused storage so references saved from earlier borrows keep failing against the advanced acquisition generation

#### Scenario: Growth denied by governor
- **WHEN** geometric growth would exceed the applicable memory limit
- **THEN** acquisition fails deterministically without publishing a partial chunk or leaking the prior allocation

#### Scenario: Exceptional oversized batch returned
- **WHEN** an oversized temporary buffer is returned to a pool
- **THEN** retention policy releases it instead of permanently poisoning the normal high-water pool capacity

### Requirement: Factorization and multiplicity state
Chunk and result state SHALL preserve flat or unflat factorization domains, checked multiplicity, and packed parent/child slice metadata without hidden flattening. Packed offsets MUST begin at zero, be monotonic, contain one terminal entry per parent domain, and end at the selected child count.

#### Scenario: Packed children from multiple parents
- **WHEN** selected parents produce zero or more children in one packed output
- **THEN** parent selection and prefix offsets recover each ordered child slice, including empty slices, without duplicating parent values

#### Scenario: Reuse clears batch-local factorization state
- **WHEN** a chunk or result set is reset for reuse
- **THEN** stale packed slices, counts, multiplicity, and flatness cannot be observed in the next batch

#### Scenario: Multiplicity overflow
- **WHEN** combining factorization-domain counts and multiplicity would overflow the supported count range
- **THEN** tuple-count calculation fails deterministically instead of wrapping

### Requirement: Internal-ID execution layout
Internal IDs SHALL be logically exposed as `(tableId, offset)` and held in named table-ID and offset struct-of-arrays buffers. Import from native AoS bytes SHALL read the native `(offset, tableId)` order explicitly and MUST NOT expose ambiguous positional child buffers.

#### Scenario: Native ID import
- **WHEN** a native ID with offset and table ID in pinned AoS order is imported
- **THEN** the execution view reports the same ID as named table-ID and offset components

### Requirement: Auxiliary and unsupported nested vectors
UTF-8 auxiliary storage SHALL use checked Arrow-compatible offsets and bytes with resettable cursors suitable for reuse. Nested and extension vectors outside this stage SHALL retain explicit contracts but MUST fail with the stable unsupported-feature diagnostic before allocating partial child state.

#### Scenario: UTF-8 auxiliary reset
- **WHEN** a reused UTF-8 vector is reset after a larger prior batch
- **THEN** new offsets start from zero and no stale bytes or offsets become logically visible

#### Scenario: Unsupported nested vector requested
- **WHEN** a caller requests an unsupported nested or extension vector layout
- **THEN** the stable unsupported-feature error is raised before any child owner or buffer is allocated

### Requirement: UTF-8 row range access
A UTF-8 vector SHALL expose each logical row's validated byte offset and byte length to execution callers without materializing a per-row `MemorySegment` slice or copying row bytes.

#### Scenario: Whole-column row access
- **WHEN** a kernel iterates the rows of a UTF-8 vector
- **THEN** it obtains one data segment for the vector and per-row offset and length pairs from the vector's validated offsets, and no per-row segment is created

#### Scenario: Sliced row access
- **WHEN** a UTF-8 vector is sliced
- **THEN** row offsets are translated by the slice base and remain inside the vector's data segment

#### Scenario: Malformed row range
- **WHEN** a caller requests a row outside the vector's logical row range or a non-UTF-8 vector
- **THEN** the offset and length accessors fail before returning bytes

### Requirement: Zero-copy Arrow, FFM, and vector boundary
For supported fixed-width vectors, Arrow views, bounded FFM views, Vector API operations, and generated-stage-shaped access SHALL observe the same physical data and validity buffers. Crossing these boundaries MUST NOT copy data solely for interoperation or create a field vector per expression or operator.

#### Scenario: Fixed-width round trip
- **WHEN** an Arrow-owned nullable fixed-width vector is viewed through FFM, modified with the Vector API, passed through a generated-stage-shaped boundary, and exposed again as Arrow
- **THEN** every boundary observes identical buffer addresses and values and the interop-copy counter remains zero

#### Scenario: Tail and sliced round trip
- **WHEN** the round trip processes a sliced vector with nulls and a final partial SIMD width
- **THEN** loads and stores remain in bounds, values and validity match scalar access, and no boundary copy occurs

### Requirement: Memory and copy instrumentation
The system SHALL expose allocation, resize, retain, release, outstanding-lease, native-byte, high-water, page-pin, segment-view, Arrow-wrapper, batch-reuse, selection-conversion, compaction, and copied-byte metrics. Copy and compaction totals SHALL identify a stable reason.

#### Scenario: Instrumented lifecycle returns to baseline
- **WHEN** a query-shaped workload allocates, grows, reuses, transfers, and closes buffers
- **THEN** counters reconcile retains with releases, report the high-water mark, and return current native bytes and outstanding non-result leases to baseline

#### Scenario: Copy reason is required
- **WHEN** an explicit decode, compaction, interop, spill, or growth copy is recorded
- **THEN** its byte count is attributed to the corresponding stable reason and an unattributed copy cannot be recorded
