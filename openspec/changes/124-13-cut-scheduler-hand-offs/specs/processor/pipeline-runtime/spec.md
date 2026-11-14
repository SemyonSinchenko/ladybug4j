# Spec Delta

## ADDED Requirements

### Requirement: One-worker dependency pipelines run on the coordinator
A dependency pipeline whose resolved worker count is one SHALL run its worker on the coordinating thread without a scheduler submission, with the same worker context, memory credit, profile, cancellation checks, and deadline as a scheduler job. The streamed root pipeline, iterative pipelines, and pipelines whose coordinator is a scheduler thread SHALL keep their scheduler paths.

#### Scenario: Hash-join build with one worker
- **WHEN** a query's hash-join build pipeline resolves to one worker
- **THEN** the build runs on the coordinating thread, no job is queued for it, and the query's result equals a run with the build on a scheduler thread

#### Scenario: Cancellation during an inline run
- **WHEN** an execution is cancelled while its coordinator runs a dependency pipeline inline
- **THEN** the run stops between batches and the execution fails with `LBJ-processor-execution-cancelled`, with every credit and lease released

### Requirement: Worker count from the exact morsel count
A pipeline whose source reports its exact morsel count before the pipeline starts SHALL run `min(threads, ceil(morsels / M))` workers, at least one, with `M` the documented minimum of morsels per worker. A source that cannot report its count SHALL keep `min(threads, source parallelism)` workers.

#### Scenario: Small source
- **WHEN** a node scan of fewer than `M` morsels runs with four threads
- **THEN** the pipeline runs one worker

### Requirement: Bounded spin before park
A coordinator waiting for its jobs, and a producer or consumer waiting on the root hand-off, SHALL spin for at most the documented bound before parking, re-checking its condition, and SHALL keep every finite wait timeout.

#### Scenario: Timeout kept
- **WHEN** a job never completes
- **THEN** the coordinator's wait still fails at the query deadline with the stable execution-timeout diagnostic
