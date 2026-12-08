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
Each chunk and vector SHALL have a positive checked capacity, with 2,048 as the compatibility default. The execution vector capacity SHALL be an execution parameter of the execution options, a power of two in [1,024, 65,536] whose default is the contract constant `Limits.DEFAULT_VECTOR_CAPACITY` (2,048); it is not a user setting, and only benchmarks and tests set it. Main code MUST read the capacity from the execution options or from the capacity of the chunk it is given, never from the contract constant directly, outside the options default. Storage decode windows and format windows (the chunked-node-group capacity, committed version vectors, CSR header windows) SHALL stay independent of it. Logical counts, selections, slices, and writes MUST remain within capacity, and generated behavior MUST treat capacity as runtime or versioned configuration rather than an unkeyed constant.

#### Scenario: Default and non-default capacities
- **WHEN** equivalent chunks are created with the default capacity and a supported non-default capacity
- **THEN** both enforce their declared bounds and produce equivalent logical behavior

#### Scenario: Capacity arithmetic overflows
- **WHEN** a requested capacity, element width, offset count, or aligned byte size overflows or exceeds the memory limit
- **THEN** allocation is rejected before reserving or accessing memory

#### Scenario: The capacity comes from the execution options
- **WHEN** the main sources are scanned for reads of `Limits.DEFAULT_VECTOR_CAPACITY`
- **THEN** only the execution options' default and the native release geometry text read it

#### Scenario: Scans at a non-default capacity
- **WHEN** a fixture node table and a relationship expansion are scanned with output chunks of 1,024, 2,048, 4,096 and 16,384 rows, including a node range aligned to the chunked-node-group capacity but not to the larger capacities
- **THEN** every scan returns the same rows, and no batch exceeds its chunk's capacity

#### Scenario: Suites at the measured capacities
- **WHEN** the capacity test task runs the graph, processor, codegen and main suites with the default capacity set to 1,024 and to 16,384
- **THEN** every test passes, and a test that depends on the default capacity pins it explicitly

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
Every native buffer SHALL have exactly one memory owner and zero or more leases. A lease SHALL be the authority for a bounded `MemorySegment` view and SHALL be independently retainable. Owners and leases SHALL be logical authorities: owner and lease close operations MUST be idempotent, access through a closed lease MUST fail deterministically, bytes SHALL be accounted by pool, and leaks SHALL be reported. Physical release SHALL happen after the final authority closes: at once for an owner in the owner or checked-lease lifetime mode, at the end of the execution for a member of an execution region, and when its epoch closes for a member of a result-stream region.

#### Scenario: Owner closes before retained leases
- **WHEN** an owner closes while retained leases remain
- **THEN** new leases are rejected, existing leases remain valid, and physical release occurs only after the final lease closes

#### Scenario: Lease closes before segment access
- **WHEN** a caller requests a segment, slice, or retain through a lease that has closed
- **THEN** the request fails deterministically, and a segment obtained earlier from that lease never reads released memory in any lifetime mode

#### Scenario: Concurrent final release
- **WHEN** an owner and its retained leases close concurrently
- **THEN** the allocation is physically released exactly once with no successful lease creation after owner closure

#### Scenario: Retain from an existing lease
- **WHEN** a consumer retains an open lease and closes the original
- **THEN** the retained lease keeps the buffer readable until it closes, and physical release waits for the final outstanding authority

#### Scenario: Region member released at execution end
- **WHEN** an execution-region member's owner and every lease on it close while the execution continues
- **THEN** new leases are rejected, the member's bytes stay allocated, reserved and never handed out again, and they are physically released when the execution ends

#### Scenario: Result-stream member released at epoch close
- **WHEN** a result-stream member's owner, every lease and every publication retain on it close while its epoch stays open
- **THEN** new leases are rejected, the member's bytes stay allocated, reserved and never handed out again, and they are physically released when its epoch closes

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
UTF-8 auxiliary storage SHALL use checked Arrow-compatible offsets and bytes with resettable cursors suitable for reuse. Nested and extension vectors not yet implemented SHALL retain explicit contracts but MUST fail with the stable unsupported-feature diagnostic before allocating partial child state.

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
For supported fixed-width vectors, Arrow views, bounded FFM views, Vector API operations, and generated-stage-shaped access SHALL observe the same physical data and validity buffers. Crossing these boundaries MUST NOT copy data solely for interoperation or create a field vector per expression or operator, except for the counted client-export conversions that main/arrow-export names.

#### Scenario: Fixed-width round trip
- **WHEN** an Arrow-owned nullable fixed-width vector is viewed through FFM, modified with the Vector API, passed through a generated-stage-shaped boundary, and exposed again as Arrow
- **THEN** every boundary observes identical buffer addresses and values and the interop-copy counter remains zero

#### Scenario: Tail and sliced round trip
- **WHEN** the round trip processes a sliced vector with nulls and a final partial SIMD width
- **THEN** loads and stores remain in bounds, values and validity match scalar access, and no boundary copy occurs

#### Scenario: Interval export conversion is the named exception
- **WHEN** an INTERVAL column crosses the client Arrow export
- **THEN** its values are converted under the interval copy reason of main/arrow-export, and internal Arrow, FFM and generated-stage access to the vector still observes the same 16 bytes per value

### Requirement: Memory and copy instrumentation
The system SHALL expose allocation, resize, retain, release, outstanding-lease, native-byte, high-water, page-pin, segment-view, arena-creation, arena-close, Arrow-wrapper, batch-reuse, selection-conversion, compaction, and copied-byte metrics. Copy and compaction totals SHALL identify a stable reason. Execution regions SHALL add region chunks, region bytes, closed-but-unreleased bytes with their high-water, fallbacks to owner arenas by reason, and arena creations and closes per execution.

#### Scenario: Instrumented lifecycle returns to baseline
- **WHEN** a query-shaped workload allocates, grows, reuses, transfers, and closes buffers
- **THEN** counters reconcile retains with releases and arena creations with arena closes, report the high-water mark, and return current native bytes and outstanding non-result leases to baseline

#### Scenario: Copy reason is required
- **WHEN** an explicit decode, compaction, interop, spill, or growth copy is recorded
- **THEN** its byte count is attributed to the corresponding stable reason and an unattributed copy cannot be recorded

#### Scenario: Region counters reconcile
- **WHEN** a query-shaped workload runs with execution regions and ends
- **THEN** the execution reports one execution-arena creation and close, every region chunk is released, closed-but-unreleased bytes return to zero, and every fallback carries its reason

### Requirement: Owner-level segment lifetime
In the owner lifetime mode, each owner SHALL create at most one segment scope for its allocation, and leases SHALL share it. In a region mode, a region's members SHALL share the region's segment scope instead: one per execution in the execution-region mode, closed at the end of the execution; one per epoch in the result-stream region mode. A region's scope SHALL close before the Arrow references of its chunks are dropped. Creating or closing a lease MUST NOT create or close a segment scope. The owner's segment scope SHALL close at physical release, before the final Arrow reference is dropped.

