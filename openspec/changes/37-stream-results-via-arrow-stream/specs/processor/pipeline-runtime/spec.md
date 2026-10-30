# Spec Delta

## ADDED Requirements

### Requirement: Root results stream in batches
The root result collector SHALL publish its rows as a sequence of result batches through a bounded hand-off, while the root pipeline runs. Pipelines the root pipeline depends on SHALL still finish and finalize before it starts. A result batch SHALL hold at most a fixed maximum of rows and SHALL own its buffers, including its own string offsets, starting at zero, and string bytes.

#### Scenario: First batch before the last row
- **WHEN** a single-pipeline scan over many node groups runs with one worker and the consumer takes the first batch
- **THEN** the first batch is available while the scan has not yet produced its last morsel

#### Scenario: Build side completes first
- **WHEN** a hash-join plan streams its result
- **THEN** no result batch is published before the build pipeline finished and finalized

#### Scenario: Batches concatenate to the result
- **WHEN** a plan streams its result with one worker
- **THEN** the batches, concatenated in hand-off order, equal the rows the plan returned before streaming, in the same order

#### Scenario: Per-batch string buffers
- **WHEN** a result with a `STRING` column streams in several batches
- **THEN** each batch's first string offset is zero and its string bytes hold only the bytes of its own rows

### Requirement: Hand-off backpressure
The hand-off SHALL hold at most a fixed number of published, untaken batches. A worker that has a full batch while the hand-off is full SHALL park after that batch, keeping its operator state, and SHALL NOT occupy a scheduler thread while parked. A parked worker SHALL resume when the consumer takes a batch.

#### Scenario: Slow consumer bounds memory
- **WHEN** a query whose result is many times larger than the hand-off capacity streams to a consumer that takes one batch and then pauses
- **THEN** the result bytes held under the result's holder stay below the hand-off capacity plus one batch per worker, until the consumer resumes

#### Scenario: Parked workers free scheduler threads
- **WHEN** a streaming query's workers are parked on a full hand-off, and a second query runs on the same database
- **THEN** the second query completes without waiting for the first query's consumer

#### Scenario: Resume preserves the stream
- **WHEN** a high-degree extend parks in the middle of an adjacency list and later resumes
- **THEN** every edge is emitted exactly once, in adjacency order

### Requirement: Bounded stream waits
Every wait of a streaming execution SHALL be bounded. A consumer waiting for a batch SHALL wait at most until the query deadline, which covers the time from execution start until the root pipeline has published its last batch, including time spent parked. A stream whose production passes the deadline SHALL fail with the stable execution-timeout diagnostic at the next batch request.

#### Scenario: Consumer pause past the deadline
- **WHEN** a consumer takes one batch and then waits longer than the query timeout before requesting the next one, while production is unfinished
- **THEN** the next request fails with `LBJ-processor-execution-timeout`, and every untaken batch is released

#### Scenario: Finished production has no deadline
- **WHEN** production finished and every remaining batch is in the hand-off, and the consumer waits longer than the query timeout before taking them
- **THEN** the consumer takes every remaining batch and then the end of the stream

### Requirement: Stream errors after the first batch
A failure, cancellation, or timeout that happens after batches were taken SHALL end the stream: the next batch request SHALL fail with the stable diagnostic of the first failure, every untaken batch SHALL be released without being delivered, and batches already taken SHALL stay valid until they are closed.

#### Scenario: Evaluation error mid-stream
- **WHEN** an evaluation error happens after the consumer took the first batch
- **THEN** the next batch request fails with that error's stable diagnostic and failing operator, the first batch stays readable, and later requests fail the same way

#### Scenario: Cancellation while waiting
- **WHEN** a consumer waits for a batch and another thread cancels the execution
- **THEN** the wait ends with the stable cancellation diagnostic within the join timeout

### Requirement: Closing a stream early
Closing a stream before its end SHALL cancel the execution, release every untaken batch, and wait for production to stop within the join timeout. A close that times out SHALL fail with the stable execution-timeout diagnostic, and production SHALL then release its state itself when it stops. Batches already taken SHALL stay valid until closed.

#### Scenario: Close after one batch
- **WHEN** a consumer takes one batch of a multi-batch stream and closes the stream
- **THEN** the close returns after every worker stopped, native bytes, page pins, and leases other than the taken batch return to their baselines, and the taken batch stays readable

#### Scenario: Close with parked workers
- **WHEN** a stream whose workers are all parked is closed
- **THEN** the close returns without waiting for the query deadline, and the query scope reports no leak

### Requirement: Execution resources end with production
The snapshot, the query scope, the query governor, the operator shared states, and the connection's execution slot of a streaming execution SHALL be released exactly once, as soon as production ends by completion, failure, cancellation, or timeout, without waiting for the consumer to take the remaining batches.

#### Scenario: Connection reusable before the stream is drained
- **WHEN** production of a stream finished while untaken batches remain in the hand-off
- **THEN** the query's `EXECUTION` holder is gone, the snapshot is released, and the same connection can execute another query

#### Scenario: Database close with a parked stream
- **WHEN** a database is closed while one of its streams has parked workers and untaken batches
- **THEN** the stream's production is cancelled and its execution resources are released without waiting for the consumer, and the stream's next batch request fails with the stable cancellation diagnostic

