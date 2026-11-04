## MODIFIED Requirements

### Requirement: Worker-local and shared state
Immutable operator configuration SHALL be shared by all workers. Mutable state SHALL be either worker-local or held in an explicit per-execution shared state. No operator state SHALL be stored in static fields or survive the execution that created it. A stage binding published while an execution runs SHALL reach a worker only through a happens-before edge read at most once per morsel, and the counts that feed it SHALL be worker-local primitives merged at most once per morsel or per bounded batch interval.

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

## ADDED Requirements

### Requirement: Worker morsel boundaries are observable
Each worker SHALL count the morsels it claims in a worker-local primitive that an operator of the same worker can read, so that an operator above the source can tell whether the batch it pulled is the first batch of a new morsel. Claiming a morsel SHALL add no allocation and no synchronization beyond what morsel claiming already performs.

#### Scenario: First batch of a morsel
- **WHEN** a node scan hands a worker three morsels of several batches each and an operator above it records the morsel count after each pull
- **THEN** the count changes exactly three times, each time on the first batch of a morsel

#### Scenario: Parked worker keeps its morsel
- **WHEN** a streaming worker parks inside a morsel and resumes
- **THEN** the morsel count does not change until the worker claims its next morsel
