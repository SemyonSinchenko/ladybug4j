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
and the budget.

#### Scenario: Default budget
- **WHEN** a database opens with default options
- **THEN** its budget equals 80 percent of the physical memory reported for the process, and the memory status reports that value

#### Scenario: Explicit budget
- **WHEN** a database opens with an explicit budget of 256 MiB and a per-query limit of 4 GiB
- **THEN** the memory status reports a budget of 256 MiB and an effective per-query limit of 256 MiB

#### Scenario: Invalid budget
- **WHEN** a database is opened with a zero or negative budget
- **THEN** open fails with a deterministic argument error before any file is opened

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
memory wait timeout. A wait SHALL observe the query's cancellation. On timeout the reservation
SHALL fail with a managed memory error that changes no budget state.

#### Scenario: Wait succeeds after a release
- **WHEN** a reservation waits and another holder releases enough memory before the timeout
- **THEN** the reservation succeeds and the pool's wait count and total wait time increase

#### Scenario: Wait times out
- **WHEN** a reservation waits and no holder releases enough memory within a 200 ms configured timeout
- **THEN** it fails no earlier than 200 ms and within 5 s, with the managed memory error, and the budget's reserved total is unchanged by the attempt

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
per-query limit, and for each pool its share, current bytes, high-water bytes, eviction count,
evicted bytes, denial count, wait count, and total wait time, plus the current holders. Taking a
snapshot MUST NOT block reservations or releases.

#### Scenario: Status after a query
- **WHEN** a query that allocated execution memory completes and its result is closed
- **THEN** `EXECUTION` current bytes return to their value before the query, its high-water mark is at least the query's peak, and the query no longer appears among the holders

#### Scenario: Status counts a denial
- **WHEN** one reservation times out in `EXECUTION`
- **THEN** the status shows one more `EXECUTION` denial and one more wait than before

### Requirement: Leak report on database close
`Database.close()` SHALL complete every cleanup step and then, if any holder still holds bytes in
the budget, fail with a deterministic leak diagnostic listing each such holder, its pool, and its
bytes. After close, the budget SHALL reject new reservations and SHALL still accept releases from
holders that outlived the database.

#### Scenario: Clean close
- **WHEN** every query result has been closed before `Database.close()`
- **THEN** close succeeds and every pool reports zero current bytes

#### Scenario: Unclosed result at close
- **WHEN** a query result is still open when `Database.close()` runs
- **THEN** close finishes releasing the file, indexes, and workers and then reports a leak naming the result's query holder, its pool, and its bytes

#### Scenario: Late release after close
- **WHEN** the leaked result from the previous scenario is closed after the database closed
- **THEN** the release succeeds, the holder's bytes return to zero, and a new reservation against the closed budget is rejected deterministically

### Requirement: No manager call on steady-state batches
Steady-state batch processing SHALL make no call into the database budget. Workers SHALL reach the
budget only when their bounded credit is refilled or returned, and the hierarchy database budget,
query governor, worker credit SHALL keep the existing steady-state allocation budgets.

#### Scenario: Warm scan reaches the budget only at refill
- **WHEN** a warmed worker processes many same-shape batches through pooled buffers
- **THEN** the number of budget reservations made during those batches is zero, and measured per-batch heap allocation is unchanged from before this change
