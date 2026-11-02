# Spec Delta

## MODIFIED Requirements

### Requirement: Worker-local and shared state
Immutable operator configuration SHALL be shared by all workers. Mutable state SHALL be either worker-local or held in an explicit per-execution shared state. No operator state SHALL be stored in static fields. No state that carries data or results SHALL survive the execution that created it. Reset runtime shells (operator local states, storage scan states, and their scratch, holding no rows, keys, or results) MAY outlive an execution in a bounded pool owned by its prepared statement; a shell that saw a failure or cancellation MUST be discarded instead of returned.

#### Scenario: Multi-worker equivalence
- **WHEN** a pipeline runs with one worker and with several workers
- **THEN** the results are equal as multisets

#### Scenario: Shared limit
- **WHEN** a limit runs on several workers
- **THEN** the total number of result rows equals the limit, or the input row count if that is smaller

#### Scenario: Reused shells carry no data
- **WHEN** a prepared statement executes twice with different snapshots of the same database
- **THEN** each execution's results equal those of a fresh statement, and no row, key, or result of the first execution is visible in the second

#### Scenario: Failed execution discards its shells
- **WHEN** an execution fails or is cancelled
- **THEN** none of its shells return to the statement's pool, and the next execution creates fresh ones

## ADDED Requirements

### Requirement: Per-execution allocation of a prepared statement
After warm-up, one execution of a prepared statement SHALL allocate heap only within a documented constant per operator, independent of the batch capacity and of the worker scratch sizes; scratch MUST be grown to the largest batch it served, not allocated at full capacity up front.

#### Scenario: Short query allocation
- **WHEN** an allocation-budget test executes a warm prepared two-hop query returning a few rows many times
- **THEN** the heap bytes per execution stay within the documented per-operator constant times the operator count

#### Scenario: Scratch follows the rows served
- **WHEN** a relationship scan serves batches of at most a few rows
- **THEN** its scratch arrays stay within the size of the largest batch served, not the batch capacity
