## MODIFIED Requirements

### Requirement: Running executions are admitted under a limit
A database SHALL bound the executions of all its connections whose production runs at once by its `max_running_queries` setting, `0` (no limit) by default. An execution SHALL take a slot before its query memory is reserved and give it back when its production ends, including a production that ends by failure or cancellation; a stream parked on an unread result keeps its slot. Executions beyond the limit SHALL wait in arrival order for at most the memory wait timeout, then fail with `LBJ-processor-admission-timeout` without running any operator. With a `max_queued_queries` setting above `0` (the default `0` bounds nothing), an execution that finds that many executions already waiting SHALL fail at once with `LBJ-processor-admission-rejected`, without waiting and without running any operator. A waiting execution MUST end with `LBJ-processor-execution-cancelled` when its connection is interrupted or closed or the database closes. The database SHALL report the limit, the executions running and queued, and the executions admitted, rejected and timed out since open.

#### Scenario: A parked stream holds the only slot
- **WHEN** a database with `max_running_queries` 1 and a 300 ms memory wait runs a query whose result is many times the hand-off, one batch is taken, and a second connection runs a query
- **THEN** the second query fails with `LBJ-processor-admission-timeout` after the wait, the status shows one running execution and one time-out, and after the first result closes the second connection's query runs to completion

#### Scenario: Waiters are served in arrival order
- **WHEN** one slot is held and two executions queue one after the other, and the slot is released twice
- **THEN** the first queued execution is admitted on the first release while the second still waits, and the second on the next release

#### Scenario: A waiting execution is cancelled
- **WHEN** an execution waits for a slot and its connection is interrupted, or the database closes
- **THEN** it fails with `LBJ-processor-execution-cancelled`, leaves the queue, and holds no slot

#### Scenario: A full queue rejects at once
- **WHEN** a database with `max_running_queries` 1 and `max_queued_queries` 1 has one execution running and one waiting, and a third arrives
- **THEN** the third fails at once with `LBJ-processor-admission-rejected`, the status counts one rejection, and the waiting execution is admitted when the running one ends

### Requirement: Admission status through the public API
The public `Database` SHALL report, without waiting, its query admission counters: the running limit, the executions running and queued now, and the executions admitted, rejected because the queue was full, and timed out since open.

#### Scenario: Admission counters grow with queries
- **WHEN** a database without a running limit runs a query and then another
- **THEN** its admission status shows limit 0, no running execution once the first result was read to its end, and more admitted executions after the second query than before
