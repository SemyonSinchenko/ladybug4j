# Spec Delta

## ADDED Requirements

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
When a query succeeds, the bytes its result retains SHALL move from the query's `EXECUTION` holder to a new `CLIENT_RESULTS` holder named `result <executionId>`. The move SHALL leave the budget total unchanged, MUST NOT wait or evict, and SHALL complete before the result is returned. The bytes SHALL stay under that holder, never evicted, until the result closes.

#### Scenario: Result survives query cleanup in its own pool
- **WHEN** a query returns a result and its query scope and governor have closed
- **THEN** the result's rows are readable, `EXECUTION` current bytes have returned to their value before the query, the query holder is gone, and `CLIENT_RESULTS` holds the result's bytes under `result <executionId>`

#### Scenario: Move does not change the total
- **WHEN** a query result's bytes move from `EXECUTION` to `CLIENT_RESULTS`
- **THEN** the budget's reserved total immediately after the move equals the total immediately before it, and no wait, denial, or eviction is counted

#### Scenario: Failed query has no client result bytes
- **WHEN** a query fails or is cancelled after its collector buffered rows
- **THEN** no `result` holder is created for it and `CLIENT_RESULTS` current bytes are unchanged

#### Scenario: Close returns the result's bytes
- **WHEN** the result is closed
- **THEN** `CLIENT_RESULTS` current bytes drop by the result's bytes and its holder no longer appears in the memory status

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

## MODIFIED Requirements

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
- **THEN** close finishes releasing the file, indexes, and workers and then reports a leak naming the result's holder `result <executionId>`, the pool `CLIENT_RESULTS`, and its bytes

#### Scenario: Late release after close
- **WHEN** the leaked result from the previous scenario is closed after the database closed
- **THEN** the release succeeds, the holder's bytes return to zero, and a new reservation against the closed budget is rejected deterministically

#### Scenario: Rebuilt indexes are not a leak
- **WHEN** a database that rebuilt indexes closes after every result was closed
- **THEN** close releases every rebuilt index before the budget closes, succeeds, and `DERIVED` reports zero current bytes