#### Scenario: Leases share one segment scope
- **WHEN** an owner hands out, retains, and closes many leases in the owner mode
- **THEN** the arena-creation counter increases by at most one for that owner and lease close performs no arena close

#### Scenario: Saved segment after physical release
- **WHEN** a caller saves a segment from a lease and uses it after the owner and every lease have closed
- **THEN** the access fails because the owner's segment scope closed before the memory was released

#### Scenario: Saved segment while other authority remains
- **WHEN** a caller saves a segment from a lease, closes that lease, and uses the segment while another lease keeps the allocation alive
- **THEN** the access reads the still-allocated bytes in the owner and region modes; it is a contract violation that the checked-lifetime mode detects

#### Scenario: Saved region segment after execution end
- **WHEN** a caller saves the segment of an execution-region member and uses it after the execution has ended
- **THEN** the access fails deterministically because the execution's segment scope closed before the region's memory was released

### Requirement: Checked-lifetime mode
A per-execution checked-lifetime mode SHALL give each lease its own segment scope that closes when the lease closes, so a segment used after its lease closes fails immediately. The mode SHALL be selected explicitly per execution, never through global state, SHALL use no region, and SHALL produce the same results as the owner and region modes for protocol-respecting code.

#### Scenario: Saved segment misuse detected
- **WHEN** checked-lifetime mode is enabled and a caller uses a segment after closing the lease it came from, while another lease keeps the allocation alive
- **THEN** the access fails deterministically

#### Scenario: Modes agree on correct code
- **WHEN** the ownership, race, leak, pool, cancellation, and allocation-budget suites run in the owner, checked-lease, execution-region, and result-stream region modes
- **THEN** every result, diagnostic, and counter other than arena and region counts is identical

### Requirement: Lock-light memory admission
Small allocations SHALL be admitted without a process-wide monitor, by drawing on bounded per-worker credit reserved from an atomically updated global budget. Unused credit SHALL count against the hard limit, SHALL be bounded per worker, and SHALL return to the budget when the worker closes or a denial would otherwise occur. The global budget of a worker's credit SHALL be its query governor, which in turn reserves from the database budget, so the database budget is reached only when credit is refilled or returned.

#### Scenario: Hard limit holds under concurrency
- **WHEN** many workers concurrently allocate and release buffers near the limit
- **THEN** outstanding bytes, including unused credit, never exceed the limit at any observed instant

#### Scenario: Denial after reclaiming own credit
- **WHEN** a worker's request exceeds its credit and the global budget cannot supply a new credit chunk
- **THEN** the worker returns its unused credit, retries the exact request once, and on failure raises the deterministic limit error reporting credit still held by other workers

#### Scenario: Exact accounting at scope close
- **WHEN** every worker and scope of an execution has closed, including after failure or cancellation
- **THEN** current, reserved, and credit bytes are zero and the governor's totals reconcile with the per-owner allocations

#### Scenario: Credit held under the database budget
- **WHEN** workers of two queries hold unused credit
- **THEN** that credit counts against both its query's limit and the database budget's `EXECUTION` usage, and returns to both when the workers close

### Requirement: Admission reserves the allocator's rounded capacity
Before allocating a buffer, admission SHALL reserve exactly the capacity that the serving allocator's rounding policy returns for the request: the next power of two below the allocator's chunk size, and the requested size at or above it. The allocation SHALL fail deterministically when the buffer's capacity differs from the reservation, and that failure SHALL NOT occur for any request size the allocator serves.

#### Scenario: Request above the chunk size
- **WHEN** an owner allocates 24,250,000 bytes from an allocator whose chunk size is 16 MiB
- **THEN** admission reserves 24,250,000 bytes, the allocation succeeds, and the governor's current bytes equal the buffer's capacity

#### Scenario: Request below the chunk size
- **WHEN** an owner allocates 3 bytes
- **THEN** admission reserves 4 bytes and the buffer's capacity is 4

#### Scenario: Sizes around the boundary
- **WHEN** owners allocate 2^24−1, 2^24 and 2^24+1 bytes and then close
- **THEN** each reservation equals its buffer's capacity (2^24, 2^24 and 2^24+1), and the governor's current bytes return to zero

### Requirement: Constant-time scope registration
Registering or unregistering an owner or lease in a scope SHALL take constant time independent of the number of residents. Leak diagnostics at scope close SHALL still identify every outstanding resident.

#### Scenario: Many residents
- **WHEN** a scope holds tens of thousands of residents and they unregister in arbitrary order
- **THEN** total unregistration work grows linearly with the number of residents rather than quadratically

#### Scenario: Leak report unchanged
- **WHEN** a scope closes with outstanding non-result leases
- **THEN** the leak report identifies the same scope and leases as before the registration change

### Requirement: In-place selection writer
A chunk's batch state SHALL provide a selection writer over reusable state-owned scratch. A writer SHALL begin an `INDEXED` or `BITMASK` selection with a capacity checked against the row domain, and expose a writable bounded segment. An untrusted writer SHALL publish only after validating ordering, uniqueness, and domain bounds. A writer filled by a generated loop that writes strictly ascending in-domain positions by construction MAY publish its count without per-position validation, except in the checked lifetime mode, where it SHALL validate. Reuse MUST NOT allocate native memory, an arena, or a heap array.

#### Scenario: Refine the current selection
- **WHEN** a filter reads the chunk's current selection, of any form, and writes the surviving positions through the writer
- **THEN** the published selection contains exactly the survivors in ascending order and the prior selection was readable until publication

#### Scenario: Invalid written positions
- **WHEN** written positions are descending, duplicated, negative, or outside the row domain, or the written count exceeds the begun capacity
- **THEN** publication fails, the previously published selection remains installed, and no consumer observes the invalid positions

#### Scenario: Bitmask tail bits
- **WHEN** a bitmask is written with bits set beyond the row domain
- **THEN** publication clears every out-of-domain bit before computing the selected count, so whole-word vector writes need no tail masking and no consumer observes those bits

#### Scenario: Steady-state reuse
- **WHEN** a writer refines selections across many batches of the same chunk
- **THEN** no native allocation, arena creation, governor call, or heap array allocation occurs after the first batch

#### Scenario: Trusted publication
- **WHEN** a generated filter loop publishes its survivors through the trusted path
- **THEN** no per-position validation runs, the published selection equals the validated publication's, and in the checked lifetime mode the same publication is validated

### Requirement: Readable selection segments
A selection SHALL expose read-only bounded segments for `INDEXED` positions and `BITMASK` words, with documented element width, little-endian order, and bit offset. Scratch-owned bitmasks SHALL use bit offset zero. Heap-array selection constructors SHALL remain available only as a test convenience.

#### Scenario: Indexed positions segment
- **WHEN** a consumer reads the positions segment of an `INDEXED` selection
- **THEN** its first `selectedCount` entries are exactly the ascending little-endian 32-bit positions, reading it allocates nothing, and writes through it fail

