# Spec Delta

## MODIFIED Requirements

### Requirement: One owner and retainable lease model
Every native buffer SHALL have exactly one memory owner and zero or more leases. A lease SHALL be the authority for a bounded `MemorySegment` view and SHALL be independently retainable. Owner and lease close operations MUST be idempotent, and access through a closed lease MUST fail deterministically. Physical release SHALL happen after the final authority closes: at once for an owner in the owner or checked-lease lifetime mode, and at the end of the execution for a member of an execution region.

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

### Requirement: Owner-level segment lifetime
In the owner lifetime mode, each owner SHALL create at most one segment scope for its allocation, and leases SHALL share it. In the execution-region mode, the members of an execution region SHALL share the execution's one segment scope instead, and that scope SHALL close at the end of the execution, before the region's Arrow references are dropped. Creating or closing a lease MUST NOT create or close a segment scope. The owner's segment scope SHALL close at physical release, before the final Arrow reference is dropped.

#### Scenario: Leases share one segment scope
- **WHEN** an owner hands out, retains, and closes many leases in the owner mode
- **THEN** the arena-creation counter increases by at most one for that owner and lease close performs no arena close

#### Scenario: Saved segment after physical release
- **WHEN** a caller saves a segment from a lease and uses it after the owner and every lease have closed
- **THEN** the access fails because the owner's segment scope closed before the memory was released

#### Scenario: Saved segment while other authority remains
- **WHEN** a caller saves a segment from a lease, closes that lease, and uses the segment while another lease keeps the allocation alive
- **THEN** the access reads the still-allocated bytes in the owner and execution-region modes; it is a contract violation that the checked-lifetime mode detects

#### Scenario: Saved region segment after execution end
- **WHEN** a caller saves the segment of an execution-region member and uses it after the execution has ended
- **THEN** the access fails deterministically because the execution's segment scope closed before the region's memory was released

### Requirement: Group membership, growth, and publication
A buffer that grows SHALL NOT be a member of a group, and a member that must grow SHALL move to an owner of its own. Exporting a member SHALL expose only the member's range and SHALL keep the whole group alive and accounted until the export is released. A group SHALL move to a result scope as a whole.

#### Scenario: Published member keeps the group alive
- **WHEN** one member is exported as an Arrow buffer and the group's owner and every lease then close
- **THEN** the exported buffer reads exactly the member's range until the export is released, the group's bytes stay accounted until then, and afterwards they return to the governor

#### Scenario: Growth leaves the group
- **WHEN** a vector's variable-length data must grow beyond its initial allocation
- **THEN** the grown buffer has an owner of its own, the replaced buffer is released at once (in an execution region: marked closed and released at the end of the execution, counted as closed-but-unreleased bytes), and the vector's other buffers stay in their group

#### Scenario: Result transfer moves the whole group
- **WHEN** a scope that holds a group is transferred to a result scope
- **THEN** every member stays readable until the result closes, and the group is released once afterwards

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

### Requirement: Checked-lifetime mode
A per-execution checked-lifetime mode SHALL give each lease its own segment scope that closes when the lease closes, so a segment used after its lease closes fails immediately. The mode SHALL be selected explicitly per execution, never through global state, SHALL ignore execution regions, and SHALL produce the same results as the owner and execution-region modes for protocol-respecting code.

#### Scenario: Saved segment misuse detected
- **WHEN** checked-lifetime mode is enabled and a caller uses a segment after closing the lease it came from, while another lease keeps the allocation alive
- **THEN** the access fails deterministically

#### Scenario: Modes agree on correct code
- **WHEN** the ownership, race, leak, pool, cancellation, and allocation-budget suites run in the owner, checked-lease, and execution-region modes
- **THEN** every result, diagnostic, and counter other than arena and region counts is identical

### Requirement: Grouped buffers under one owner
Buffers that are allocated together, belong to one scope, and are released together SHALL be able to share one memory owner over one allocation, as members of a group. Each member SHALL be a range of the allocation that starts at a 64-byte offset, and its segment SHALL be bounded to that range. The group SHALL follow the one-owner, retainable-lease model and the segment lifetime of its governor's mode unchanged; in an execution region, the group's allocation SHALL be one region slice.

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

## ADDED Requirements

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
The governor of a query execution SHALL use the execution-region mode unless the execution options turn it off for measurements. Governors of client results, the page cache, and derived structures SHALL NOT use it.

#### Scenario: Query execution governors default to a region
- **WHEN** a query executes with the default execution options
- **THEN** its execution governor is in the execution-region mode, and the governor of its client results is not

#### Scenario: Region turned off for a measurement
- **WHEN** the execution options turn the execution region off
- **THEN** every owner of the execution governor has a segment scope of its own, and results and counters other than arena and region counts are unchanged

### Requirement: Region exclusions and cap
Buffers that outlive the execution, buffers at or above a size threshold, buffers after their first growth, spillable state, allocations whose new region chunk does not fit the query's limit, and every allocation made after the execution's closed-but-unreleased bytes reach a cap SHALL use an owner arena, not the execution region. Each such allocation SHALL be counted by reason. Client results and Arrow exports SHALL NOT be region members.

#### Scenario: Cap bounds pinned memory
- **WHEN** an execution repeatedly allocates and closes transient buffers until its closed-but-unreleased bytes reach the cap
- **THEN** later allocations use owner arenas, their bytes are released at once when closed, the closed-but-unreleased high-water stays at most the cap plus one chunk, and the fallback is counted with the cap reason

#### Scenario: Large and growing buffers stay outside
- **WHEN** an execution allocates a buffer above the size threshold and grows another buffer
- **THEN** both use owner arenas, counted with the size and growth reasons, and their replaced or closed bytes are released at once

#### Scenario: A chunk over the limit falls back
- **WHEN** a query's remaining limit admits a small allocation but not a new region chunk
- **THEN** the allocation succeeds as an owner with an arena of its own, counted with the limit reason, as it would with one arena per owner

#### Scenario: Region member cannot be exported
- **WHEN** code attempts to export or transfer an execution-region member to a client result
- **THEN** the attempt fails deterministically before any export structure is created
