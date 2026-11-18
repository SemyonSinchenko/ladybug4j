# Spec Delta

## MODIFIED Requirements

### Requirement: Worker-local and shared state
Immutable operator configuration SHALL be shared by all workers. Mutable state SHALL be either worker-local or held in an explicit per-execution shared state. No operator state SHALL be stored in static fields or survive the execution that created it, except worker state retained by its prepared statement under the statement-retained worker state rules, reset to its fresh logical state before reuse. A stage binding published while an execution runs SHALL reach a worker only through a happens-before edge read at most once per morsel, and the counts that feed it SHALL be worker-local primitives merged at most once per morsel or per bounded batch interval.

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
- **WHEN** a prepared statement runs fresh and then reuses its retained worker state over executions with different parameter values
- **THEN** every reused execution returns the same results, errors and error order as a fresh execution with the same values

## ADDED Requirements

### Requirement: Statement-retained worker state
After an execution ends normally, its workers' state sets (result sets, vectors, operator local states with a reset, and their scratch) MAY be retained by the prepared statement, at most one set per worker of its newest plan, keyed by plan identity, worker index and stage bindings. A later execution with the same key SHALL take a set exclusively, reset it to its fresh logical state, and never share it with a concurrent execution. A failed, cancelled or interrupted execution, a replan, and a change of worker count or bindings SHALL discard retained sets instead of resetting them. A retained set SHALL hold no page pin, storage frame, snapshot, transaction or result lease.

#### Scenario: Second execution builds no worker state
- **WHEN** a prepared one-row lookup runs warm twice with the same plan and one worker
- **THEN** the second execution creates no memory owner for worker state and allocates heap only within the documented per-execution constant

#### Scenario: Failure discards
- **WHEN** an execution of a prepared statement is cancelled mid-pipeline and the statement runs again
- **THEN** the next execution builds fresh worker state and returns the same result as a fresh statement

#### Scenario: Replan discards
- **WHEN** a statement is executed with parameter types that make it plan again
- **THEN** the old plan's retained sets are released and their bytes return to the budget
