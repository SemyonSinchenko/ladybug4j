# memory Specification

## Purpose

The database memory budget with its pools, holders, evictors, bounded waits, status and leak reporting, and the owner/lease model with its lifetime modes: owner, checked lease, execution region, and result-stream region.

## Requirements

### Requirement: One database memory budget
Each open database SHALL own exactly one memory budget. Every engine reservation made on behalf of that database SHALL draw from it, and the sum of all pool usage MUST NOT exceed the budget at any observed instant. No production code path SHALL create a second, independent budget for data-sized memory. A database MAY also draw from one process-level shared budget ("Shared process budget"); that budget bounds several database budgets together and is not a second budget of the database.

#### Scenario: Budget holds under concurrent queries
- **WHEN** several connections of one database run queries concurrently whose combined demand exceeds the budget
- **THEN** the total reserved across all pools never exceeds the budget at any sampled instant, and every query either completes or fails with the managed memory error

#### Scenario: Databases are independent
- **WHEN** two databases are open in one process without a shared budget
- **THEN** each has its own budget, and a reservation in one never counts against or waits on the other

### Requirement: Budget size and named pools
The budget SHALL be configurable per database and MUST be positive; by default it is the contract's budget percentage, currently 80 percent, of the physical memory visible to the process. A per-query limit MAY be configured and is unlimited by default; the effective per-query limit SHALL be the smaller of it and the budget. The budget SHALL be divided into exactly the pools `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, and `DERIVED`, with the contract's default shares.

#### Scenario: Default and explicit budgets
- **WHEN** a database opens with default options, and another with a budget of 256 MiB and a per-query limit of 4 GiB, and a third with a budget of 24 GiB and no per-query limit
- **THEN** the memory status reports 80 percent of the process's physical memory for the first, a 256 MiB budget and effective per-query limit for the second, and an effective per-query limit of 24 GiB for the third

#### Scenario: Invalid budget
- **WHEN** a database is opened with a zero or negative budget
- **THEN** open fails with a deterministic argument error before any file is opened

