# Spec Delta

## MODIFIED Requirements

### Requirement: Read-only snapshot execution
Execution SHALL acquire one read-only snapshot over clean committed files before any task starts and thread it through every scan and lookup. Acquisition SHALL validate the checkpoint fingerprint and refuse a stale or changed database, then refuse pending WAL or shadow artifacts, before any task starts. Write transactions, MVCC, local storage, undo, commit, and rollback SHALL remain placeholders.

#### Scenario: Pending WAL refused
- **WHEN** execution is requested on a database directory that has a pending WAL artifact
- **THEN** it fails with the stable pending-WAL diagnostic before any worker runs, and no file is modified

#### Scenario: Write transaction requested
- **WHEN** a write transaction or a commit is requested
- **THEN** it fails with the stable write-transaction placeholder diagnostic

#### Scenario: Change between queries with no artifact left
- **WHEN** the data file is rewritten after one query ended and no WAL, frozen WAL, or shadow file remains, and a second query is executed
- **THEN** the second query fails with `LBJ-storage-database-changed` before any worker runs, and the database is stale

#### Scenario: Changed file and pending artifact together
- **WHEN** the data file was rewritten and a WAL file is present when a snapshot is requested
- **THEN** acquisition fails with `LBJ-storage-database-changed` and the database is stale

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
- **THEN** the next batch request fails with `LBJ-storage-database-changed`, every untaken batch is released, the first batch stays readable, and page pins and leases other than the taken batch return to their baselines

## ADDED Requirements

### Requirement: Results are validated before publication
The root result collector SHALL validate the checkpoint fingerprint before it publishes each result batch to the hand-off and before end-of-stream is published. Validation SHALL run on the publishing thread after every read that contributed to the batch. On a mismatch the batch and end-of-stream SHALL NOT be published, and the execution SHALL fail with `LBJ-storage-database-changed`.

#### Scenario: Change during a streaming query
- **WHEN** a page of the data file is rewritten while a streaming query's root pipeline is running
- **THEN** no batch whose validation follows the rewrite reaches the consumer, the stream fails with `LBJ-storage-database-changed`, and the database is stale

#### Scenario: Zero-row query sees the change
- **WHEN** a query that returns no rows runs while the data file is rewritten after its snapshot was acquired
- **THEN** the stream fails with `LBJ-storage-database-changed` instead of ending successfully

#### Scenario: Unchanged file publishes normally
- **WHEN** queries run against a database whose file no process writes
- **THEN** their results equal the results before checkpoint detection was added

### Requirement: Validation cost per published batch
Validating before publication SHALL allocate at most a small documented constant of heap objects per published batch and nothing per row, and SHALL allocate no native memory. A parked worker that re-offers an already validated batch SHALL NOT validate it again.

#### Scenario: Validation allocation budget
- **WHEN** a fixed-width result of many result batches streams with one worker on a warmed database
- **THEN** per-thread heap bytes per published batch exceed the existing root-sink budget by at most the documented validation constant, and native allocations are unchanged

### Requirement: Checkpoint validation in the execution profile
The execution profile SHALL count, per execution, the fingerprint validations run and the mismatches found, including the validation at snapshot acquisition.

#### Scenario: Counts match publications
- **WHEN** a query on an unchanged database publishes N result batches and then ends
- **THEN** its profile reports N + 2 validations (acquisition, each batch, end-of-stream) and zero mismatches

#### Scenario: Mismatch is counted
- **WHEN** a streaming query fails at a batch publication because the database changed
- **THEN** its profile, read once production ended, reports exactly one mismatch
