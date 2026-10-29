# Spec Delta

## ADDED Requirements

### Requirement: Shared database file handles survive thread interrupts
An interrupt of any thread SHALL NOT close, invalidate, or reopen a database's shared file handle. That includes a worker, a query caller, or a client thread, interrupted while it reads a page or before. A page read never fails because some other thread was interrupted. The handle is closed only when the database closes.

#### Scenario: Worker interrupted during page reads
- **WHEN** a worker thread is interrupted repeatedly while it issues page-cache misses against an open database
- **THEN** later queries on the same database return the same results as on a freshly opened database, and the page cache reports no failed reads caused by a closed handle

#### Scenario: Caller interrupted during open-time and finalize reads
- **WHEN** the thread that runs a query is interrupted while it reads pages on the caller side
- **THEN** that query either completes or fails with the stable cancellation diagnostic, and the next query on the same database succeeds

#### Scenario: Interrupt flag is preserved
- **WHEN** a thread with a pending interrupt reads a page
- **THEN** the read completes and the thread's interrupt status is still set afterwards

### Requirement: One handle per database file for its lifetime
A database SHALL read its data file through exactly one open file handle, opened read-only at database open and closed once at database close. No read path MAY open a second handle to the same file while the database is open. Closing any handle to the file would release a process-wide POSIX lock that a later change holds on that file.

#### Scenario: No handle churn
- **WHEN** a database is opened, queried by several concurrent connections, interrupted, and closed
- **THEN** exactly one handle to the data file was opened and closed by the database, and it was never reopened

### Requirement: Interrupts during page waits report cancellation
A thread interrupted while it waits for another reader to load a page, or for the page-cache frame lock, SHALL fail with a cancellation error that the execution layer reports as the stable cancellation diagnostic. It MUST NOT report a format error, and it SHALL restore the thread's interrupt status.

#### Scenario: Interrupted page wait
- **WHEN** a thread waiting for a page that another reader is loading is interrupted
- **THEN** its query fails with `LBJ-processor-execution-cancelled`, not with an invalid-format diagnostic, and the loading reader's page is still published to later readers
