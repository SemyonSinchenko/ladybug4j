# Spec Delta

## MODIFIED Requirements

### Requirement: Worker-local and shared state
Immutable operator configuration SHALL be shared by all workers. Mutable state SHALL be either worker-local or held in an explicit per-execution shared state. No operator state SHALL be stored in static fields or survive the execution that created it, except data chunks retained by their prepared statement under the statement-retained chunk rules, reset to a fresh chunk's logical state before reuse. A stage binding published while an execution runs SHALL reach a worker only through a happens-before edge read at most once per morsel, and the counts that feed it SHALL be worker-local primitives merged at most once per morsel or per bounded batch interval.

#### Scenario: Multi-worker equivalence
- **WHEN** a pipeline runs with one worker and with several workers
- **THEN** the results are equal as multisets

#### Scenario: Shared limit
- **WHEN** a limit runs on several workers
- **THEN** the total number of result rows equals the limit, or the input row count if that is smaller

#### Scenario: Binding publication between morsels
- **WHEN** a compiled stage binding is published while 4 workers run its pipeline
- **THEN** each worker that claims a later morsel observes the binding before evaluating that morsel's first batch, and no worker observes it inside a morsel

#### Scenario: No per-batch synchronization
- **WHEN** an adaptive region runs many steady-state batches within one morsel
- **THEN** per-thread allocated bytes per batch stay within the steady-state budget, and the worker performs no shared-memory write per batch

#### Scenario: Reused state equals fresh state
- **WHEN** a prepared statement runs fresh and then reuses its retained chunks over executions with different parameter values
- **THEN** every reused execution returns the same results, errors and error order as a fresh execution with the same values

## ADDED Requirements

### Requirement: Statement-retained worker chunks
After an execution ends normally, the data chunks its workers obtained through the statement's retained-chunk cache (the result-set chunks and the chunks of adopting operators) MAY stay with the prepared statement, keyed by pipeline, worker, operator, ordinal, capacity and layouts. A later execution SHALL take a chunk exclusively and reset it to a fresh chunk's logical state. Failures, cancellations, replans and worker-count or binding changes SHALL close retained chunks instead. A set holding any buffer not reserved under the statement's cache when its execution ends (a chunk that grew, or a vector an operator without retention installed) SHALL be closed, not retained, and that worker SHALL allocate per execution for the rest of the plan. A retained chunk SHALL hold no page pin, snapshot, transaction or result lease.

#### Scenario: Second execution allocates fewer owners
- **WHEN** a prepared one-row lookup runs warm twice with the same plan and one worker
- **THEN** the second execution creates fewer memory owners than the first, and returns the same rows

#### Scenario: Failure discards
- **WHEN** an execution of a prepared statement is cancelled mid-pipeline and the statement runs again
- **THEN** the next execution allocates fresh chunks and returns the same result as a fresh statement

#### Scenario: Growth is not retained
- **WHEN** a retained chunk's string vector grows during an execution
- **THEN** the chunk is closed at the end of that execution, and that worker allocates per execution from then on

#### Scenario: Mixed sets are refused
- **WHEN** a worker's result-set chunk holds a vector that an operator without retention installed under the execution's governor
- **THEN** the set is closed at the end of the execution and the statement's later executions allocate that worker's chunks per execution, as without retention
