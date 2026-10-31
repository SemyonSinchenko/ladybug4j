# Spec Delta

## ADDED Requirements

### Requirement: Cancellation outranks later failures
A cancellation request SHALL become the execution's first error at the moment it is requested, unless an earlier error was already recorded. A failure other than a cancellation that a worker, the coordinator, or cleanup raises after that moment MUST NOT replace it, so the execution fails with `LBJ-processor-execution-cancelled`. A query deadline or join timeout is recorded the same way: whichever of cancellation, timeout, or failure is recorded first is the execution's error.

#### Scenario: Worker fails after an external cancel
- **WHEN** an execution is cancelled and afterwards one of its workers raises an unrelated evaluation or storage error
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, with any number of workers and on both the streamed and the non-streamed path

#### Scenario: Failure before cancel is kept
- **WHEN** a worker raises an evaluation error and the execution is cancelled afterwards
- **THEN** the execution fails with that evaluation error and the failing operator's ID

#### Scenario: Cancelled multi-pipeline execution never finalizes
- **WHEN** an execution with a child pipeline is cancelled while that pipeline's workers stop without recording an error
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`, no later pipeline starts, and no result batch is delivered

### Requirement: Cancellation names where it was observed
A requested cancellation SHALL name the pipeline running when it was requested. When an operator observes the request and reports the cancellation, that report SHALL replace the request, so the execution's error names that operator and its pipeline and keeps `LBJ-processor-execution-cancelled`.

#### Scenario: Observing operator named
- **WHEN** an execution is cancelled while a sink is combining, and the sink observes the cancellation
- **THEN** the execution fails with `LBJ-processor-execution-cancelled` and names that sink's operator ID and pipeline

### Requirement: Scheduler shutdown is cancellation
When the scheduler rejects a worker or a resumed worker segment because it is closing, the execution SHALL fail with `LBJ-processor-execution-cancelled`, never with `LBJ-processor-execution-failed`. This SHALL hold whether the rejected worker was never submitted, was queued and then cancelled by the shutdown, or was parked and resumed.

#### Scenario: Scheduler closes between two worker submissions
- **WHEN** an execution with two workers on a one-thread scheduler has submitted its first worker, and the scheduler closes before the second worker is submitted
- **THEN** the execution fails with `LBJ-processor-execution-cancelled`

#### Scenario: Scheduler closes with a queued worker
- **WHEN** the scheduler closes while a worker of a running execution is queued and not yet started
- **THEN** the queued worker never runs and the execution fails with `LBJ-processor-execution-cancelled`

#### Scenario: Streamed root pipeline rejected at start
- **WHEN** the scheduler closes before a streamed root pipeline submits its workers
- **THEN** reading the stream fails with `LBJ-processor-execution-cancelled` and every worker state is closed
