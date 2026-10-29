# Spec Delta

## ADDED Requirements

### Requirement: Cooperative cancellation without thread interrupts
Cancellation, query timeouts, join timeouts, and scheduler shutdown at database close SHALL stop workers only through the cancellation flag. No execution path MAY interrupt a worker thread. A worker that has not stopped within the join timeout is abandoned: it keeps running until it next observes the flag.

#### Scenario: Join timeout leaves the database usable
- **WHEN** a query times out with a worker that is still reading pages after the join timeout
- **THEN** the query fails with `LBJ-processor-execution-timeout`, the abandoned worker is never interrupted, and the next query on the same database returns correct results

#### Scenario: Database close with running workers
- **WHEN** a database is closed while a cancelled query still has workers reading pages
- **THEN** no worker thread is interrupted, the workers stop after observing cancellation, and close releases the file handle once

### Requirement: Interrupted query callers fail with cancellation
When the thread that runs a query is interrupted, the query SHALL fail with the stable cancellation diagnostic or complete normally, MUST NOT fail with a storage format or internal-state diagnostic, and SHALL keep the caller's interrupt status set.

#### Scenario: Caller interrupted during shared-state construction
- **WHEN** a query caller is interrupted while it builds shared operator state that reads pages
- **THEN** the query fails with `LBJ-processor-execution-cancelled` or completes, and the caller's interrupt status is set when the call returns
