## MODIFIED Requirements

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

## ADDED Requirements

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

## REMOVED Requirements

### Requirement: Region exclusions and cap
**Reason**: Its scenario "Large and growing buffers stay outside" required an owner arena for every grown replacement of at least half a region chunk; growth now stays in the region below the cap, and the rule that client results are never region members no longer holds.
**Migration**: Replaced by "Execution region exclusions and cap", "Execution region growth within the cap", "Result-stream region publication" and "Result-stream region fallbacks".
