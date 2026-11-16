# Spec Delta

## ADDED Requirements

### Requirement: One checkpoint validation per execution
An execution SHALL validate the checkpoint fingerprint once, at snapshot acquisition, before any task starts. The root result collector SHALL NOT validate before it publishes a result batch, and production SHALL NOT validate before end-of-stream. A change of the data file while a query runs therefore SHALL NOT fail that query; the next snapshot acquisition SHALL refuse it. The execution profile SHALL count the one validation under the root collector.

#### Scenario: Counts per execution
- **WHEN** a query on an unchanged database publishes N result batches and then ends, with one worker or with several
- **THEN** its profile reports one fingerprint validation

#### Scenario: Change while a query streams
- **WHEN** the data file is rewritten in place while a query's root pipeline is running
- **THEN** that query delivers its remaining batches and ends successfully, and the next snapshot acquisition fails with `LBJ-storage-database-changed` and marks the database stale

### Requirement: Exclusive reads hold a shared lock while queries run
Under `exclusiveReads`, a query's snapshot acquisition SHALL take or join the database's shared record lock on the data file before it validates the fingerprint, and the last query to end SHALL release it. Acquisitions outside a query, such as open and statistics collection, SHALL NOT take it. When the lock cannot be taken, the query SHALL run without it and the fallback SHALL be counted.

#### Scenario: Same rows
- **WHEN** a query runs on a database opened with `exclusiveReads`
- **THEN** its rows equal those of the same query without the option, its profile counts one fingerprint validation, and no lock remains once it ended

#### Scenario: A writer holds its lock
- **WHEN** another process holds a write lock on the data file and a query starts under `exclusiveReads`
- **THEN** the query runs without the lock and the fallback is counted; the same holds on a filesystem without record locks

## MODIFIED Requirements

### Requirement: Stream errors after the first batch
A failure, cancellation, or timeout that happens after batches were taken SHALL end the stream: the next batch request SHALL fail with the stable diagnostic of the first failure, every untaken batch SHALL be released without being delivered, and batches already taken SHALL stay valid until they are closed.

#### Scenario: Evaluation error mid-stream
- **WHEN** an evaluation error happens after the consumer took the first batch
- **THEN** the next batch request fails with that error's stable diagnostic and failing operator, the first batch stays readable, and later requests fail the same way

#### Scenario: Cancellation while waiting
- **WHEN** a consumer waits for a batch and another thread cancels the execution
- **THEN** the wait ends with the stable cancellation diagnostic within the join timeout

#### Scenario: Database changed mid-stream
- **WHEN** the data file is rewritten in place after the consumer took the first batch of a multi-batch stream
- **THEN** the stream is not failed by the change: it delivers its remaining batches and ends, page pins and leases return to their baselines, and the next query fails with `LBJ-storage-database-changed` at snapshot acquisition

### Requirement: Fingerprint checks borrow their header page
A checkpoint fingerprint check during an execution SHALL read the header page into scratch lent from the database file's bounded pool, not into a page allocated per check.

#### Scenario: Repeated checks
- **WHEN** executions validate the checkpoint fingerprint at their snapshot acquisitions, one after another
- **THEN** no check allocates a page-sized heap array once the pool holds a page

## REMOVED Requirements

### Requirement: Results are validated before publication
**Reason**: Change 131.1 validates the checkpoint fingerprint once per execution, at snapshot acquisition. Validating before every published batch and before end-of-stream cost about 13 % of a one-row query's CPU and still could not prevent a mixed read; a caller that needs a stable file while a query runs opens the database with `exclusiveReads`.
**Migration**: Use `One checkpoint validation per execution` and `Exclusive reads hold a shared lock while queries run`.

### Requirement: Validation cost per published batch
**Reason**: No validation runs per published batch since change 131.1.
**Migration**: The allocation bound of a validation at acquisition stays covered by `Fingerprint validation names the changed components` and `Fingerprint checks borrow their header page`.

### Requirement: Checkpoint validation in the execution profile
**Reason**: With one validation per execution there is no mismatch an execution can count: a mismatch at acquisition fails the query before it has a profile.
**Migration**: Use `One checkpoint validation per execution`, which counts the one validation.