#### Scenario: Pool shares
- **WHEN** a database opens with a budget of 1000 MiB
- **THEN** the memory status lists shares of 400, 400, 100, and 100 MiB for `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, and `DERIVED`

### Requirement: Memory accounting by pool
Every data-sized allocation SHALL be reserved from the database budget under one named pool by one named holder, with current and high-water bytes accounted per pool and per holder: the page cache is the only production holder of `PAGE_CACHE`; each query holds `EXECUTION`; each result holds `CLIENT_RESULTS` as `result <executionId>`; rebuilt indexes (holder `rebuilt indexes`), planner statistics, statement-retained chunks, and temporal adjacency each hold `DERIVED` under their own holder.

#### Scenario: Per-pool accounting
- **WHEN** reservations are made and released in two different pools
- **THEN** each pool's current bytes equal its own outstanding reservations, each pool's high-water mark is its own maximum, and the total equals the sum of the pools

#### Scenario: Rebuild bytes appear under the derived holder
- **WHEN** a query's primary-key lookup rebuilds an index
- **THEN** the memory status shows the index's bytes, including its scan scratch, under the `rebuilt indexes` holder in `DERIVED`, and the query's `EXECUTION` holder does not include them

#### Scenario: Two open results
- **WHEN** two queries return results that are both still open
- **THEN** the memory status lists two `CLIENT_RESULTS` holders with the two execution IDs, and their bytes sum to the pool's current bytes

### Requirement: Evictable pools are capped and never wait
`PAGE_CACHE` and `DERIVED` SHALL be evictable pools. A reservation in an evictable pool SHALL be admitted only when it fits both the pool's share and the free budget; otherwise it SHALL be denied immediately, without waiting and without evicting memory of any other pool. A denied page-cache reservation SHALL make the cache reuse its own unpinned frames.

#### Scenario: Evictable pool reaches its share
- **WHEN** a `DERIVED` reservation would raise the pool above its share while the budget still has free bytes
- **THEN** the reservation is denied immediately with the managed memory error, no other pool's usage changes, and a rebuilt index discloses its fallback

#### Scenario: Cache never evicts execution
- **WHEN** execution and client results hold most of the budget and a `PAGE_CACHE` reservation does not fit the free budget, or scans read more distinct pages than the share holds while the rest of the budget is free
- **THEN** the cache reuses its own unpinned frames, its current bytes never exceed the share, and no other pool's usage changes

### Requirement: Execution evicts before waiting
`EXECUTION` and `CLIENT_RESULTS` SHALL be bounded only by the budget. When their reservation does not fit, the manager SHALL ask the evictors of `PAGE_CACHE`, then `DERIVED` (page cache, index store, and the database for idle statement-cache chunks, registered at open) to release unpinned memory, and retry before waiting. An evictor SHALL release only unpinned memory (rebuilt indexes least recently pinned first), report exactly the bytes released, and return without waiting.

#### Scenario: Execution grows past its share and evicts
- **WHEN** a query reserves more than the `EXECUTION` share with no other pool holding memory, and later an `EXECUTION` reservation does not fit while the page cache holds enough unpinned bytes
- **THEN** the first succeeds without waiting, and the second makes the cache release at least the shortfall, succeeds, and grows the pool's eviction count and evicted bytes by exactly the decrease of `PAGE_CACHE` current bytes

#### Scenario: Execution evicts a rebuilt index
- **WHEN** an `EXECUTION` reservation does not fit, the page cache has no unpinned bytes, and an unpinned rebuilt index holds enough bytes
- **THEN** the index is released, the reservation succeeds without waiting, and the reported bytes equal the decrease of `DERIVED` current bytes

#### Scenario: Pinned memory survives eviction
- **WHEN** an `EXECUTION` reservation does not fit while the evictable consumers hold only pinned bytes, including a reader pinning the only rebuilt index
- **THEN** no pinned bytes are released, the reader's lookups keep returning correct offsets, and the reservation proceeds to the bounded wait

#### Scenario: Busy evictor does not block the requester
- **WHEN** an execution reservation asks for eviction while another thread is growing or evicting the cache, or loading or rebuilding the only rebuilt index
- **THEN** the eviction call returns zero or the bytes it could release without waiting, and the reservation proceeds to its retry and bounded wait

### Requirement: Minimum execution reservation per query
A query SHALL reserve one worker credit chunk per worker from `EXECUTION`, capped at the effective per-query limit, before any operator runs, and fail before execution starts when it cannot within the wait timeout; the minimum returns when its execution scope closes. While a reservation of the query waits, memory the same query releases into its minimum SHALL serve it, and the wait SHALL end as soon as the unused minimum plus the free budget cover the request.

#### Scenario: Started query keeps its minimum
- **WHEN** query A holds its minimum and query B then reserves the rest of the budget
- **THEN** query A's allocations up to its minimum succeed without waiting

#### Scenario: Admission waits or fails before execution
- **WHEN** a query starts while the free budget is smaller than its minimum, once with another query releasing enough memory before the timeout and once without
- **THEN** the first waits, obtains its minimum, and completes; the second fails with the managed memory error naming `EXECUTION`, with no operator run and no memory left reserved

#### Scenario: Sibling worker returns memory during a wait
- **WHEN** one worker waits for budget beyond the query's minimum, the rest of the budget is held by another query, and a sibling worker releases enough memory into the minimum
- **THEN** the waiting reservation succeeds within one wait poll interval; when the released memory covers only part of the request and the budget never covers the rest, it fails after the timeout and the minimum and budget return to their previous values

### Requirement: Bounded waits with managed denial
A reservation in `EXECUTION` or `CLIENT_RESULTS` that still does not fit after eviction SHALL wait for released memory up to the configured memory wait timeout (default: the contract's memory wait timeout), measured on the manager's clock, observing the query's cancellation. On timeout it SHALL fail with a managed memory error that changes no budget state. A release MUST NOT wait for any waiter.

#### Scenario: Wait succeeds after a release
- **WHEN** a reservation waits and another holder releases enough memory before the timeout
- **THEN** the reservation succeeds and the pool's wait count and total wait time increase

#### Scenario: Wait times out exactly
- **WHEN** a reservation waits under a 200 ms configured timeout and no holder releases enough memory
- **THEN** it is still waiting while the manager's clock has advanced less than 200 ms, and afterwards fails with the managed memory error, the budget's reserved total unchanged

#### Scenario: Cancellation interrupts a wait
- **WHEN** a query is cancelled while one of its workers waits for memory
- **THEN** the wait ends within one task poll interval with the query's cancellation outcome, not a memory timeout

#### Scenario: Release never blocks
- **WHEN** a holder releases memory while other threads are waiting
- **THEN** the release completes without waiting for any waiter

### Requirement: Managed memory error content
The managed memory error SHALL name the pool, the requested bytes, the budget, the free bytes, how long the reservation waited, and every holder that held bytes at the time of the denial, with the holder's name, pool, and bytes. The message SHALL be built only on the failure path. The error SHALL remain distinguishable as a memory limit denial for callers with a disclosed fallback.

#### Scenario: Diagnostic names holders
- **WHEN** a query's reservation is denied while another query and the database's derived structures hold memory
- **THEN** the error names `EXECUTION`, the requested bytes, the budget, the waited time, and both holders with their pools and bytes, and an index rebuild denied the same way treats it as a memory limit denial for its disclosed fallback

### Requirement: Lock-light admission through worker credit
Small allocations SHALL be admitted without a process-wide monitor from bounded per-worker credit reserved from the query governor, which reserves from the database budget; steady-state batches and page reads SHALL make no budget call. Unused credit SHALL count against the hard limit and the budget's `EXECUTION` usage, be bounded per worker, and return when the worker closes or a denial would otherwise occur.

#### Scenario: Hard limit holds under concurrency
- **WHEN** many workers of two queries concurrently allocate and release buffers near the limit while holding unused credit
- **THEN** outstanding bytes, unused credit included, never exceed the limit, the credit counts against its query's limit and the budget's `EXECUTION` usage, and it returns to both when the workers close

#### Scenario: Denial after reclaiming own credit
- **WHEN** a worker's request exceeds its credit and the global budget cannot supply a new credit chunk
- **THEN** the worker returns its unused credit, retries the exact request once, and on failure raises the deterministic limit error reporting credit still held by other workers

#### Scenario: Warm scan reaches the budget only at refill
- **WHEN** a warmed worker processes many same-shape batches through pooled buffers
- **THEN** the number of budget reservations made during those batches is zero, and per-batch heap allocation stays within `architecture/code-rules` "Steady-state allocation budget"

#### Scenario: Exact accounting at scope close
- **WHEN** every worker and scope of an execution has closed, including after failure or cancellation
- **THEN** current, reserved, and credit bytes are zero and the governor's totals reconcile with the per-owner allocations

### Requirement: Memory status
`memoryStatus()` SHALL be a non-blocking immutable snapshot of the budget, the effective per-query limit, Arrow-export copy bytes (interop and per reason), per pool its share, current, high-water, evictions, evicted bytes, denials, waits, and wait time, and the holders with name, pool, and bytes, and, for a database drawing from a shared budget, that budget's size, the bytes all its member databases reserve, and the number of open members. A separate section SHALL report JVM heap, metaspace, and code cache (used, committed, heap maximum), never added to the budget, and unknown when the JVM does not report one.

#### Scenario: Status after a query
- **WHEN** a query that allocated execution memory completes and its result is closed
- **THEN** `EXECUTION` current bytes return to their value before the query, its high-water mark is at least the query's peak, and the query no longer appears among the holders

#### Scenario: Status counts a denial
- **WHEN** one reservation times out in `EXECUTION`
- **THEN** the status shows one more `EXECUTION` denial and one more wait than before

#### Scenario: Status reports export copies
- **WHEN** a result with a `BOOL` column is exported and the stream is handed to the consumer
- **THEN** the status's export interop copy bytes and export copied bytes each grow by the packed bitmap bytes

#### Scenario: JVM regions are separate from the budget
- **WHEN** the memory status is taken after a query, and again when the JVM reports no code-cache pool
- **THEN** it reports heap, metaspace, and code cache figures computed apart from the pools and budget total, and in the second case the code-cache figures are unknown and the rest is unchanged

### Requirement: Leak report on database close
`Database.close()` SHALL complete every cleanup step, releasing every page-cache frame and rebuilt index before the budget closes, and then, if any holder other than a live Arrow export still holds bytes, fail with a deterministic leak diagnostic listing each such holder, its pool, and its bytes. After close the budget SHALL reject new reservations and still accept releases from holders that outlived the database.

#### Scenario: Clean close
- **WHEN** a database that ran several queries and rebuilt indexes closes after every query result was closed
- **THEN** close succeeds and every pool, `PAGE_CACHE` and `DERIVED` included, reports zero current bytes

#### Scenario: Unclosed result and late release
- **WHEN** a query result is still open when `Database.close()` runs, and is closed afterwards
- **THEN** close releases the file, indexes, and workers and then reports a leak naming `result <executionId>`, `CLIENT_RESULTS`, and its bytes; the later release succeeds and a new reservation against the closed budget is rejected deterministically

#### Scenario: Pinned frame at close is a named leak
- **WHEN** a page pin is still outstanding when the database closes
- **THEN** the leak diagnostic names the page-cache holder, `PAGE_CACHE`, and the bytes of the frames that could not be released

#### Scenario: Live export is not a leak
- **WHEN** a result whose Arrow export is not yet fully released is still held when `Database.close()` runs
- **THEN** close succeeds without listing that result's holders, and the consumer's later release returns their bytes to zero

### Requirement: Client results hold the CLIENT_RESULTS pool
Each execution SHALL create a `CLIENT_RESULTS` holder `result <executionId>` before its root pipeline starts, limited by the per-query limit, with a governor in the result-stream region mode. Root collector batches SHALL be slices of that region from their start, reserved once in region chunks, never under `EXECUTION`, never evicted. The holder SHALL close when the stream ended or closed and every taken batch was released; untaken batches are released when the stream fails or closes.

#### Scenario: Result survives query cleanup in its own pool
- **WHEN** a streaming query's production ends and its query scope and governor have closed while the consumer still holds taken batches
- **THEN** the batches are readable, `EXECUTION` is back at its value before the query, the query holder is gone, and `CLIENT_RESULTS` holds the result region's chunk bytes under `result <executionId>`, never under the query's holder

#### Scenario: Failed query has no client result bytes
- **WHEN** a query fails or is cancelled after its collector started result batches and before the consumer took any
- **THEN** its `result` holder closes and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Close returns the result's bytes
- **WHEN** the stream is closed and every batch taken from it is closed
- **THEN** `CLIENT_RESULTS` current bytes drop by the result region's chunk bytes and its holder no longer appears in the memory status

### Requirement: Statement-retained chunks hold the DERIVED pool
Chunks a prepared statement retains SHALL be owned by it and reserved in `DERIVED` through a child governor per statement cache, opened only at the statement's second execution; at most a bounded number of caches (default 64) stay open, least recently used released first. Idle chunks are unpinned and released on memory pressure; a chunk a running execution took stays pinned. A reservation that does not fit SHALL make the execution allocate per execution, without waiting.

#### Scenario: Pressure evicts idle retained state
- **WHEN** an `EXECUTION` reservation does not fit the free budget, evicting the page cache does not cover it, and a statement cache holds an idle retained chunk
- **THEN** the chunk is released, the reservation succeeds without waiting if that covers the shortfall, and the statement's next execution allocates fresh chunks

#### Scenario: Taken state survives eviction
- **WHEN** eviction runs while an execution is using a retained chunk
- **THEN** that chunk is not released, and it returns to the cache when the execution ends normally

#### Scenario: Cache policy and close
- **WHEN** a statement is executed once, more statements than the cache limit each execute twice, and the database then closes
- **THEN** the one-shot statement opens no cache, at most the limit of caches is open with the least recently used released, and close lowers `DERIVED` by every retained byte with an empty leak report

### Requirement: One owner and retainable leases
Every native buffer SHALL have exactly one memory owner and zero or more independently retainable leases; a lease is the authority for a bounded `MemorySegment` view. Owner and lease close MUST be idempotent, access through a closed lease MUST fail deterministically, and leaks SHALL be reported. Physical release SHALL follow the final authority: at once in the owner and checked-lease modes, at execution end for an execution-region member, at epoch close for a result-stream member.

#### Scenario: Owner closes before retained leases
- **WHEN** an owner closes while retained leases remain, or a consumer retains an open lease and closes the original
- **THEN** new leases are rejected, existing and retained leases keep the buffer readable, and physical release waits for the final outstanding authority

#### Scenario: Lease closes before segment access
- **WHEN** a caller requests a segment, slice, or retain through a lease that has closed
- **THEN** the request fails deterministically, and a segment obtained earlier from that lease never reads released memory in any lifetime mode

#### Scenario: Concurrent final release
- **WHEN** an owner and its retained leases close concurrently
- **THEN** the allocation is physically released exactly once with no successful lease creation after owner closure

#### Scenario: Region members released at their boundary
- **WHEN** an execution-region member, or a result-stream member with its publication retains, has its owner and every lease closed while the execution or epoch stays open
- **THEN** new leases are rejected, its bytes stay allocated, reserved and never handed out again, and they are physically released when the execution ends or the epoch closes

### Requirement: Scopes, result transfer, and cross-thread publication
Query, worker, batch, sink, page-pin, and client-result lifetimes SHALL use the owner/lease model; scope closure SHALL report outstanding non-result leases and still clean up. A result handoff SHALL retain or transfer its buffers. A task SHALL retain a buffer before publishing it to another thread with a happens-before edge; on failure, timeout, or cancellation, siblings stop and join under a finite timeout, untransferred leases and pins close, and no partial result escapes.

#### Scenario: Query closes after result handoff
- **WHEN** result buffers are transferred and the query scope then closes, or a producer retains and publishes a read-only batch before closing its local lease
- **THEN** the result stays readable until result close, the batch until the consumer lease closes, and their buffers are released afterwards

#### Scenario: Non-result lease escapes a scope
- **WHEN** a query or worker scope closes with an outstanding non-result lease
- **THEN** closure reports a leak identifying the scope and lease while still performing deterministic cleanup

#### Scenario: Cancellation during multi-worker use
- **WHEN** one worker fails while other workers hold input, output, and scratch leases
- **THEN** siblings stop within the configured timeout, every untransferred lease closes exactly once, and native bytes return to the pre-query baseline

### Requirement: Query governor under the database budget
Each query's memory governor SHALL be a child of its database's budget and reserve from `EXECUTION`; an admission SHALL succeed only when it fits both the query's limit and the database budget. Admitted bytes SHALL stay reserved until physically released; closed execution-region members stay reserved until the execution ends. Result bytes are held by the result's `CLIENT_RESULTS` holder, not the query's.

#### Scenario: Query limit denies first
- **WHEN** a reservation fits the database budget but exceeds the query's own limit
- **THEN** it is denied immediately with the limit error and the database budget is unchanged

#### Scenario: Budget denies a query within its limit
- **WHEN** a reservation fits the query's limit but not the database budget after eviction and the bounded wait
- **THEN** it fails with the managed memory error and the governor's outstanding total is unchanged

#### Scenario: Closed region bytes stay reserved
- **WHEN** an execution-region member closes while its execution continues
- **THEN** its bytes stay reserved under the query's governor and the database budget, and are returned when the execution ends

### Requirement: Admission reserves the allocated capacity
Before allocating a buffer, admission SHALL reserve exactly the capacity the serving allocator returns for the request, and an allocation whose capacity differs from its reservation SHALL fail deterministically. That failure SHALL NOT occur for any request size the allocator serves.

#### Scenario: Sizes around the rounding boundary
- **WHEN** owners allocate 3 bytes, 2^24−1, 2^24 and 2^24+1 bytes, and 24,250,000 bytes from an allocator whose chunk size is 16 MiB, and then close
- **THEN** each reservation equals its buffer's capacity (4, 2^24, 2^24, 2^24+1, and 24,250,000), every allocation succeeds, and the governor's current bytes return to zero

### Requirement: Owner-level segment lifetime
In the owner lifetime mode each owner SHALL create at most one segment scope, shared by its leases, closed at physical release before the final native reference is dropped. Region members SHALL share their region's scope instead: one per execution, one per result-stream epoch, or one per spill unit, closed before the native references of its chunks or buffers are dropped. Creating or closing a lease MUST NOT create or close a segment scope.

#### Scenario: Leases share one segment scope
- **WHEN** an owner hands out, retains, and closes many leases in the owner mode
- **THEN** the arena-creation counter increases by at most one for that owner and lease close performs no arena close

#### Scenario: Saved segment after physical release
- **WHEN** a caller saves a segment from a lease or an execution-region member and uses it after the owner and every lease have closed, or after the execution has ended
- **THEN** the access fails because the segment scope closed before the memory was released

#### Scenario: Saved segment while other authority remains
- **WHEN** a caller saves a segment from a lease, closes that lease, and uses the segment while another lease keeps the allocation alive
- **THEN** the access reads the still-allocated bytes in the owner and region modes; it is a contract violation that the checked-lifetime mode detects

### Requirement: Lifetime modes per governor
A query execution governor SHALL use the execution-region mode unless the execution options turn it off; client-result governors (a query's result, a session-table export) SHALL use the result-stream region mode in `CLIENT_RESULTS`; page-cache, derived and statement-retained governors use one scope per owner. A checked-lifetime mode, selected per execution and never through global state, SHALL give each lease its own scope closed with the lease and use no region.

#### Scenario: Default modes
- **WHEN** a query executes with default options and a session table is exported
- **THEN** the execution governor is in the execution-region mode, and the query's and the export's result governors are in `CLIENT_RESULTS`, in the result-stream region mode, with no execution region

#### Scenario: Saved segment misuse detected
- **WHEN** checked-lifetime mode is enabled and a caller uses a segment after closing the lease it came from, while another lease keeps the allocation alive
- **THEN** the access fails deterministically

#### Scenario: Modes agree on correct code
- **WHEN** the ownership, race, leak, pool, cancellation, and allocation-budget suites run in the owner, checked-lease, execution-region, and result-stream region modes, and with the execution region turned off
- **THEN** every result, diagnostic, and counter other than arena and region counts is identical, and with the region off every owner of the execution governor has a scope of its own

### Requirement: Grouped buffers under one owner
Buffers allocated and released together in one scope MAY share one owner over one allocation as group members: ranges at 64-byte offsets with bounded segments, reading as fresh buffers of their layout, under the owner/lease model and the governor's lifetime mode (in a region, one slice). A growing buffer SHALL leave the group. Exporting a member SHALL expose only its range and keep the group accounted until released; a group moves to a result as a whole.

#### Scenario: Member access is bounded and fresh
- **WHEN** a group of vector buffers is allocated, one per supported vector layout, and a caller writes one byte past a member's segment
- **THEN** every member reads as a fresh buffer of its layout (zeroed values, initial validity, zeroed tails), and the access fails without changing the neighbour

#### Scenario: Saved member segment after release
- **WHEN** a caller saves the segment of one member, and the group's owner and every lease close in the owner or checked-lifetime mode, or the group's execution ends in the execution-region mode
- **THEN** access through the saved segment fails deterministically

#### Scenario: Published member keeps the group alive
- **WHEN** one member is exported as an Arrow buffer and the group's owner and every lease then close
- **THEN** the exported buffer reads exactly the member's range until the export is released, the group's bytes stay accounted until then, and afterwards they return to the governor

#### Scenario: Growth leaves the group and transfer moves it
- **WHEN** a vector's variable-length data grows beyond its initial allocation, and a scope holding a group is transferred to a result scope
- **THEN** the grown buffer has its own owner, the replaced one is released at once (in a region: marked closed and released at execution end or epoch close), the other buffers stay grouped, and the transferred group stays readable until the result closes and is released once

#### Scenario: Owner counters reconcile with groups
- **WHEN** the instrumented lifecycle test allocates, reuses, transfers, and closes grouped and ungrouped buffers
- **THEN** owner allocations and releases, retains and releases, and arena creations and closes reconcile, and current owned native bytes return to baseline

### Requirement: Execution region lifetime mode
In the execution-region mode, workers SHALL allocate bounded, 64-byte-aligned slices of region chunks under one shared segment scope per execution, with no lock or atomic per buffer. A slice SHALL read as a fresh buffer, SHALL NOT be handed out twice in one execution, and SHALL keep its owner's authority, leases, and leak reporting. At execution end the governor SHALL close the scope, then release the chunks, then return the bytes.

#### Scenario: One arena close per execution
- **WHEN** a multi-operator query runs in the execution-region mode with 1 and 4 workers
- **THEN** the execution's arena creations and closes are each one plus the number of owners excluded from the region

#### Scenario: Slices are bounded
- **WHEN** a caller reads or writes one byte past the end of a slice's segment
- **THEN** the access fails deterministically and the neighbouring slice's bytes are unchanged

#### Scenario: Cancellation releases the region
- **WHEN** an execution in the execution-region mode is cancelled while workers allocate
- **THEN** after the siblings join, the execution's scope closes, every chunk is released, and the governor's balance returns to zero

### Requirement: Execution region exclusions and cap
Buffers outliving the execution, first allocations at or above a size threshold, spillable state outside a unit, allocations whose new chunk passes the query limit, and first allocations once the region's member bytes handed out, open or closed, reach a cap SHALL use an owner arena, counted by reason. A grown buffer's replacement SHALL stay a member at any size while those bytes plus it fit the cap; a first write into an empty buffer is not growth. Members SHALL NOT be exported or transferred.

#### Scenario: Cap bounds pinned memory
- **WHEN** an execution repeatedly allocates and closes transient buffers until the bytes its region handed out reach the cap, or grows a buffer whose replacement would pass the cap
- **THEN** later allocations and that replacement use owner arenas released at once when closed, counted with the cap reason, and the closed-but-unreleased high-water stays at most the cap plus one chunk

#### Scenario: Members open at the cap
- **WHEN** an execution holds region members open while the bytes its region handed out reach the cap, allocates more, and then closes them all
- **THEN** the allocations after the cap use owner arenas counted with the cap reason, and the closed-but-unreleased high-water stays at most the cap plus one chunk

#### Scenario: Size, limit and spill fallbacks
- **WHEN** an execution allocates a first buffer above the size threshold, a small allocation that the remaining query limit admits but not a new chunk, and spillable consumer state outside a spill unit that it then spills
- **THEN** each uses an owner arena counted with the size, limit, or spillable reason, and their bytes return at once when closed or spilled, before the execution ends

#### Scenario: Growth stays in the region
- **WHEN** an execution grows a buffer to above the size threshold, or writes the first bytes into an empty UTF-8 data region, while the bytes its region handed out are far below the cap
- **THEN** the new buffer is a region member, no fallback is counted, and the replaced bytes stay reserved until the execution ends

#### Scenario: Region member cannot be exported
- **WHEN** code attempts to export or transfer an execution-region member to a client result
- **THEN** the attempt fails deterministically before any export structure is created

### Requirement: Shared arenas bounded by plan and morsels
The shared arenas an execution creates and closes, over its execution, client result, and export, SHALL be bounded by a plan-shaped part plus a bounded number per morsel claimed, one per allocation the execution region's cap excludes, one per spill unit and per spillable allocation outside one, and one per retention cap of closed result bytes. They SHALL NOT grow with the pages, segments, rows, or batches read or produced within a morsel or a stream below those caps.

#### Scenario: One-row lookup at two scales
- **WHEN** the same primary-key lookup with string outputs, with or without one hop, returns one row over a database and over one more than ten times larger, in the default execution-region mode
- **THEN** each execution closes exactly one shared arena, its execution region's, at both scales

#### Scenario: Result arenas independent of rows
- **WHEN** a one-row lookup and a 100 000-row export with a string column run through the Arrow C stream, and the export also through the Java result, with 1 and 4 workers
- **THEN** each execution closes exactly one `CLIENT_RESULTS` arena, its result-stream region's, and no result buffer takes an arena of its own

#### Scenario: Growing state below the cap
- **WHEN** an execution grows hash or aggregate state geometrically while its closed-but-unreleased bytes stay below the cap
- **THEN** the execution closes exactly one execution arena

### Requirement: Result-stream region lifetime mode
A client result's buffers (batches, their growth, and export buffers for them) SHALL be bounded, zeroed slices at 64-byte offsets of chunks sharing one segment scope per epoch, never handed out twice, keeping their owner's authority, leases, and leak reporting; closing a member's last authority only marks it closed. A publication retain SHALL take an Arrow reference restricted to the member's range and keep member and epoch open until it closes. Members SHALL NOT move to another result.

#### Scenario: Batches share one arena per stream
- **WHEN** a result of many batches is produced and every batch is closed, and the result's governor then closes
- **THEN** the region opens exactly one arena, the batch closes close none and keep their bytes reserved as closed-but-unreleased, and the governor's close closes the arena once and returns the balance to zero

#### Scenario: Close orders
- **WHEN** a result's batches are closed before the stream's token, the stream's token is released before the batches, or batches, publication retains and the stream's token are released interleaved
- **THEN** in every order the region's arena closes exactly once, after the last authority, and the holder's balance returns to zero

#### Scenario: Saved segments and bounds
- **WHEN** members of several sizes are allocated, a caller writes one byte past a member's end, and a caller saves a member's segment and uses it after closing the member while its epoch is open and again after the epoch closed
- **THEN** members are zeroed and disjoint, the out-of-range write fails, the first saved access reads the never-reused slice, and the second fails deterministically

#### Scenario: Publication
- **WHEN** a member is published, its owner closes, and the export is read and then released, and code attempts to transfer a scope holding a member to another result
- **THEN** the export reads exactly the member's bytes until released, the epoch stays open until then, and the transfer fails with a message naming the result-stream region

### Requirement: Result-stream region epochs and fallbacks
When an epoch's closed bytes reach the retention cap (default: a quarter of the result limit, at least one chunk, at most 64 MiB), the next allocation SHALL retire it and open a new epoch (retention-cap reason); a retired epoch closes with its last member, the current one with the holder. A request at or above the cap SHALL use an owner arena (size reason), one whose chunk passes the result limit an owner arena (limit reason), no epoch, and one between a chunk and the cap its own chunk.

#### Scenario: Retention cap
- **WHEN** a consumer keeps one batch and closes every later one until the closed bytes pass the retention cap many times
- **THEN** the region opens a new epoch at each cap, each retired epoch without the kept batch closes at once, the kept batch's epoch closes when that batch closes, and the closed-but-unreleased bytes stay at most the cap plus the largest member per open epoch

#### Scenario: An empty retired epoch closes at once
- **WHEN** every member of an epoch is closed by the time the epoch reaches the cap
- **THEN** the next allocation retires and closes that epoch, and at most one epoch stays reserved

#### Scenario: Fallbacks
- **WHEN** a request is at least the retention cap, a request is twice the chunk size, and, under a limit below one chunk, a small request is made
- **THEN** the first uses an owner arena counted with the size reason, the second is a region member, and the third uses an owner arena counted with the limit reason and opens no epoch

### Requirement: Result-stream region close and release
Closing an epoch SHALL close its segment scope, then drop its chunks' native references, then return its bytes. Chunks SHALL be drawn outside the region's monitor, so a release never waits behind a budget wait. A release SHALL be thread-safe, SHALL NOT wait on a lock held across execution or I/O, SHALL close an epoch it empties on the releasing thread, and SHALL NOT call into the consumer. A holder closing with open members SHALL keep the region allocated and report a leak.

#### Scenario: Releases from foreign threads
- **WHEN** publication retains of many members are closed from several threads while the producer still allocates
- **THEN** every slice is released exactly once, arenas closed equal arenas opened and stay far below the number of members, and the bytes reconcile to zero

#### Scenario: Open members at the end
- **WHEN** the holder's governor closes while a published member is still open
- **THEN** the close fails with the open bytes, the region's chunks stay allocated and accounted, and a later close after the member is released returns them

### Requirement: Closed child scopes leave their parent
A scope SHALL keep only its open children registered: a child that closes SHALL leave its parent's registration at once, so the scope objects a long-lived scope holds scale with its open children, not with every run, block or read-back it ever opened. Closing the parent SHALL still close every child that is open.

#### Scenario: Closed children leave a long-lived parent
- **WHEN** an operator scope creates ten thousand child scopes, one per run, closes all but one, and then closes
- **THEN** only the open child stays registered with the operator scope, and the operator's close closes it and its owner

### Requirement: Spill units
An operator SHALL be able to mark a scope as one spill unit: spillable state it spills or drops as a whole, whose owners close with the scope or before it. An accumulate run's table and a hash-table partition's chunks and stores since its last seal SHALL each be one spill unit. Under an execution region its members SHALL be reserved and sized like owner allocations and SHALL share one segment scope per unit; they SHALL NOT be exported or transferred to a result.

#### Scenario: One arena per unit, bytes returned when the scope closes
- **WHEN** a spill-unit scope allocates 40 buffers, first allocations and grown replacements, closes half of them, and then closes, while its execution continues
- **THEN** one segment scope is created and none is closed until the scope closes, the closed buffers' bytes stay reserved and allocated until then, and at the scope's close every byte returns to the governor and the allocator with one segment-scope close

#### Scenario: Spilled hash-table runs return their units
- **WHEN** a worker's hash-table partitions in the execution-region mode are sealed into runs and every run is spilled
- **THEN** the execution's reserved bytes fall by at least the runs' bytes before the execution ends, with one segment-scope close per run

#### Scenario: Unit members cannot be exported
- **WHEN** code attempts to export a spill-unit member or transfer its scope to a client result
- **THEN** the attempt fails deterministically before any export structure is created and nothing moves

### Requirement: Spill-unit caps
A spill-unit scope's allocation SHALL use an owner arena counted with the spillable reason, released at once when closed, when it is at or above the region's size threshold, when the member bytes handed out to units not yet closed, open or closed, would pass the unit cap, or, for a grown buffer's replacement, when the grown member bytes handed out to those units would pass a quarter of the unit cap. So SHALL a spillable allocation outside a unit. The default unit cap SHALL be a quarter of the execution's effective limit, without the region cap's 64 MiB floor, because closed members' bytes stay reserved until their unit closes and would otherwise leave a query under a small limit too little room for its later spillable state.

#### Scenario: The default unit cap has no floor
- **WHEN** the default execution-region settings are taken for a 28 MiB and a 4 GiB limit
- **THEN** the region caps are 64 MiB and 1 GiB and the unit caps 7 MiB and 1 GiB

#### Scenario: Size, cap and growth-cap fallbacks
- **WHEN** a spill-unit scope allocates a buffer at the size threshold, grown replacements past a quarter of the unit cap, and first allocations past the unit cap (1 MiB under a region cap of 1 GiB), and a spillable scope that is not a unit, or a child of a unit's scope, allocates
- **THEN** each of those uses an owner arena counted with the spillable reason and released at once when closed, and a unit opened after the first unit closed starts from empty caps

### Requirement: Spill units return their bytes before the execution ends
A closed member's bytes SHALL stay reserved until its unit closes. The unit SHALL close when its scope has closed and its last member is released, on the releasing thread, or when the execution ends with no member open; it SHALL close its segment scope before its buffers are freed and their bytes return. A unit with open members at execution end SHALL stay allocated and be reported as a leak.

#### Scenario: A lease held elsewhere keeps the unit
- **WHEN** a member is leased into another scope, its unit's scope closes, and the lease later closes on another thread
- **THEN** the bytes stay reserved and readable until the lease closes, and then return with the unit's one segment-scope close

#### Scenario: Saved segment after the unit closed
- **WHEN** a caller saves a member's segment and uses it after the unit closed
- **THEN** the access fails because the unit's segment scope closed before the memory was released

#### Scenario: Racing releases close each unit once
- **WHEN** many units each have members leased into another scope, and their leases and their scopes close concurrently on different threads
- **THEN** every unit closes exactly once and every byte returns

#### Scenario: Leaked unit at execution end
- **WHEN** a member is still leased when its execution ends
- **THEN** ending the execution fails, the unit's bytes stay allocated and reserved, and they return when the last lease closes

### Requirement: Engine-owned native memory
Every native buffer of the engine (owners, region chunks, spill-unit buffers, page frames, export structures) SHALL be allocated by the engine's own allocator: C library `aligned_alloc` with 64-byte alignment and `free`, both FFM downcalls bound once per process, with no bundled native code. A buffer SHALL carry an atomic reference count and be freed exactly once, by its last reference. Allocation sizes SHALL keep the rounding policy of the reservation rules (powers of two below 16 MiB, whole requests above). No production module other than the optional Arrow Java adapter SHALL depend on Arrow Java; Arrow Java MAY wrap engine bytes in tests, and never owns or frees them.

#### Scenario: Allocation and release
- **WHEN** buffers of 1 byte, 64 bytes, 2^24 − 1 and 2^24 + 1 bytes are allocated, retained twice, and released in any order
- **THEN** each address is a multiple of 64, its capacity follows the rounding policy, it is freed once at the last release, and the allocator's outstanding bytes return to zero

#### Scenario: No Arrow Java in the engine
- **WHEN** the module descriptors and the runtime classpath of the engine modules are inspected
- **THEN** no engine module requires an `org.apache.arrow` module, and only the `arrow` adapter's runtime classpath holds an Arrow artifact

### Requirement: Shared process budget
A process-level shared budget SHALL be an optional bound over the budgets of several databases of one process: each member database keeps its own budget, pools, holders and status, its budget is the smaller of its configured budget and the shared budget, and every reservation it admits SHALL also be counted in the shared budget, so the bytes of all members never exceed the shared budget at any observed instant. A reservation SHALL be admitted only when it fits both its database budget (and, for an evictable pool, the pool's share) and the shared budget; a release SHALL return its bytes to both without a lock and without waiting. A non-evictable reservation that does not fit the shared budget SHALL first ask its own database's evictors for the shortfall, as in "Execution evicts before waiting", then the evictable pools of the other members in the order they joined, and then wait as in "Bounded waits with managed denial", where a release in any member can end the wait. An evictable reservation that does not fit the shared budget SHALL be denied at once without evicting any member's memory. A database SHALL join the shared budget when its budget is created and leave it when its budget closes; bytes a closed member still holds, such as live exports, SHALL stay counted until they are released. The managed memory error of a member SHALL also name the shared budget and its free bytes. The shared budget has no close.

#### Scenario: Members together stay within the shared budget
- **WHEN** two databases with budgets of 800 bytes share a budget of 1,000 bytes, the first holds 700 execution bytes, and the second reserves 400 and then 300 execution bytes
- **THEN** the 400-byte reservation is denied with the managed memory error naming the shared budget of 1,000 bytes and 300 free bytes and leaves no bytes reserved, the 300-byte reservation succeeds, and the shared total is 1,000 bytes

#### Scenario: Execution evicts another member's cache
- **WHEN** two members of a 1,000-byte shared budget hold 400 unpinned page-cache bytes (first) and 300 execution plus 100 unpinned derived bytes (second), and the second reserves 450 execution bytes
- **THEN** the second's derived bytes are evicted first, then 150 bytes of the first's cache, the first's page-cache eviction count and evicted bytes grow by one and 150, and the reservation succeeds without waiting

#### Scenario: A cache reservation does not evict another member
- **WHEN** the shared budget cannot fit a page-cache reservation of one member while another member holds unpinned cache bytes
- **THEN** the reservation is denied at once, its pool's denial count grows, and the other member's cache keeps its bytes

#### Scenario: A release in one member ends a wait in another
- **WHEN** a member's execution reservation waits for the shared budget and another member releases enough bytes
- **THEN** the wait ends with the reservation admitted within one poll interval

#### Scenario: Membership follows the database
- **WHEN** a member closes while one of its results is a live export, and the export is released later
- **THEN** the member count drops at close, the export's bytes stay in the shared total until the release, and then return

#### Scenario: Databases share a budget through the API
- **WHEN** two databases are opened through the Java API with one shared budget of 256 MiB and each runs a query
- **THEN** the budget reports two databases and at most 256 MiB used while they run, one database after the first closes, and no database and 0 bytes after both close; a shared budget below the minimum database budget fails with `LBJ-client-invalid-argument`
