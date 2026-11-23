## MODIFIED Requirements

### Requirement: First-error propagation and cancellation
The first failure of any worker SHALL be the execution's error. It SHALL cancel sibling workers, and every worker SHALL be joined within a finite timeout. External cancellation and timeouts SHALL behave the same way. A join timeout after cancellation SHALL NOT replace the first error: the execution SHALL fail with its first error and carry the join timeout as a suppressed cause. No batch SHALL be delivered after the failure, and no partial result of a non-root pipeline SHALL be used. Workers SHALL observe cancellation at least once per batch and once per morsel.

#### Scenario: Worker failure
- **WHEN** one worker raises an evaluation error while others are scanning
- **THEN** the execution fails with that error and the failing operator's ID, and every worker stops

#### Scenario: Cancellation
- **WHEN** a running multi-worker execution is cancelled
- **THEN** it fails with the stable cancellation diagnostic within the configured timeout

#### Scenario: Join timeout
- **WHEN** the workers do not all stop within one join timeout after cancellation
- **THEN** the execution fails with its first error, the cancellation or a failure recorded before it, instead of waiting indefinitely, and carries the deterministic timeout diagnostic naming the pipeline as a suppressed cause

#### Scenario: Failure discards untaken batches
- **WHEN** a worker fails while published batches are still untaken in the hand-off
- **THEN** none of those batches is delivered, each is released at once and exactly once, the result's region keeps at most the batch window (the hand-off capacity, a full and a filling batch per worker, and the taken batch) plus, per open epoch, the retention cap and one batch, and every result byte returns once the stream and the last taken batch close

### Requirement: Cleanup on every path
After success, failure, cancellation, or timeout, every worker-local state, sink state, page pin, and non-result lease SHALL be released exactly once. The snapshot SHALL be released, and governor and scope balances SHALL return to their pre-execution baselines, except for the result's holder: its taken batches stay valid until closed, and the bytes of released or discarded result batches return when their result-stream region epoch closes, at the latest when the stream and its last batch close.

#### Scenario: Balances after failure
- **WHEN** an execution fails midway with several workers
- **THEN** native bytes, page pins, and open leases return to their baselines, and the query scope reports no leak

#### Scenario: Result outlives execution
- **WHEN** a consumer took batches of an execution that then ended and released its query scope
- **THEN** every taken batch stays readable until it is closed, and its buffers are released then

### Requirement: Hand-off backpressure
The hand-off SHALL hold at most a fixed number of published, untaken batches. A worker that has a full batch while the hand-off is full SHALL park after that batch, keeping its operator state, and SHALL NOT occupy a scheduler thread while parked. A parked worker SHALL resume when the consumer takes a batch.

#### Scenario: Slow consumer bounds memory
- **WHEN** a query whose result is many times larger than the hand-off capacity streams to a consumer that takes one batch and then pauses
- **THEN** the open result batches stay at most the hand-off capacity plus one batch per worker plus the taken one, the region's member bytes stay at most those plus, per open epoch, the retention cap and one batch, the holder reserves at most twice the member bytes plus one chunk per open epoch, nothing more is reserved until the consumer resumes, and every result byte returns once the stream and its last batch close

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
- **THEN** the next request fails with `LBJ-processor-execution-timeout`, every untaken batch is released at once and exactly once, and every result byte returns once the stream and the taken batch close

#### Scenario: Finished production has no deadline
- **WHEN** production finished and every remaining batch is in the hand-off, and the consumer waits longer than the query timeout before taking them
- **THEN** the consumer takes every remaining batch and then the end of the stream

### Requirement: Closing a stream early
Closing a stream before its end SHALL cancel the execution, release every untaken batch at once, and wait for production to stop within the join timeout; the released batches' bytes return when their result-stream region epoch closes. A close that times out SHALL fail the close call with the stable execution-timeout diagnostic, while the execution's own error stays the cancellation, and production SHALL then release its state itself when it stops. Batches already taken SHALL stay valid until closed.

#### Scenario: Close after one batch
- **WHEN** a consumer takes one batch of a multi-batch stream and closes the stream
- **THEN** the close returns after every worker stopped, the query's native bytes, page pins, and leases return to their baselines, only the taken batch's slices stay open in the result's region, the taken batch stays readable, and every result byte returns once it closes

#### Scenario: Close with parked workers
- **WHEN** a stream whose workers are all parked is closed
- **THEN** the close returns without waiting for the query deadline, and the query scope reports no leak
