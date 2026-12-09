# memory-manager Specification

## Purpose

Defines the single database-wide memory budget: its size, its four named pools, how queries and
long-lived structures reserve from it, the borrowing and eviction rule between pools, bounded
waits with managed denials, and the status and leak reporting a database exposes.

## Requirements

### Requirement: One database memory budget
Each open database SHALL own exactly one memory budget. Every engine reservation made on behalf of
that database SHALL draw from it, and the sum of all pool usage MUST NOT exceed the budget at any
observed instant. No production code path SHALL create a second, independent budget for data-sized
memory.

#### Scenario: Budget holds under concurrent queries
- **WHEN** several connections of one database run queries concurrently whose combined demand exceeds the budget
- **THEN** the total reserved across all pools never exceeds the budget at any sampled instant, and every query either completes or fails with the managed memory error

#### Scenario: Databases are independent
- **WHEN** two databases are open in one process
- **THEN** each has its own budget, and a reservation in one never counts against or waits on the other

### Requirement: Budget size
The budget SHALL be configurable per database. By default it SHALL be the contract's default
budget percentage of the physical memory visible to the process. A configured budget MUST be
positive, and the effective per-query limit SHALL be the smaller of the configured per-query limit
and the budget. By default the per-query limit SHALL be unlimited, so the effective per-query limit
is the budget; a per-query limit MAY be configured per database.

#### Scenario: Default budget
- **WHEN** a database opens with default options
- **THEN** its budget equals 80 percent of the physical memory reported for the process, and the memory status reports that value

#### Scenario: Explicit budget
- **WHEN** a database opens with an explicit budget of 256 MiB and a per-query limit of 4 GiB
- **THEN** the memory status reports a budget of 256 MiB and an effective per-query limit of 256 MiB

#### Scenario: Invalid budget
- **WHEN** a database is opened with a zero or negative budget
- **THEN** open fails with a deterministic argument error before any file is opened

#### Scenario: Default per-query limit
- **WHEN** a database opens with an explicit budget of 24 GiB and no per-query limit
- **THEN** the memory status reports an effective per-query limit of 24 GiB

### Requirement: Named pools
The budget SHALL be divided into exactly four named pools, `PAGE_CACHE`, `EXECUTION`,
`CLIENT_RESULTS`, and `DERIVED`, each with a share taken from the contract's default pool
percentages. Every reservation SHALL name one pool, and current and high-water usage SHALL be
accounted per pool.

