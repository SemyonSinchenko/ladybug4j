## ADDED Requirements

### Requirement: Iterative pipelines
An iterative operator, such as a recursive extend, SHALL form a pipeline of its own, in which it is both source and sink. Its inputs come only from pipelines it depends on, and its output goes to a shared state that a dependent pipeline reads. A physical plan that puts an iterative operator in the root pipeline, or in a pipeline with other operators, SHALL be rejected when the plan is built.

#### Scenario: Iterative operator in a dependency pipeline
- **WHEN** a plan has an iterative test operator whose results a dependent pipeline scans
- **THEN** the iterative pipeline runs and finalizes before the dependent pipeline starts, and the dependent pipeline sees every result row

#### Scenario: Misplaced iterative operator
- **WHEN** a plan puts an iterative operator in the root pipeline, or under a filter in the same pipeline
- **THEN** building the plan fails with a deterministic error that names the operator, before any shared state is created

### Requirement: Iterative work never blocks a scheduler thread
An iterative pipeline SHALL be driven by its coordinating caller thread, never by a scheduler thread. Small levels SHALL run inline on that thread. Large levels SHALL be dispatched as scheduler jobs that the coordinator awaits. No scheduler job SHALL wait for another scheduler job. Driving an iterative pipeline from a scheduler thread SHALL fail deterministically before any level runs.

#### Scenario: Driver thread
- **WHEN** an iterative pipeline runs with sparse and dense levels
- **THEN** every level-end step runs on the coordinating thread, sparse levels run there too, and only dense-level jobs run on scheduler threads

#### Scenario: Driving from a scheduler thread
- **WHEN** test code starts an iterative pipeline from a scheduler worker thread
- **THEN** it fails with a deterministic error before any level runs, and no job is submitted

### Requirement: No deadlock under pool saturation
Concurrent executions of iterative pipelines SHALL all make progress when they submit more jobs than the scheduler has threads. Every submitted level job SHALL finish without waiting on any other job.

#### Scenario: Saturated pool
- **WHEN** a scheduler with two threads runs sixteen concurrent queries, each with an iterative pipeline whose levels are dense, together with ordinary multi-worker pipelines
- **THEN** every query finishes within the test's bound with results equal to a single-query run, and the scheduler's queue is empty afterwards

### Requirement: Bounded level waits
Each wait of the coordinator for a dispatched level SHALL be bounded by the query deadline while the execution runs, and by one join timeout after cancellation. A level that does not finish in time SHALL fail the execution with the stable execution-timeout diagnostic naming the pipeline.

#### Scenario: Stuck level job
- **WHEN** a level job ignores cancellation beyond the join timeout
- **THEN** the execution fails with the execution-timeout diagnostic, the job is abandoned without an interrupt, and no further level starts

### Requirement: Cancellation reaches every iteration
An iterative pipeline SHALL observe cancellation before each level, before each source run, once per morsel and once per neighbour batch. The first error SHALL follow `First-error propagation and cancellation`. After it, no level SHALL start, every dispatched job SHALL be joined within the join timeout, and every lease of the run SHALL be released.

#### Scenario: Cancellation mid-iteration
- **WHEN** a query is cancelled while its iterative pipeline is in the middle of a dense level
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, no later level starts, and the query scope reports no leaked lease

#### Scenario: Cancellation between sources
- **WHEN** a query whose iterative operator runs one search per source is cancelled after its first source
- **THEN** no further source run starts and the execution fails with the cancellation diagnostic

### Requirement: Early completion reaches every iteration
When an iterative pipeline completes early, for example because its pushed-down limit has been reached, it SHALL stop at its next source run, level or morsel. It SHALL follow `Early completion is not cancellation`: no error is recorded, its shared state is finalized once, and dependent pipelines start. Results recorded before completion SHALL be kept.

#### Scenario: Limit reached inside an iteration
- **WHEN** an iterative test operator with a result limit of 5 reaches it during its third level
- **THEN** no further level or source run starts, the dependent pipeline sees the recorded results, and the profile reports one early completion and no error

### Requirement: Iterative profile
The execution profile SHALL report, per iterative operator, the number of source runs and levels, frontier entries per level, edges scanned, rows before and after the edge step, switches to dense frontiers, and how many levels ran inline and how many were dispatched. Workers SHALL count into worker-local primitives merged at level end.

#### Scenario: Profile of a two-level run
- **WHEN** a profiled iterative test operator runs one source for two levels, with one inline and one dispatched level
- **THEN** the profile reports one source run, two levels with their entry counts, the edges scanned, one inline and one dispatched level