#### Scenario: Bitmask words segment
- **WHEN** a consumer loads the words of a `BITMASK` selection, including as vector-sized blocks
- **THEN** bit `i` of the domain is at the documented word and bit offset, bits beyond the domain are zero, and loads stay within the segment

### Requirement: Constant-time selection iteration
Selection iteration SHALL advance in amortized constant time per step for every form, without searching from the start of the selection. Iterating a selection SHALL allocate no object per position.

#### Scenario: Equivalent iteration across forms
- **WHEN** the same positions are iterated as `ALL`, `INDEXED`, and `BITMASK`, including empty, full, sparse, tail, and sliced cases
- **THEN** every form yields the same ascending positions

#### Scenario: Linear iteration cost
- **WHEN** an `INDEXED` selection of `n` positions is iterated fully
- **THEN** the work is proportional to `n`, not `n log n`

### Requirement: Validated batch views
A vector SHALL provide a per-batch view exposing its data, validity, offsets, table-ID, and offset segments with base, row count, validity bit offset, and a may-have-nulls flag. Generation, open-state, and bounds checks SHALL run once when the view is obtained. Within the view's bounds, row access requires no further per-row ownership check.

#### Scenario: View obtained once per batch
- **WHEN** a kernel obtains a view and loops over its rows with primitive indices
- **THEN** results equal the per-row accessors and the loop performs no generation, lease, or open-state check

#### Scenario: Stale or closed vector
- **WHEN** a view is requested from a returned pooled borrow, a closed vector, or a vector whose count exceeds its storage
- **THEN** the request fails before any segment is exposed

#### Scenario: Sliced validity
- **WHEN** a view is taken over a slice starting at a row that is not a multiple of eight
- **THEN** the view reports the validity bit offset and reading bit `offset + i` yields row `i`'s validity

#### Scenario: Per-row accessors remain correct
- **WHEN** tests or API boundaries use per-row getters and setters
- **THEN** they retain their existing checks and documented diagnostics

### Requirement: All-valid fast path
A vector SHALL track a conservative may-have-nulls flag for its exposed range. When the flag is clear, every validity bit in the exposed range MUST be one, so consumers may skip validity reads. Validity buffer contents remain authoritative for Arrow consumers.

#### Scenario: All-valid vector skips validity
- **WHEN** a producer publishes a vector without nulls
- **THEN** the flag is clear, the validity bits in range are all one, and a kernel may evaluate without reading validity

#### Scenario: Null written
- **WHEN** any row in the exposed range is set null by any write path
- **THEN** the flag is set before the vector is published

#### Scenario: Reuse resets the flag
- **WHEN** a pooled vector is reset for the next batch
- **THEN** the flag and validity bits reflect only the new batch

### Requirement: Primitive internal-ID access
Internal-ID vectors SHALL provide primitive table-ID and offset access by row and bulk copy between ID vectors and segments. Execution paths MUST NOT create an internal-ID object per row; such objects appear only at API, result, and diagnostic boundaries.

#### Scenario: Primitive and object access agree
- **WHEN** IDs are read through the primitive accessors and through the boundary object accessor
- **THEN** both report the same table ID and offset for every row

#### Scenario: Bulk copy of IDs
- **WHEN** a range of IDs is bulk-copied between vectors, including sliced and unaligned ranges
- **THEN** both SoA components are copied exactly, bounds are checked once, and no per-row object is created

### Requirement: Steady-state allocation budgets
Steady-state batch processing SHALL allocate no heap object per row, no native memory, and no arena per batch. Per-batch heap allocation SHALL be bounded by a documented per-borrow shell constant independent of row count. Budgets SHALL be enforced by allocation tests under the steady-state allocation measurement of `project/baseline`: the growth of per-thread allocated heap bytes per extra batch, row, or bound node between two run sizes after a fixed warm-up, beyond a tolerance counted in objects. These tests run in the serial allocation-test task.

#### Scenario: Pooled fixed-width scan budget
- **WHEN** a warmed pooled fixed-width scan loop processes many batches through validated views
- **THEN** measured heap allocation per batch is within the documented shell constant, does not grow with row count, and arena creation per batch is zero

#### Scenario: Selection refinement budget
- **WHEN** a warmed filter refines selections through the writer across many batches
- **THEN** measured heap allocation, native allocation, and arena creation per batch are zero

#### Scenario: Packed-slice reuse budget
- **WHEN** a warmed packed-extend-shaped loop publishes packed child slices across many batches of the same chunk
- **THEN** measured native allocation and arena creation per batch are zero and heap allocation stays within the documented shell constant

### Requirement: Focused hot-path measurement
The project SHALL provide a focused microbenchmark suite with pinned versions and bounded parameters that runs locally in minutes. It SHALL cover per-row accessor versus batch-view loops, selection iteration, and lifetime-mode cost, and report time and allocation per operation with their exact scope.

#### Scenario: Bounded local run
- **WHEN** the suite's standard smoke command runs on a developer machine
- **THEN** it completes within its documented time bound and reports time and allocation per operation for each case

#### Scenario: Results recorded with scope
- **WHEN** results are used to justify a design or policy decision
- **THEN** the recorded results state machine, JDK, parameters, and that they are smoke-scope measurements

### Requirement: Query governor under the database budget
Each query's memory governor SHALL be a child of its database's memory budget and reserve from the
`EXECUTION` pool. A governor admission SHALL succeed only when it fits both the query's limit and
the database budget. Bytes the governor admits SHALL stay reserved in the budget until they are
physically released, including bytes of results that outlive the query scope and bytes of closed
execution-region members, which stay reserved until the execution ends.

#### Scenario: Query limit denies first
- **WHEN** a reservation fits the database budget but exceeds the query's own limit
- **THEN** it is denied immediately with the existing limit error and the database budget is unchanged

#### Scenario: Budget denies a query within its limit
- **WHEN** a reservation fits the query's limit but not the database budget after eviction and the bounded wait
- **THEN** it fails with the managed memory error and the governor's outstanding total is unchanged

#### Scenario: Result bytes stay accounted
- **WHEN** a query returns a result and its query scope closes
- **THEN** the result's bytes remain reserved in `EXECUTION` under the query's holder until the result is closed, and then return to zero

#### Scenario: Closed region bytes stay reserved
- **WHEN** an execution-region member closes while its execution continues
- **THEN** its bytes stay reserved under the query's governor and the database budget, and are returned when the execution ends

### Requirement: Database-level structures reserve from the budget
Memory that the database holds across queries, such as rebuilt indexes and planner statistics
state, SHALL be reserved from the `DERIVED` pool of the same budget under a named holder, never
from a private governor with its own limit.

#### Scenario: Index rebuild is accounted
- **WHEN** an index is rebuilt in memory after open
- **THEN** its bytes appear in `DERIVED` under the database's derived holder, and a rebuild larger than the `DERIVED` share is denied and takes its disclosed fallback

### Requirement: Parameterized logical types
A logical type SHALL carry the native extra type information of its type ID: precision and scale for `DECIMAL`, the child for `LIST`, the child and element count for `ARRAY`, ordered named fields for `STRUCT`, `NODE`, and `REL`, key and value for `MAP`, and ordered named fields for `UNION`. A type whose ID needs extra information MUST NOT be constructible without it.

