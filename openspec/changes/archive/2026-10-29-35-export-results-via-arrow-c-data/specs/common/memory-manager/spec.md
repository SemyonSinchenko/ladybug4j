# Spec Delta

## MODIFIED Requirements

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
