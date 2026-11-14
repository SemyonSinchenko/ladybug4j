# Spec Delta

## ADDED Requirements

### Requirement: One scheduler implementation chosen by measurement
The engine SHALL have exactly one scheduler implementation, a `ThreadPoolExecutor` with one shared queue, chosen by a recorded measurement against a work-stealing `ForkJoinPool` (change 124.14). It SHALL run a fixed number of named daemon worker threads with no compensation threads, and SHALL keep every bounded-wait, cancellation, first-error, interrupt, and shutdown guarantee of this capability. A replacement SHALL be measured against it before it is adopted.

#### Scenario: Guarantees hold
- **WHEN** the scheduler, saturation, shutdown, cancellation and interrupt tests run
- **THEN** they pass against the kept implementation, and the scheduler never grows beyond its fixed thread count

#### Scenario: Blocked threads
- **WHEN** every worker thread of a three-thread scheduler is blocked and more jobs are queued
- **THEN** no further thread starts, the queued jobs run in submission order once threads free up, and closing the scheduler cancels jobs still queued on the closing thread