#### Scenario: Every extra-info shape is constructible
- **WHEN** `DECIMAL(18, 3)`, `INT64[]`, `STRING[3]`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, and `UNION(x INT64, y STRING)` are built
- **THEN** each reports its type ID and its extra information, and a nested child such as `STRUCT(a INT64[])[]` reports its children recursively

#### Scenario: Missing extra information is rejected
- **WHEN** a `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, or `UNION` type is requested from its type ID alone
- **THEN** construction fails deterministically and no type is produced

### Requirement: Native layout of MAP and UNION types
A `MAP(K, V)` type SHALL have physical type `LIST` with child `STRUCT(KEY K, VALUE V)`. A `UNION` type SHALL have physical type `STRUCT` with a first field `tag` of type `UINT16`, followed by its members in declaration order. Both follow native `v0.22.1`.

#### Scenario: MAP children
- **WHEN** `MAP(STRING, INT64)` is built
- **THEN** its physical type is `LIST` and its child is `STRUCT(KEY STRING, VALUE INT64)`

#### Scenario: UNION tag field
- **WHEN** `UNION(x INT64, y STRING)` is built
- **THEN** its physical type is `STRUCT`, its fields are `tag UINT16`, `x INT64`, `y STRING`, and its rendered name omits the tag

### Requirement: Structural type identity
Logical-type equality and hashing SHALL be structural over the type ID and the complete extra information, including field names and order. The hash SHALL be computed once per type, so hashing a deep type costs constant time after construction.

#### Scenario: Structural equality
- **WHEN** two separately built `STRUCT(a INT64, b STRING[])` types are compared
- **THEN** they are equal and have equal hash codes, while `STRUCT(b STRING[], a INT64)` and `STRUCT(a INT64, b STRING[2])` are each unequal to them

### Requirement: Native type names
A logical type SHALL render its name as native `v0.22.1` `LogicalType::toString` does: `DECIMAL(p, s)`, `child[]`, `child[n]`, `STRUCT(name type, ...)`, `MAP(K, V)`, `UNION(name type, ...)` without the tag field, and the bare name for every other type.

#### Scenario: Rendered names
- **WHEN** the types of the extra-info shape scenario are rendered
- **THEN** they read `DECIMAL(18, 3)`, `INT64[]`, `STRING[3]`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, and `UNION(x INT64, y STRING)`

### Requirement: Physical types and support come from the contract
A parameterized type's physical type and support level SHALL come from the contract type table. The one exception is `DECIMAL`, whose physical type SHALL follow native precision bounds: `INT16` up to 4, `INT32` up to 9, `INT64` up to 18, and `INT128` up to 38. A precision above 38, or a scale above the precision, MUST be rejected.

#### Scenario: Decimal physical type by precision
- **WHEN** `DECIMAL(4, 0)`, `DECIMAL(9, 2)`, `DECIMAL(18, 3)`, and `DECIMAL(38, 10)` are built
- **THEN** their physical types are `INT16`, `INT32`, `INT64`, and `INT128`

#### Scenario: Invalid decimal
- **WHEN** `DECIMAL(39, 0)` or `DECIMAL(5, 6)` is requested
- **THEN** construction fails deterministically

### Requirement: INT128 execution layout
An `INT128` vector SHALL store each value in 16 little-endian bytes of two's complement, the low 64 bits first, with an Arrow-polarity validity bitmap. This is byte-identical to native `int128_t` and to Arrow `decimal128`. Reads and writes SHALL use the low and high 64-bit words and allocate no object per value.

#### Scenario: Boundary values round-trip
- **WHEN** `-2^127`, `-1`, `0`, `1`, `2^64`, and `2^127 − 1` and a null are written to an `INT128` vector and read back
- **THEN** each value's low and high words equal the written ones, and only the null position is invalid

#### Scenario: Sliced unaligned view
- **WHEN** an `INT128` vector is sliced at an unaligned byte position and read within its row range
- **THEN** values and validity come from the bounded slice without copying

#### Scenario: Native byte order
- **WHEN** the value `2^64 + 2` is written
- **THEN** its 16 bytes are `02 00 00 00 00 00 00 00 01 00 00 00 00 00 00 00`

### Requirement: Grouped buffers under one owner
Buffers that are allocated together, belong to one scope, and are released together SHALL be able to share one memory owner over one allocation, as members of a group. Each member SHALL be a range of the allocation that starts at a 64-byte offset, and its segment SHALL be bounded to that range. The group SHALL follow the one-owner, retainable-lease model and the segment lifetime of its governor's mode unchanged; in an execution region or a result-stream region, the group's allocation SHALL be one region slice.

#### Scenario: Saved member segment after group release
- **WHEN** a caller saves the segment of one member, and the group's owner and every lease on it close, in the owner or checked-lifetime mode
- **THEN** access through the saved segment fails deterministically

#### Scenario: Saved member segment after execution end
- **WHEN** a caller saves the segment of one member of a group in an execution region, and the execution ends
- **THEN** access through the saved segment fails deterministically

#### Scenario: Member access is bounded
- **WHEN** a caller reads or writes one byte past the end of a member's segment
- **THEN** the access fails deterministically, and the neighboring member's bytes are unchanged

#### Scenario: Members read as fresh buffers
- **WHEN** a group of vector buffers is allocated, one for each supported vector layout
- **THEN** every member reads as a freshly allocated buffer of the same layout would: zeroed values, the layout's initial validity, and zeroed publication tails

#### Scenario: Owner counters reconcile with groups
- **WHEN** the instrumented lifecycle test allocates, reuses, transfers, and closes grouped and ungrouped buffers
- **THEN** owner allocations and releases, retains and releases, and arena creations and closes reconcile, and current owned native bytes return to baseline

### Requirement: Group membership, growth, and publication
A buffer that grows SHALL NOT be a member of a group, and a member that must grow SHALL move to an owner of its own. Exporting a member SHALL expose only the member's range and SHALL keep the whole group alive and accounted until the export is released. A group SHALL move to a result scope as a whole.

#### Scenario: Published member keeps the group alive
- **WHEN** one member is exported as an Arrow buffer and the group's owner and every lease then close
- **THEN** the exported buffer reads exactly the member's range until the export is released, the group's bytes stay accounted until then, and afterwards they return to the governor

#### Scenario: Growth leaves the group
- **WHEN** a vector's variable-length data must grow beyond its initial allocation
- **THEN** the grown buffer has an owner of its own, the replaced buffer is released at once (in a region: marked closed, counted as closed-but-unreleased bytes, and released when the execution ends or its result-stream epoch closes), and the vector's other buffers stay in their group

#### Scenario: Result transfer moves the whole group
- **WHEN** a scope that holds a group is transferred to a result scope
- **THEN** every member stays readable until the result closes, and the group is released once afterwards

### Requirement: Nested execution forms
Nested execution SHALL use the existing vector hierarchy with ordered children: LIST with int32 offsets and one child, FIXED_LIST with a positive fixed size and one child, STRUCT with ordered named children, and DENSE_UNION with int8 type IDs, int32 offsets, member children and an execution-only parent validity bitmap. Metadata SHALL distinguish these execution forms from native logical physical-type codes.

#### Scenario: Every structural form
- **WHEN** list, fixed-list, struct and dense-union vectors containing scalar or nested children are constructed
- **THEN** their buffers match the corresponding Arrow physical layout, including independent child counts, plus the dense union's parent validity bitmap, and no second owning column hierarchy is created

#### Scenario: Invalid structural schema
- **WHEN** a schema declares duplicate field names, a nonpositive fixed-list size, no union members, more than 128 union members, or union IDs other than consecutive declaration-order IDs starting at zero
- **THEN** shape construction fails deterministically before any buffer allocation

#### Scenario: Native metadata is preserved
- **WHEN** MAP and UNION declarations are inspected after constructing nested execution layouts
- **THEN** MAP still declares native LIST of STRUCT(KEY, VALUE), UNION still declares native STRUCT(tag UINT16, members), and dense-union execution metadata does not change either declaration

### Requirement: Nested bounds validated before use
A nested batch SHALL validate its complete shape, depth, counts, child ranges, and checked size arithmetic before exposing access. LIST offsets SHALL be nonnegative, monotonic and within the child count. Dense-union IDs SHALL name declared members and each offset SHALL address that member; offsets SHALL increase within each member but need not be globally monotonic. Unsupported descendants SHALL fail before partial allocation or publication.

#### Scenario: Malformed children
- **WHEN** a list lacks its terminal offset, an offset exceeds the child count, fixed-list multiplication overflows, a struct child is too short, or a union ID or offset is invalid
- **THEN** validation fails deterministically before access or publication and any allocations already acquired for the failed construction are released

#### Scenario: Dense-union member offsets
- **WHEN** valid union rows alternate members with offsets 0, 0, 1, 1
- **THEN** validation accepts the rows and reads the referenced values without imposing global list-offset monotonicity; repeated or decreasing offsets within one member are rejected

#### Scenario: Unsupported descendant
- **WHEN** a nested shape includes an extension or unsupported scalar layout
- **THEN** construction fails with its stable unsupported diagnostic before any child allocation

### Requirement: Independent nested row domains
Parent selections SHALL select parent rows without compacting child buffers or replacing child selections. Slices SHALL retain referenced storage and preserve parent-to-child addressing without data copies. STRUCT and FIXED_LIST children SHALL follow their parent row window; LIST and DENSE_UNION offsets SHALL remain relative to their retained child domains.

#### Scenario: Parent selection forms
- **WHEN** equivalent ALL, INDEXED and BITMASK selections select list or union parents
- **THEN** selected values agree, child addresses and counts stay unchanged, and no compaction is recorded

#### Scenario: Sliced nested value
- **WHEN** a nested vector is sliced at a nonzero parent base, including unaligned scalar children, and the original vector closes
- **THEN** the slice retains its referenced children and returns the same values and nulls until it closes

### Requirement: Nested validity and empty children
Nullable list, fixed-list, struct and dense-union parents SHALL have validity independent of child validity. A null dense-union row SHALL reference a null value of member zero, so the union exports without a validity buffer. A valid union row MAY reference a null active value. Zero-length child domains SHALL be supported without relaxing positive top-level batch capacity. Publication SHALL clear validity tails at every published nullable node.

#### Scenario: Empty versus null
- **WHEN** rows contain an empty list, a null list, a list with a null element, a null struct and a valid struct with null fields
- **THEN** every case remains distinguishable through slicing, copying and publication, including when a list child has zero values

#### Scenario: Union null
- **WHEN** one union row is null, a second is valid with a null active member value, and a third is valid with a valid member value
- **THEN** in execution the first is null and the second and third are not, the first two both reference a null member value (member zero for the null row), and export publishes the type IDs, offsets and member children without adding a union validity buffer

### Requirement: Nested lifetime and pool reuse
Closing, retaining, publishing and resetting nested vectors SHALL cover the entire child tree under the common owner/lease model. Pool generations SHALL guard child views as well as parents. Retained descendant authority SHALL prevent reuse of its slot. Stable-shape batches SHALL allocate no native memory or heap arrays after warmup, with only a documented schema-sized shell allowance.

#### Scenario: Escaped child prevents reuse
- **WHEN** a child slice or publication survives return of a pooled parent batch
- **THEN** the slot is discarded, the retained child stays readable, and a later borrow cannot overwrite it

#### Scenario: Reset every level
- **WHEN** repeated same-shape nested batches alternate large, small, empty and null values
- **THEN** counts, offsets, union tags and child cursors expose only the new batch, saved stale child views fail, and steady-state allocation measurements stay within a documented constant per schema node

#### Scenario: Failure cleanup
- **WHEN** allocation, cancellation or publication fails after some descendants have been acquired
- **THEN** every untransferred owner and lease closes exactly once and managed bytes return to baseline

### Requirement: Nested Arrow IPC readiness
Every supported nested execution shape SHALL round-trip through Arrow IPC with its schema, logical values, nulls and physical buffer kinds preserved. No custom nested serialization format SHALL be needed.

#### Scenario: Mixed nested IPC round trip
- **WHEN** list-of-struct, fixed-list-of-list and dense-union batches with empty and null children are written and read using Arrow IPC
- **THEN** the schemas and values agree and the same nested physical forms can be reconstituted without an object serializer

### Requirement: Nested in-memory test sources
Test-only in-memory sources SHALL construct nested columns using complete parameterized types and freeze input objects into primitive buffers and child metadata before scanning. Nested test scans SHALL use the production vector hierarchy and shared copy operations without allocating objects per value.

#### Scenario: Builder input is detached
- **WHEN** a nested test column is built, its caller-owned input collections are mutated, and it is scanned repeatedly
- **THEN** the original frozen values are returned with independent parent selection and the steady-state scan allocation budget holds

#### Scenario: List query support uses the same vectors
- **WHEN** a query-admitted LIST or ARRAY property from an in-memory or native catalog is projected
- **THEN** it evaluates through the same production nested vectors and returns the declared values

#### Scenario: Query support remains deferred
- **WHEN** a STRUCT, MAP, UNION or graph-valued property is projected
- **THEN** the existing binder unsupported-type diagnostic still occurs before execution

### Requirement: Union parent validity in nested operations
Shared nested copy, hash, equality and comparison SHALL treat a null union row as null by its parent validity, never by its active value. A valid union with a null active value SHALL hash and compare as a non-null union whose active member value is null, as native `v0.22.1` does.

#### Scenario: Null union versus null member
- **WHEN** a null union row and a valid `UNION(a INT64)` row with a null `a` value are grouped, compared and copied
- **THEN** they form two different keys, a copy preserves both the parent validity and the member null, and two valid rows with null `a` values are equal

### Requirement: UINT128 execution layout
A `UINT128` vector SHALL store each value in 16 little-endian bytes, the low 64 bits first, both words unsigned, with an Arrow-polarity validity bitmap, byte-identical to native `uint128_t`. Reads and writes SHALL use the low and high 64-bit words and allocate no object per value.

#### Scenario: Boundary values round-trip
- **WHEN** `0`, `1`, `2^64`, `2^127` and `2^128 − 1` and a null are written to a `UINT128` vector and read back
- **THEN** each value's low and high words equal the written ones, and only the null position is invalid

#### Scenario: Native byte order
- **WHEN** the value `2^127 + 2` is written
- **THEN** its 16 bytes are `02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 80`

### Requirement: Decimal values are scaled integers
A `DECIMAL(p, s)` vector SHALL store each value as the integer `value · 10^s` in the layout of its physical type, `INT16`, `INT32`, `INT64` or `INT128` by precision, as native does. The precision and scale SHALL live only in the vector's logical type, never per value, and every stored integer SHALL satisfy `|v| < 10^p`.

#### Scenario: Scaled storage
- **WHEN** the `DECIMAL(4, 2)` values 12.34, -0.05 and a null are written
- **THEN** the `INT16` values are 1234 and -5, and only the null position is invalid

#### Scenario: Wide decimal
- **WHEN** the `DECIMAL(38, 10)` value -9999999999999999999999999999.9999999999 is written
- **THEN** it is stored as the `INT128` integer -(10^38 − 1) in the 16-byte layout

### Requirement: Timestamp values are INT64 ticks
A timestamp vector SHALL store each value as a signed 8-byte little-endian count since 1970-01-01 00:00:00 UTC, in the unit of its logical type: microseconds for `TIMESTAMP` and `TIMESTAMP_TZ`, seconds for `TIMESTAMP_SEC`, milliseconds for `TIMESTAMP_MS` and nanoseconds for `TIMESTAMP_NS`, as native does. The unit SHALL live only in the logical type. Every `INT64` value SHALL be a valid timestamp.

#### Scenario: Units by type
- **WHEN** the instant 2020-01-01 00:00:01 UTC is written to a vector of each timestamp type
- **THEN** the stored values are 1577836801000000 for `TIMESTAMP` and `TIMESTAMP_TZ`, 1577836801 for `TIMESTAMP_SEC`, 1577836801000 for `TIMESTAMP_MS` and 1577836801000000000 for `TIMESTAMP_NS`

#### Scenario: Extreme values are values
- **WHEN** `Long.MIN_VALUE`, `-1`, `0`, `Long.MAX_VALUE` and a null are written to a `TIMESTAMP_NS` vector and read back
- **THEN** each value equals the written one, and only the null position is invalid

### Requirement: Execution region lifetime mode
An execution governor SHALL support an execution-region mode: workers allocate bounded, 64-byte-aligned slices of region chunks under one shared segment scope per execution, with no lock or atomic per buffer. A slice SHALL read as a fresh buffer, SHALL NOT be handed out twice in one execution, and SHALL keep its owner's authority, leases, and leak reporting. At execution end the governor SHALL close the scope, then release the chunks, then return the bytes.

#### Scenario: One arena close per execution
- **WHEN** an LDBC SF0.1-shaped query runs in the execution-region mode with 1 and 4 workers
- **THEN** the execution's arena creations and closes are each one plus the number of owners excluded from the region

#### Scenario: Slices are bounded
- **WHEN** a caller reads or writes one byte past the end of a slice's segment
- **THEN** the access fails deterministically and the neighbouring slice's bytes are unchanged

#### Scenario: Cancellation releases the region
- **WHEN** an execution in the execution-region mode is cancelled while workers allocate
- **THEN** after the siblings join, the execution's scope closes, every chunk is released, and the governor's balance returns to zero

### Requirement: Query execution uses a region by default
The governor of a query execution SHALL use the execution-region mode unless the execution options turn it off for measurements. Governors of client results, a query's result and a session-table export, SHALL use the result-stream region mode. Governors of the page cache, derived structures and statement-retained chunks SHALL use neither and keep one segment scope per owner.

#### Scenario: Query execution governors default to a region
- **WHEN** a query executes with the default execution options
- **THEN** its execution governor is in the execution-region mode, and the governor of its client results is in the result-stream region mode and has no execution region

#### Scenario: Region turned off for a measurement
- **WHEN** the execution options turn the execution region off
- **THEN** every owner of the execution governor has a segment scope of its own, and results and counters other than arena and region counts are unchanged

#### Scenario: A session-table export uses a stream region
- **WHEN** a session table is exported
- **THEN** its holder's governor is in the `CLIENT_RESULTS` pool, in the result-stream region mode, and has no execution region

### Requirement: Shared-arena closes per execution bounded by plan and morsels
The shared arenas an execution creates and closes, over its execution, its client result and its export, SHALL be bounded by a plan-shaped part plus a bounded number per morsel claimed, plus one per allocation the execution region's cap excludes, plus one per retention cap of closed result bytes in a result-stream region. They SHALL NOT grow with the pages, segments, rows or batches read or produced within a morsel or a stream below those caps.

#### Scenario: One-row lookup at two scales
- **WHEN** the same primary-key lookup with string outputs, with or without one hop, returns one row over a database and over one more than ten times larger, in the default execution-region mode
- **THEN** each execution closes exactly one shared arena, its execution region's, at both scales

#### Scenario: Result arenas independent of rows
- **WHEN** a one-row lookup and a 100 000-row export with a string column run through the Arrow C stream, and the export also through the Java result, with 1 and 4 workers
- **THEN** each execution closes exactly one `CLIENT_RESULTS` arena, its result-stream region's, and no result buffer takes an arena of its own

#### Scenario: Growing state below the cap
- **WHEN** an execution grows hash or aggregate state geometrically while its closed-but-unreleased bytes stay below the cap, as LDBC q30 at SF0.1 does
- **THEN** the execution closes exactly one execution arena

### Requirement: Native segments on hot paths
Vector, selection, and stage views SHALL expose only native memory segments, including for zero-length buffers, so a kernel call site never sees a heap segment. Heap segments SHALL appear in main sources only at documented API and test boundaries.

#### Scenario: Empty views are native
- **WHEN** an empty vector, an empty selection, and an empty stage frame expose their segments
- **THEN** every segment is a native segment of length zero

#### Scenario: No heap segment in main sources
- **WHEN** the architecture test scans main sources
- **THEN** `MemorySegment.ofArray` appears only in the documented boundary helpers

### Requirement: Readable padding past the last bitmap word
Validity bitmaps, Boolean value bitmaps, and selection bitmaps that the engine allocates SHALL have at least 8 readable bytes past the byte that holds their last bit. The padding SHALL be zero, SHALL be counted by the memory governor, and SHALL NOT change exported buffer lengths or the rule that unused validity tail bits are zero.

#### Scenario: Word load at the last word
- **WHEN** a 64-bit word is loaded at the last bit position of an engine-allocated validity bitmap
- **THEN** the load reads within the allocation, and the bits past the last row are zero

#### Scenario: Export unchanged
- **WHEN** a padded validity buffer is exported through the Arrow C Data Interface
- **THEN** the exported buffer length equals the unpadded length and no padding byte is visible

### Requirement: Reset proportional to written rows
A batch reset of a vector to `n` rows SHALL make validity bits `[0, n)` valid and every bit above zero while rewriting only bits below the larger of `n` and the end of the validity bits written since the last reset. Every path that may set a validity bit SHALL record how far it may have written. Offsets keep their full reset.

#### Scenario: One-row batch
- **WHEN** a nullable vector of capacity 2,048 has one row written and is reset for a batch of zero rows
- **THEN** the reset rewrites only the validity bits below that row's end, and every validity bit of the buffer is zero afterwards

#### Scenario: Unwritten vector
- **WHEN** a vector whose validity no tracked path wrote since its last reset is reset again for zero rows
- **THEN** no validity byte is written

### Requirement: Reusable view shells
Obtaining a view of a scalar batch vector (one owned by a chunk state) in steady state SHALL allocate no heap object: the vector SHALL refill and return its own read or write view shell, and SHALL run the generation, open-state and bounds checks on every request. Vectors without a chunk state (stores and child domains, which several workers may read) SHALL return a fresh view.

#### Scenario: Repeated views
- **WHEN** a warmed operator obtains views of the same vectors for many batches
- **THEN** per-thread allocated heap bytes for the views are zero

#### Scenario: View after a mutation
- **WHEN** a vector's count or buffers change after a view was obtained
- **THEN** the next view reflects the change and the checks run again

### Requirement: Hot loops without per-access memory checks
The inner loops of storage decode, validity reads, and string and comparison kernels SHALL validate their segments once per batch or page and SHALL compile without a per-element liveness, bounds, alignment or read-only check inside the loop, shown by a recorded compiled-code analysis of each loop.

#### Scenario: Profiled hot loop
- **WHEN** an LDBC query whose profile is dominated by one of these loops runs in steady state
- **THEN** memory-check leaf frames (session, bounds, alignment and read-only checks, offset computation, byte reads), not counting bulk copies, are at most 10 % of its execution samples

### Requirement: Range selection on a chunk
A chunk SHALL install the range selection `ALL(start, count)` on its state-owned selection without allocating, and every operator SHALL treat a range selection like the dense form over the same positions. Restoring a saved range selection and limit or skip edits of a range selection SHALL keep the range form.

#### Scenario: Range serving allocates nothing
- **WHEN** a chunk serves every two-row range of a 2,048-row batch in turn, warm
- **THEN** no heap, native or arena allocation happens

#### Scenario: Operators honour the start
- **WHEN** the processor suite runs with every fitting source batch emitted as `ALL(17, n)` over vectors whose first 17 rows hold garbage
- **THEN** every test passes

#### Scenario: Saved range restored
- **WHEN** an `ALL(3, 5)` selection is saved, overwritten and restored
- **THEN** the restored selection is `ALL(3, 5)`

### Requirement: Kernel loops read operands through local copies
The per-row loops of the generated interpreter kernels SHALL read every operand's values, validity, UTF-8 offsets and internal-ID components, and write fixed-width results, only through final local copies of the segments and bases taken once per batch. Fused stages and generated kernels SHALL load a string value's two UTF-8 offsets once per value. A per-value UTF-8 range check against the data region SHALL stay in those loops while some producer writes interior offsets without validating them.

#### Scenario: Per-row kernel loops read local copies
- **WHEN** the generated kernel of a string, internal-ID or fixed-width-output operation is inspected
- **THEN** its per-row evaluation receives the operands' segments, bases and flags and the output's segment and base as parameters read once per batch, and reads no operand or view field per row

#### Scenario: Per-row loops over sliced inputs
- **WHEN** string equality and `CONTAINS`, internal-ID equality, a fallible `INT64 +` with nulls and an `INT128 +` run over input windows at bases 0, 3, 64 and 71 with a partial last word, under `ALL`, `INDEXED` and `BITMASK` selections, in result and filter modes
- **THEN** every selected result and survivor equals the hand-computed value

#### Scenario: One offsets read per string value
- **WHEN** a fused stage with a string column argument is generated
- **THEN** each string argument reads its range once per value, and the range check runs once per value

#### Scenario: Corrupt offsets of a selected row still fail
- **WHEN** a selected string row's offsets leave the data region
- **THEN** evaluation fails with the row's position and publishes no result

#### Scenario: Rewritten loops stay stable under the JIT guards
- **WHEN** the kernel JIT guard warms the per-row kernels (an `INDEXED` selection, a string kernel, an internal-ID kernel and a fallible `+`) and the hot-loop guard runs grouped `COUNT`, `SUM` and `AVG` queries
- **THEN** no guarded method is deoptimized more than twice after warm-up, and every C2 version of a watched grouped loop stays within 16 KB

### Requirement: Execution region exclusions and cap
In the execution region, buffers that outlive the execution, first allocations at or above a size threshold, spillable state, allocations whose new region chunk does not fit the query's limit, and every first allocation made after the execution's closed-but-unreleased bytes reach a cap SHALL use an owner arena, counted by reason. Execution-region members SHALL NOT be exported or transferred to a client result.

#### Scenario: Cap bounds pinned memory
- **WHEN** an execution repeatedly allocates and closes transient buffers until its closed-but-unreleased bytes reach the cap
- **THEN** later allocations use owner arenas, their bytes are released at once when closed, the closed-but-unreleased high-water stays at most the cap plus one chunk, and the fallback is counted with the cap reason

#### Scenario: Large first allocations stay outside
- **WHEN** an execution allocates a first buffer above the size threshold
- **THEN** it uses an owner arena, counted with the size reason, and its bytes are released at once when it closes

#### Scenario: A chunk over the limit falls back
- **WHEN** a query's remaining limit admits a small allocation but not a new region chunk
- **THEN** the allocation succeeds as an owner with an arena of its own, counted with the limit reason, as it would with one arena per owner

#### Scenario: Region member cannot be exported
- **WHEN** code attempts to export or transfer an execution-region member to a client result
- **THEN** the attempt fails deterministically before any export structure is created

#### Scenario: Spillable state stays outside
- **WHEN** an execution allocates spillable consumer state and then spills it
- **THEN** each spillable buffer uses an owner arena counted with the spillable reason, and its bytes return to the budget when the spill releases it, before the execution ends

### Requirement: Execution region growth within the cap
A buffer that replaces a grown buffer SHALL stay an execution-region member at any size while the closed-but-unreleased bytes plus the replacement stay within the cap, and SHALL use an owner arena counted with the cap reason past it. The first allocation of a buffer that starts empty SHALL NOT count as growth.

#### Scenario: Large growth stays in the region
- **WHEN** an execution grows a buffer to above the size threshold while its closed-but-unreleased bytes are far below the cap
- **THEN** the grown buffer is a region member, no fallback is counted, and the replaced bytes stay reserved until the execution ends

#### Scenario: Growth past the cap falls back
- **WHEN** a grown buffer's replacement would bring the closed-but-unreleased bytes past the cap once the replaced buffer closes
- **THEN** the replacement uses an owner arena, counted with the cap reason, and the closed-but-unreleased high-water stays at most the cap

#### Scenario: Small growth stays in the region
- **WHEN** an execution grows a buffer, or writes the first bytes into an empty UTF-8 data region
- **THEN** the new buffer is a region member, no fallback is counted, and the replaced bytes stay reserved until the execution ends

### Requirement: Result-stream region lifetime mode
A client result's governor SHALL support a result-stream region mode: the stream's buffers (result batches, their growth, and buffers an Arrow export allocates for them) SHALL be bounded, zeroed slices at 64-byte offsets of region chunks that share one segment scope per epoch. A slice SHALL NOT be handed out twice and SHALL keep its owner's authority, leases and leak reporting. Closing a member's last authority SHALL only mark its slice closed.

#### Scenario: Batches share one arena per stream
- **WHEN** a result of many batches is produced and every batch is closed, and the result's governor then closes
- **THEN** the region opens exactly one arena, the batch closes close none and keep their bytes reserved as closed-but-unreleased, and the governor's close closes the arena once and returns the balance to zero

#### Scenario: Close orders
- **WHEN** a result's batches are closed before the stream's token, the stream's token is released before the batches, or batches, publication retains and the stream's token are released interleaved
- **THEN** in every order the region's arena closes exactly once, after the last authority, and the holder's balance returns to zero

#### Scenario: Saved segments
- **WHEN** a caller saves a member's segment, closes the member and uses the segment while its epoch is open, and again after the epoch closed
- **THEN** the first access reads the slice's bytes, which were never handed out again, and the second fails deterministically

#### Scenario: Members are bounded and fresh
- **WHEN** members of several sizes are allocated from one region and a caller writes one byte past a member's end
- **THEN** every member reads as zeroed, no two members overlap, and the out-of-range access fails deterministically

### Requirement: Result-stream region publication
A result-stream member SHALL be publishable to an Arrow export: a publication retain SHALL take an Arrow reference on the member's chunk restricted to the member's range, and the member, with its epoch, SHALL stay open until the retain closes. A result-stream member SHALL NOT be transferred to another result.

#### Scenario: A published member views its range
- **WHEN** a member is published, its owner closes, and the export is read and then released
- **THEN** the export reads exactly the member's bytes until it is released, the epoch stays open until then, and afterwards the member's slice is closed

#### Scenario: Member cannot move to another result
- **WHEN** code attempts to transfer a scope holding a result-stream member to another result scope
- **THEN** the attempt fails deterministically with a message naming the result-stream region

### Requirement: Result-stream region epochs and retention cap
When the current epoch's closed-but-unreleased bytes reach the retention cap, the next allocation SHALL retire it and open a new epoch, counted with the retention-cap arena reason. A retired epoch SHALL close as soon as its last member is released, and the current epoch SHALL close when the result's holder closes. The default retention cap SHALL be a quarter of the result's limit, at least one chunk and at most 64 MiB.

#### Scenario: Retention cap
- **WHEN** a consumer keeps one batch and closes every later one until the closed bytes pass the retention cap many times
- **THEN** the region opens a new epoch at each cap, each retired epoch without the kept batch closes at once, the kept batch's epoch closes when that batch closes, and the closed-but-unreleased bytes stay at most the cap plus the largest member per open epoch

#### Scenario: An empty retired epoch closes at once
- **WHEN** every member of an epoch is closed by the time the epoch reaches the cap
- **THEN** the next allocation retires and closes that epoch, and at most one epoch stays reserved

### Requirement: Result-stream region close and release
Closing an epoch SHALL close its segment scope, then drop its chunks' Arrow references, then return its bytes. Chunks SHALL be drawn outside the region's monitor, so a release never waits behind a budget wait. A release SHALL be thread-safe, SHALL NOT wait on a lock held across execution or I/O, SHALL close an epoch it empties on the releasing thread, and SHALL NOT call into the consumer. A holder that closes with open members SHALL keep the region allocated and report a leak.

#### Scenario: Releases from foreign threads
- **WHEN** publication retains of many members are closed from several threads while the producer still allocates
- **THEN** every slice is released exactly once, arenas closed equal arenas opened and stay far below the number of members, and the bytes reconcile to zero

#### Scenario: Open members at the end
- **WHEN** the holder's governor closes while a published member is still open
- **THEN** the close fails with the open bytes, the region's chunks stay allocated and accounted, and a later close after the member is released returns them

### Requirement: Result-stream region fallbacks
In a result-stream region, a request at or above the retention cap SHALL use an owner arena counted with the size reason, and an allocation whose new chunk does not fit the result's limit SHALL use an owner arena counted with the limit reason, without opening an epoch. A request between one chunk and the cap SHALL get a chunk of its own in the current epoch.

#### Scenario: Fallbacks
- **WHEN** a request is at least the retention cap, a request is twice the chunk size, and, under a limit below one chunk, a small request is made
- **THEN** the first uses an owner arena counted with the size reason, the second is a region member, and the third uses an owner arena counted with the limit reason and opens no epoch

### Requirement: Arena census by lifetime
The memory manager SHALL count every shared arena opened and closed, database-wide, by pool, holder kind (the holder name without its trailing identifier), arena reason and owner purpose, and SHALL expose the non-zero counts in the memory status. Recording SHALL cost one counter update per arena open or close and nothing per row, value or batch.

#### Scenario: A lookup's arenas by lifetime
- **WHEN** a one-row lookup with a string output runs ten times after a warm-up and each result is closed
- **THEN** the census shows ten more closes of the query execution region, at least ten more closes under the `CLIENT_RESULTS` result kind, and equal opens and closes for both kinds

#### Scenario: Exclusions counted by reason
- **WHEN** executions allocate region members, size fallbacks and adopted buffers, and owner-mode and checked-lease governors allocate, grow and release
- **THEN** the census counts one execution-region arena per execution, each fallback and adopted arena under its reason and owner purpose, owner and grown-owner arenas as closed only when their last authority closes, and one arena per checked lease

### Requirement: Interval values are 16 native bytes
An INTERVAL vector SHALL store each value in the native 16-byte layout, little-endian: `months` (signed 32-bit) at offset 0, `days` (signed 32-bit) at offset 4, and `micros` (signed 64-bit) at offset 8. Execution SHALL read a value as two 64-bit words, the first holding `months` in its low half and `days` in its high half, the second holding `micros`. Every bit pattern SHALL be a valid value.

#### Scenario: Word layout
- **WHEN** the value 1 month, -2 days, 3 microseconds is written to a vector
- **THEN** the 16 bytes are `01 00 00 00`, `FE FF FF FF`, `03 00 00 00 00 00 00 00`, and the first word read back is `0xFFFFFFFE00000001`

#### Scenario: Extreme fields are values
- **WHEN** each field holds its minimum and its maximum, next to a null
- **THEN** each value reads back equal, and only the null position is invalid
