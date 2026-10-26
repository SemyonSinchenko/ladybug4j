# Spec Delta

## MODIFIED Requirements

### Requirement: One owner and retainable lease model
Every native buffer SHALL have exactly one memory owner and zero or more leases. A lease SHALL be the authority for a bounded `MemorySegment` view and SHALL be independently retainable. Owner and lease close operations MUST be idempotent, and access through a closed lease MUST fail deterministically.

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

### Requirement: Memory and copy instrumentation
The system SHALL expose allocation, resize, retain, release, outstanding-lease, native-byte, high-water, page-pin, segment-view, arena-creation, arena-close, Arrow-wrapper, batch-reuse, selection-conversion, compaction, and copied-byte metrics. Copy and compaction totals SHALL identify a stable reason.

#### Scenario: Instrumented lifecycle returns to baseline
- **WHEN** a query-shaped workload allocates, grows, reuses, transfers, and closes buffers
- **THEN** counters reconcile retains with releases and arena creations with arena closes, report the high-water mark, and return current native bytes and outstanding non-result leases to baseline

#### Scenario: Copy reason is required
- **WHEN** an explicit decode, compaction, interop, spill, or growth copy is recorded
- **THEN** its byte count is attributed to the corresponding stable reason and an unattributed copy cannot be recorded

## ADDED Requirements

### Requirement: Owner-level segment lifetime
In the default lifetime mode, each owner SHALL create at most one segment scope for its allocation, and leases SHALL share it. Creating or closing a lease MUST NOT create or close a segment scope. The owner's segment scope SHALL close at physical release, before the final Arrow reference is dropped.

#### Scenario: Leases share one segment scope
- **WHEN** an owner hands out, retains, and closes many leases in the default mode
- **THEN** the arena-creation counter increases by at most one for that owner and lease close performs no arena close

#### Scenario: Saved segment after physical release
- **WHEN** a caller saves a segment from a lease and uses it after the owner and every lease have closed
- **THEN** the access fails because the owner's segment scope closed before the memory was released

#### Scenario: Saved segment while other authority remains
- **WHEN** a caller saves a segment from a lease, closes that lease, and uses the segment while another lease keeps the allocation alive
- **THEN** the access reads the still-allocated bytes in the default mode; it is a contract violation that the checked-lifetime mode detects

### Requirement: Checked-lifetime mode
A per-execution checked-lifetime mode SHALL give each lease its own segment scope that closes when the lease closes, so a segment used after its lease closes fails immediately. The mode SHALL be selected explicitly per execution, never through global state, and SHALL produce the same results as the default mode for protocol-respecting code.

#### Scenario: Saved segment misuse detected
- **WHEN** checked-lifetime mode is enabled and a caller uses a segment after closing the lease it came from, while another lease keeps the allocation alive
- **THEN** the access fails deterministically

#### Scenario: Modes agree on correct code
- **WHEN** the ownership, race, leak, and pool test suites run in both modes
- **THEN** every result, diagnostic, and counter other than arena counts is identical

### Requirement: Lock-light memory admission
Small allocations SHALL be admitted without a process-wide monitor, by drawing on bounded per-worker credit reserved from an atomically updated global budget. Unused credit SHALL count against the hard limit, SHALL be bounded per worker, and SHALL return to the budget when the worker closes or a denial would otherwise occur.

#### Scenario: Hard limit holds under concurrency
- **WHEN** many workers concurrently allocate and release buffers near the limit
- **THEN** outstanding bytes, including unused credit, never exceed the limit at any observed instant

#### Scenario: Denial after reclaiming own credit
- **WHEN** a worker's request exceeds its credit and the global budget cannot supply a new credit chunk
- **THEN** the worker returns its unused credit, retries the exact request once, and on failure raises the deterministic limit error reporting credit still held by other workers

#### Scenario: Exact accounting at scope close
- **WHEN** every worker and scope of an execution has closed, including after failure or cancellation
- **THEN** current, reserved, and credit bytes are zero and the governor's totals reconcile with the per-owner allocations

### Requirement: Constant-time scope registration
Registering or unregistering an owner or lease in a scope SHALL take constant time independent of the number of residents. Leak diagnostics at scope close SHALL still identify every outstanding resident.

#### Scenario: Many residents
- **WHEN** a scope holds tens of thousands of residents and they unregister in arbitrary order
- **THEN** total unregistration work grows linearly with the number of residents rather than quadratically

#### Scenario: Leak report unchanged
- **WHEN** a scope closes with outstanding non-result leases
- **THEN** the leak report identifies the same scope and leases as before the registration change

### Requirement: In-place selection writer
A chunk's batch state SHALL provide a selection writer over reusable state-owned scratch. A writer SHALL begin an `INDEXED` or `BITMASK` selection with a capacity checked against the row domain, expose a writable bounded segment, and publish only after validating ordering, uniqueness, and domain bounds. Reuse MUST NOT allocate native memory, an arena, or a heap array.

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
Steady-state batch processing SHALL allocate no heap object per row, no native memory, and no arena per batch. Per-batch heap allocation SHALL be bounded by a documented per-borrow shell constant independent of row count. Budgets SHALL be enforced by tests that measure per-thread allocated bytes.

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