#### Scenario: Pool shares
- **WHEN** a database opens with a budget of 1000 MiB
- **THEN** the memory status lists the four pools with shares of 400, 400, 100, and 100 MiB for `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, and `DERIVED`

#### Scenario: Per-pool accounting
- **WHEN** reservations are made and released in two different pools
- **THEN** each pool's current bytes equal its own outstanding reservations, each pool's high-water mark is its own maximum, and the total equals the sum of the pools

### Requirement: Evictable pools are capped and never wait
`PAGE_CACHE` and `DERIVED` SHALL be evictable pools. A reservation in an evictable pool SHALL be
admitted only when it fits both the pool's share and the free budget. Otherwise it SHALL be denied
immediately, without waiting and without evicting memory of any other pool.

#### Scenario: Evictable pool reaches its share
- **WHEN** a `DERIVED` reservation would raise the pool above its share while the budget still has free bytes
- **THEN** the reservation is denied immediately with the managed memory error, and no other pool's usage changes

#### Scenario: Cache never evicts execution
- **WHEN** execution and client results hold most of the budget and a `PAGE_CACHE` reservation does not fit the free budget
- **THEN** the reservation is denied immediately and no execution or client-result bytes are released

### Requirement: Execution borrows from evictable pools
`EXECUTION` and `CLIENT_RESULTS` SHALL be bounded only by the budget, not by their shares. When a
reservation in either pool does not fit the free budget, the manager SHALL first ask the
registered evictable consumers of `PAGE_CACHE` and then `DERIVED` to release unpinned memory, and
SHALL retry before waiting. Eviction MUST NOT release memory that a consumer reports as pinned.

#### Scenario: Execution grows past its share
- **WHEN** no other pool holds memory and a query reserves more than the `EXECUTION` share but less than the budget
- **THEN** the reservation succeeds without waiting

#### Scenario: Execution evicts cache
- **WHEN** an `EXECUTION` reservation does not fit and a registered `PAGE_CACHE` consumer holds enough unpinned bytes
- **THEN** the consumer is asked to release at least the shortfall, the reservation succeeds, and the pool's eviction count and evicted bytes increase

#### Scenario: Pinned memory survives eviction
- **WHEN** an `EXECUTION` reservation does not fit and the evictable consumers hold only pinned bytes
- **THEN** no pinned bytes are released and the reservation proceeds to the bounded wait

### Requirement: Minimum execution reservation per query
A query SHALL reserve its minimum execution memory from `EXECUTION` before any operator runs. The
minimum SHALL be one worker credit chunk per worker of the query, capped at the effective
per-query limit. A query that cannot obtain its minimum within the wait timeout SHALL fail before
execution starts. The minimum SHALL be returned when the query's execution scope closes.

#### Scenario: Started query keeps its minimum
- **WHEN** query A holds its minimum and query B then reserves the rest of the budget
- **THEN** query A's allocations up to its minimum succeed without waiting

#### Scenario: Admission waits for the minimum
- **WHEN** a query starts while the free budget is smaller than its minimum and another query releases enough memory before the timeout
- **THEN** the starting query waits, obtains its minimum, and runs to completion

#### Scenario: Admission fails before execution
- **WHEN** a query cannot obtain its minimum within the wait timeout
- **THEN** it fails with the managed memory error naming `EXECUTION`, no operator of that query has run, and no memory of that query remains reserved

### Requirement: Bounded waits with managed denial
A reservation in `EXECUTION` or `CLIENT_RESULTS` that still does not fit after eviction SHALL wait
for released memory up to the configured memory wait timeout, whose default is the contract's
memory wait timeout. A wait SHALL observe the query's cancellation. The timeout SHALL be measured on
the manager's clock, the system clock unless a test injects another. On timeout the reservation
SHALL fail with a managed memory error that changes no budget state.

#### Scenario: Wait succeeds after a release
- **WHEN** a reservation waits and another holder releases enough memory before the timeout
- **THEN** the reservation succeeds and the pool's wait count and total wait time increase

#### Scenario: Wait times out
- **WHEN** a reservation waits under a 200 ms configured timeout, no holder releases enough memory, and the manager's clock passes the timeout
- **THEN** it fails with the managed memory error, and the budget's reserved total is unchanged by the attempt

#### Scenario: Wait does not end early
- **WHEN** a reservation waits under a 200 ms configured timeout and the manager's clock has advanced less than that
- **THEN** the reservation is still waiting

#### Scenario: Cancellation interrupts a wait
- **WHEN** a query is cancelled while one of its workers waits for memory
- **THEN** the wait ends within one task poll interval with the query's cancellation outcome, not a memory timeout

#### Scenario: Release never blocks
- **WHEN** a holder releases memory while other threads are waiting
- **THEN** the release completes without acquiring a lock and without waiting for any waiter

### Requirement: Managed memory error content
The managed memory error SHALL name the pool, the requested bytes, the budget, the free bytes, how
long the reservation waited, and every holder that held bytes at the time of the denial, with the
holder's name, pool, and bytes. The message SHALL be built only on the failure path. The error
SHALL remain distinguishable as a memory limit denial for callers with a disclosed fallback.

#### Scenario: Diagnostic names holders
- **WHEN** a query's reservation is denied while another query and the database's derived structures hold memory
- **THEN** the error names `EXECUTION`, the requested bytes, the budget, the waited time, and both holders with their pools and bytes

#### Scenario: Fallback still recognises the denial
- **WHEN** an index rebuild is denied by the budget
- **THEN** the rebuild's existing disclosed fallback treats it as a memory limit denial

### Requirement: Memory status
A database SHALL expose `memoryStatus()`, an immutable snapshot of the budget, the effective
per-query limit, the bytes copied by the Arrow exports handed out so far (interop bytes, and bytes
over every copy reason), and for each pool its share, current bytes, high-water bytes, eviction
count, evicted bytes, denial count, wait count, and total wait time, plus the current holders.
Taking a snapshot MUST NOT block reservations or releases.

#### Scenario: Status after a query
- **WHEN** a query that allocated execution memory completes and its result is closed
- **THEN** `EXECUTION` current bytes return to their value before the query, its high-water mark is at least the query's peak, and the query no longer appears among the holders

#### Scenario: Status counts a denial
- **WHEN** one reservation times out in `EXECUTION`
- **THEN** the status shows one more `EXECUTION` denial and one more wait than before

#### Scenario: Status reports export copies
- **WHEN** a result with a `BOOL` column is exported and the stream is handed to the consumer
- **THEN** the status's export interop copy bytes and export copied bytes each grow by the packed bitmap bytes

### Requirement: Leak report on database close
`Database.close()` SHALL complete every cleanup step and then, if any holder other than a live Arrow export still holds bytes in
the budget, fail with a deterministic leak diagnostic listing each such holder, its pool, and its
bytes. After close, the budget SHALL reject new reservations and SHALL still accept releases from
holders that outlived the database.

#### Scenario: Clean close
- **WHEN** every query result has been closed before `Database.close()`
- **THEN** close succeeds and every pool reports zero current bytes

#### Scenario: Unclosed result at close
- **WHEN** a query result is still open when `Database.close()` runs
- **THEN** close finishes releasing the file, indexes, and workers and then reports a leak naming the result's holder `result <executionId>`, the pool `CLIENT_RESULTS`, and its bytes

#### Scenario: Late release after close
- **WHEN** the leaked result from the previous scenario is closed after the database closed
- **THEN** the release succeeds, the holder's bytes return to zero, and a new reservation against the closed budget is rejected deterministically

#### Scenario: Rebuilt indexes are not a leak
- **WHEN** a database that rebuilt indexes closes after every result was closed
- **THEN** close releases every rebuilt index before the budget closes, succeeds, and `DERIVED` reports zero current bytes

#### Scenario: Live export is not a leak
- **WHEN** a result whose Arrow export is not yet fully released is still held when `Database.close()` runs
- **THEN** close succeeds without listing that result's holders, and the consumer's later release returns their bytes to zero

### Requirement: No manager call on steady-state batches
Steady-state batch processing SHALL make no call into the database budget. Workers SHALL reach the
budget only when their bounded credit is refilled or returned, and the hierarchy database budget,
query governor, worker credit SHALL keep the existing steady-state allocation budgets.

#### Scenario: Warm scan reaches the budget only at refill
- **WHEN** a warmed worker processes many same-shape batches through pooled buffers
- **THEN** the number of budget reservations made during those batches is zero, and per-batch heap allocation stays within the steady-state budget of `common/vector-memory`

### Requirement: Page cache holds the PAGE_CACHE pool
Each database's page cache SHALL be the only production holder of `PAGE_CACHE`. It SHALL register as that pool's evictor when the database opens. A page-cache reservation denied at the pool share or the free budget SHALL make the cache reuse its own unpinned frames and MUST NOT wait.

#### Scenario: Cache grows only within its share
- **WHEN** scans read more distinct pages than the `PAGE_CACHE` share holds while the rest of the budget is free
- **THEN** `PAGE_CACHE` current bytes never exceed the share, the cache reuses unpinned frames, and no other pool's usage changes

#### Scenario: Cache denial never waits
- **WHEN** execution holds the free budget and the page cache needs a new frame
- **THEN** the cache reuses an unpinned frame of its own without waiting, and execution's reserved bytes are unchanged

### Requirement: Page cache eviction is non-blocking
When the budget asks the page cache to evict, the cache SHALL release only unpinned frame memory, SHALL report exactly the bytes it released, and MUST return without waiting for pins, loads, or other evictions; when it cannot evict without waiting it SHALL report zero bytes.

#### Scenario: Eviction reports released bytes
- **WHEN** an execution reservation makes the page cache evict
- **THEN** the bytes the cache reports equal the decrease of `PAGE_CACHE` current bytes, and the pool's evicted-bytes counter grows by that amount

#### Scenario: Busy cache does not block the requester
- **WHEN** an execution reservation asks for eviction while another thread is growing or evicting the cache
- **THEN** the eviction call returns without waiting, and the reservation proceeds to its retry and bounded wait

### Requirement: Page cache released before budget close
`Database.close()` SHALL release every page-cache frame before it closes the budget, so a clean close reports zero `PAGE_CACHE` bytes. Frames still pinned at close SHALL be reported as a leak under the page-cache holder.

#### Scenario: Clean close empties the cache pool
- **WHEN** a database that ran several queries closes after every result was closed
- **THEN** close succeeds and `PAGE_CACHE` reports zero current bytes

#### Scenario: Pinned frame at close is a named leak
- **WHEN** a page pin is still outstanding when the database closes
- **THEN** the leak diagnostic names the page-cache holder, `PAGE_CACHE`, and the bytes of the frames that could not be released

### Requirement: Rebuilt indexes hold the DERIVED pool
Each database's index store SHALL hold every byte of its rebuilt indexes, including their scan scratch, in `DERIVED` under one holder named `rebuilt indexes`. It SHALL register as that pool's evictor when the database opens. Planner statistics state SHALL stay in `DERIVED` under its own holder. Like every evictable pool, a denied `DERIVED` reservation MUST NOT wait.

#### Scenario: Rebuild bytes appear under the derived holder
- **WHEN** a query's primary-key lookup rebuilds an index
- **THEN** the memory status shows the index's bytes under the `rebuilt indexes` holder in `DERIVED`, and the query's `EXECUTION` holder does not include them

#### Scenario: Derived share caps rebuilds
- **WHEN** a rebuild would raise `DERIVED` above its share while the rest of the budget is free
- **THEN** the reservation is denied without waiting, no other pool's usage changes, and the index discloses its fallback as the indexes capability specifies

### Requirement: Derived eviction is non-blocking and pin-safe
When the budget asks the index store to evict, the store SHALL release only rebuilt indexes that no reader pins, least recently pinned first, SHALL report exactly the bytes it released, and MUST return without waiting for readers, loads, or other evictions. When it cannot evict without waiting it SHALL report zero bytes.

#### Scenario: Execution evicts a rebuilt index
- **WHEN** an `EXECUTION` reservation does not fit, the page cache has no unpinned bytes, and an unpinned rebuilt index holds enough bytes
- **THEN** the index is released, the reservation succeeds without waiting, the reported bytes equal the decrease of `DERIVED` current bytes, and the `DERIVED` eviction count and evicted bytes grow by that amount

#### Scenario: Pinned index survives eviction
- **WHEN** an `EXECUTION` reservation does not fit while a reader pins the only rebuilt index
- **THEN** the index is not released, the reader's lookups keep returning correct offsets, and the reservation proceeds to its bounded wait

#### Scenario: Busy slot does not block the requester
- **WHEN** eviction is asked for while another thread is loading or rebuilding the only rebuilt index
- **THEN** the eviction call returns zero without waiting, and the reservation proceeds to its retry and bounded wait

### Requirement: Client results hold the CLIENT_RESULTS pool
Each execution SHALL create a `CLIENT_RESULTS` holder named `result <executionId>` before its root pipeline starts, limited by the per-query limit, whose governor is in the result-stream region mode. The root collector's result batches SHALL be slices of that region from the moment a batch is started, reserved at the granularity of the region's chunks, never evicted. The holder SHALL close when the stream has ended or closed and every batch taken from it was released; untaken batches SHALL be released when the stream fails or closes.

#### Scenario: Result survives query cleanup in its own pool
- **WHEN** a query's production ends and its query scope and governor have closed while the consumer still holds taken batches
- **THEN** the taken batches are readable, `EXECUTION` current bytes have returned to their value before the query, the query holder is gone, and `CLIENT_RESULTS` holds the result region's chunk bytes, at least the batches' bytes, under `result <executionId>`

#### Scenario: Move does not change the total
- **WHEN** a streaming query's root collector starts, fills, and publishes result batches
- **THEN** each batch's bytes are reserved once, within the result region's chunks, under `result <executionId>` and never under the query's `EXECUTION` holder

#### Scenario: Failed query has no client result bytes
- **WHEN** a query fails or is cancelled after its collector started result batches and before the consumer took any
- **THEN** its `result` holder closes and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Close returns the result's bytes
- **WHEN** the stream is closed and every batch taken from it is closed
- **THEN** `CLIENT_RESULTS` current bytes drop by the result region's chunk bytes and its holder no longer appears in the memory status

### Requirement: Memory status lists open results
The memory status SHALL list each open query result as its own holder with its name `result <executionId>`, pool `CLIENT_RESULTS`, and current bytes, so the bytes of several open results are attributable one by one.

#### Scenario: Two open results
- **WHEN** two queries return results that are both still open
- **THEN** the memory status lists two `CLIENT_RESULTS` holders with the two execution IDs, and their bytes sum to the pool's current bytes

### Requirement: JVM memory reported separately
The memory status SHALL report the JVM's heap (used, committed, and maximum), metaspace (used and committed), and code cache (used and committed) as a separate section read from the JVM's management interface. These values MUST NOT be added to the budget, to any pool's counters, or to the budget total, and a value the JVM does not report SHALL appear as unknown rather than zero.

#### Scenario: JVM regions are separate from the budget
- **WHEN** the memory status is taken after a query
- **THEN** it reports heap, metaspace, and code cache figures, and the sum of the pools' current bytes and the budget total are computed without them

#### Scenario: Unreported region
- **WHEN** the JVM reports no code-cache memory pool
- **THEN** the code-cache figures are reported as unknown and the rest of the status is unchanged

### Requirement: Waiting reservations see their query's minimum
While a reservation of a query waits for the database budget, memory that the same query releases back into its minimum SHALL be available to that waiting reservation. The wait SHALL end as soon as the query's unused minimum plus the free budget cover the request, and MUST NOT time out or be denied while they do.

#### Scenario: Sibling worker returns memory during a wait
- **WHEN** one worker of a query waits for budget beyond the query's minimum, the rest of the budget is held by another query, and a sibling worker of the same query releases enough memory into the minimum to cover the request
- **THEN** the waiting reservation succeeds within one wait poll interval and no managed memory error is raised

#### Scenario: Minimum not enough
- **WHEN** a reservation waits and the memory its query releases into the minimum covers only part of the request, and the free budget never covers the rest
- **THEN** the reservation fails with the managed memory error after the wait timeout, and the query's minimum and the budget return to their values before the reservation

### Requirement: Statement-retained chunks hold the DERIVED pool
Data chunks retained by a prepared statement SHALL be owned by the statement and reserved in the `DERIVED` pool through a child governor per statement cache, and the database SHALL register one evictor of every cache's idle chunks. An idle retained chunk SHALL be unpinned and released when the manager asks for memory; a chunk taken by a running execution SHALL be pinned until it is returned. A reservation that does not fit the pool SHALL make the execution allocate that chunk per execution instead, without waiting. A statement SHALL open its cache only at its second execution, the database SHALL keep at most 64 caches and release the least recently used beyond that, and closing the database SHALL release every retained byte.

#### Scenario: Pressure evicts idle retained state
- **WHEN** an `EXECUTION` reservation does not fit the free budget, evicting the page cache does not cover it, and a statement cache holds an idle retained chunk
- **THEN** the chunk is released, the reservation succeeds without waiting if that covers the shortfall, and the statement's next execution allocates fresh chunks

#### Scenario: Taken state survives eviction
- **WHEN** eviction runs while an execution is using a retained chunk
- **THEN** that chunk is not released, and it returns to the cache when the execution ends normally

#### Scenario: Close releases
- **WHEN** a database whose prepared statements hold retained chunks closes
- **THEN** the `DERIVED` pool's usage falls by every retained byte and the leak report is empty

#### Scenario: One-shot statements retain nothing
- **WHEN** a statement is prepared and executed once
- **THEN** no retained-chunk cache is opened for it

### Requirement: Memory classes
With spilling on, every byte a query reserves in `EXECUTION` SHALL be one of three classes: spillable, held by a registered consumer's runs; pinned, held by state that a reader of the current or a later pipeline needs in memory; or working, everything else. The class SHALL be set by the operator that owns the memory, and the memory status SHALL report each query's bytes per class.

#### Scenario: Classes add up
- **WHEN** a query with a test consumer, a pinned finalized state and running workers is sampled during execution
- **THEN** the memory status reports its spillable, pinned and working bytes, and their sum equals the query's reserved execution bytes

### Requirement: Fair grants from measured bytes
With spilling on, the database SHALL give each live spillable consumer a grant, the most bytes it may hold. Grants SHALL be computed from measured bytes only: the budget, the client-result bytes, every query's pinned and working bytes, and every consumer's bytes. A planner estimate SHALL NOT be an input. The room left after client results, pinned and working bytes SHALL be shared max-min fairly: evenly between the queries that have live consumers, then evenly between a query's consumers, each capped by its query limit, with the unused part of a share given to the others. Grants SHALL be recomputed when a query, pipeline or consumer starts or ends, when state is pinned or unpinned, and when a consumer reaches its grant, and never per batch.

#### Scenario: Two queries share the room
- **WHEN** two queries each run a test consumer that wants more than half the room
- **THEN** each consumer's grant is half the room, both complete by spilling, and neither query fails for memory

#### Scenario: A small consumer leaves its share to others
- **WHEN** one query's consumer holds 1 MiB and another query's consumer wants most of the room
- **THEN** the second consumer's grant is the room minus the first consumer's bytes, and it does not spill while that room is free

#### Scenario: First come does not take everything
- **WHEN** a query's consumer has borrowed most of the room and a second query then starts a consumer
- **THEN** the first consumer's grant falls to its fair share, its borrowed bytes are spilled, and the second consumer obtains its fair share without failing

### Requirement: A consumer at its grant spills itself
A spillable consumer SHALL declare an upper bound of one batch's growth, and SHALL check at each batch boundary, before the batch grows its state, that its open run plus that growth stays within half its fair share and its bytes plus that growth stay within its grant. When its open run plus that growth passes half its fair share, or a seal was requested, it SHALL seal; when its bytes plus that growth pass its grant, it SHALL ask for more and, when refused, spill its own sealed runs on its own thread until its bytes plus that growth fit its grant. The room SHALL be computed after setting aside one batch's growth of every consumer. A consumer SHALL NOT wait for memory and SHALL NOT wait for another operator to spill. Keeping open runs within half the fair share leaves sealed runs that a reservation denied on the consumer's own thread, in the middle of a batch, can spill, and sealing only for the open run keeps runs from shrinking to one batch while a consumer stays at its grant.

#### Scenario: Consumer stays within its grant
- **WHEN** a test consumer appends ten times its grant under a fixed budget
- **THEN** its bytes never exceed its grant plus one batch's growth, it never enters a memory wait, and it completes with every appended value read back

#### Scenario: Consumers at their grants leave room for their next batch
- **WHEN** two queries' consumers grow concurrently until each holds its whole grant
- **THEN** each next batch still fits the budget, both complete by spilling, and neither waits until the memory wait timeout

#### Scenario: A denial in the middle of a batch finds sealed runs
- **WHEN** one aggregate worker holds its whole grant and its own thread's reservation is denied at the query limit in the middle of a batch
- **THEN** the reservation spills the worker's sealed runs and succeeds, and the query completes

### Requirement: Denied reservations free spillable memory themselves
With spilling on, a reservation that the query limit or the budget denies SHALL, before it fails or waits, spill sealed, unpinned runs on its own thread until the shortfall is covered: first bytes borrowed beyond fair shares, then its own query's runs above their grants, then any run of its own query, largest first. It SHALL NOT push another query below its fair share. It SHALL ask consumers whose bytes are in open runs above their grants to seal at their next batch boundary. A reservation denied at the query limit while other threads are spilling its query's runs SHALL wait for those spills to end, under the memory wait timeout, and then retry, since their bytes return to the query when they end. While it waits, every poll SHALL first spill runs that became spillable. It SHALL fail with the managed memory error only when the wait times out with no spillable run left.

#### Scenario: Every worker denied at once
- **WHEN** all workers of a query with test consumers are denied in the same instant, with one scheduler thread per worker and no spare thread
- **THEN** the query completes by spilling, within one memory wait timeout, and no worker fails for memory

#### Scenario: Saturated scheduler
- **WHEN** every scheduler thread is waiting for memory and the runs that would free memory belong to workers whose tasks have ended
- **THEN** the waiting threads spill those runs themselves and every query completes, without a thread becoming free first

#### Scenario: Query limit denial spills
- **WHEN** a reservation passes the query limit while the query's consumers hold sealed runs
- **THEN** the runs are spilled on the requesting thread, the reservation succeeds, and no memory error is raised

#### Scenario: No spillable memory left
- **WHEN** several queries run at a budget smaller than their working memory together, with nothing spillable
- **THEN** each query either completes or fails with the managed memory error within its wait timeout, and none hangs

#### Scenario: A denial while another worker spills
- **WHEN** an aggregate worker's reservation is denied at the query limit while another worker of the query is writing a run to a spill file
- **THEN** the reservation waits for that spill, retries, and succeeds, and the query completes

### Requirement: Pipeline start reserves each consumer's minimum
With spilling on, a pipeline with spillable consumers SHALL start only when each of its consumers can obtain the minimum run size within the room. Otherwise the start SHALL wait, under the memory wait timeout and observing cancellation, and then fail with the managed memory error naming the minimum, before any worker of the pipeline runs.

#### Scenario: Room too small at start
- **WHEN** a pipeline with 16 test consumers starts while the room is below 16 minimum runs, and no other query releases memory
- **THEN** it fails after the wait timeout with the managed memory error naming the minimum run size, and none of its workers ran

### Requirement: Spill options of a database
A database SHALL take a spill directory, absent by default, and a spill quota in bytes, 0 by default meaning no quota, as options next to its memory budget, and SHALL report them in its memory status.

#### Scenario: Options reported
- **WHEN** a database opens with a spill directory and a 1 GiB quota
- **THEN** its memory status reports the directory, a quota of 1,073,741,824 bytes and zero spill bytes