### Requirement: Root sink allocation per result batch
Building result batches SHALL allocate native buffers only when a worker starts a new result batch, at most one set of column buffers per batch, sized from the worker's previous batch. Per pipeline batch appended, the root sink SHALL allocate no Java object per row and no native buffer, except when a growing string column grows geometrically.

#### Scenario: Steady-state streaming allocation
- **WHEN** a fixed-width result of many result batches streams with one worker
- **THEN** the native allocations equal the number of result batches times the buffers per batch, and per-thread heap bytes per pipeline batch stay within the documented shell constant

## MODIFIED Requirements

### Requirement: First-error propagation and cancellation
The first failure of any worker SHALL be the execution's error. It SHALL cancel sibling workers, and every worker SHALL be joined within a finite timeout. External cancellation and timeouts SHALL behave the same way. No batch SHALL be delivered after the failure, and no partial result of a non-root pipeline SHALL be used. Workers SHALL observe cancellation at least once per batch and once per morsel.

#### Scenario: Worker failure
- **WHEN** one worker raises an evaluation error while others are scanning
- **THEN** the execution fails with that error and the failing operator's ID, and every worker stops

#### Scenario: Cancellation
- **WHEN** a running multi-worker execution is cancelled
- **THEN** it fails with the stable cancellation diagnostic within the configured timeout

#### Scenario: Join timeout
- **WHEN** the workers do not all stop within one join timeout after cancellation
- **THEN** execution fails with a deterministic timeout diagnostic naming the pipeline instead of waiting indefinitely, and any earlier first error is kept with it

#### Scenario: Failure discards untaken batches
- **WHEN** a worker fails while published batches are still untaken in the hand-off
- **THEN** none of those batches is delivered, and their bytes are released

### Requirement: Cleanup on every path
After success, failure, cancellation, or timeout, every worker-local state, sink state, page pin, and non-result lease SHALL be released exactly once. The snapshot SHALL be released, and governor and scope balances SHALL return to their pre-execution baselines, except for result batches that were taken by the consumer.

#### Scenario: Balances after failure
- **WHEN** an execution fails midway with several workers
- **THEN** native bytes, page pins, and open leases return to their baselines, and the query scope reports no leak

#### Scenario: Result outlives execution
- **WHEN** a consumer took batches of an execution that then ended and released its query scope
- **THEN** every taken batch stays readable until it is closed, and its buffers are released then

### Requirement: Bounded result-set reuse
Each worker SHALL create one bounded set of result sets and vectors for its pipeline, when the worker starts, and SHALL reuse that set for every batch of the pipeline. Its storage SHALL be admitted by the memory governor and released when the worker ends. In steady state, operators SHALL allocate no Java object per row and no native buffer or heap array per batch, except the root result collector's buffers of a new result batch, as specified for root sink allocation. A pipeline whose operators need result states of several shapes MAY draw them from a bounded pool (the `common/vector-memory` reusable bounded buffer pools); taking a pooled set MUST NOT add a lock or other synchronization per batch on the worker's path.

#### Scenario: Steady-state allocation budget
- **WHEN** each implemented operator processes many same-shape batches
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records no allocation after warm-up other than the root collector's result batches

#### Scenario: One result set per worker and pipeline
- **WHEN** a pipeline runs to completion on several workers over many batches
- **THEN** each worker creates its result sets, chunks, and vectors once, before its first batch, reuses the same ones for every batch, and closes them exactly once when it ends
- **AND** after warm-up, once each chunk state's two reusable selection scratches have their buffers, the worker makes no further result-set allocation between batches

### Requirement: Result ordering
With one worker, a result SHALL list rows in source morsel order and batch order, across batches in hand-off order, and repeated runs SHALL produce the same order. With several workers, only the multiset of rows SHALL be guaranteed, unless an ordering operator in the plan declares an order.

#### Scenario: Single-worker determinism
- **WHEN** a plan without an ordering operator runs twice with one worker
- **THEN** both results list identical rows in identical order, in identical batches

### Requirement: Execution profile
Execution SHALL report, per operator: wall time, morsels, batches, output rows, selected rows, expansions, flattened rows, bytes read, decompressed, and copied, index mode, SIMD and scalar rows, and cancellation checks. Per pipeline it SHALL report wall time, CPU time summed over its workers, its memory high-water, and the sum of every operator counter over its operators. Counters SHALL be worker-local primitives merged when a worker finishes. A worker that parks and resumes SHALL add the CPU time of every run segment, on whichever thread it ran, and the profile SHALL be complete once production ends.

#### Scenario: Counters match work
- **WHEN** a scan–extend–result plan executes on the benchmark fixture database
- **THEN** the scan's output rows equal the visible node count, the extend's expansions equal the edges traversed, and the result's rows equal the result row count

#### Scenario: Profile independent of worker count
- **WHEN** the same plan runs with one worker and with several workers
- **THEN** row, expansion, and morsel totals are equal

#### Scenario: Resumed worker CPU time
- **WHEN** a streaming query's worker parks and resumes several times with one worker
- **THEN** the root pipeline's CPU time is the sum of the CPU time of every run segment, and its row and batch counters equal those of the same query read without pauses
