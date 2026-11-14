# Spec Delta

## MODIFIED Requirements

### Requirement: Process scheduling facts
The Java runner SHALL record per fork the voluntary and involuntary context switches summed over every thread of the process, minor and major page faults, peak thread count, and safepoint count and time. A fact the platform does not provide SHALL be recorded as absent, never as zero. A thread that ends while the runner reads the counters SHALL be skipped, and the record SHALL state how many threads were read.

#### Scenario: Platform without a source
- **WHEN** the runner runs where `/proc/self/status` does not exist
- **THEN** the context-switch and page-fault facts are absent and the run continues

#### Scenario: Worker threads counted
- **WHEN** a fork runs a query with four engine workers
- **THEN** its context switches include those of the worker threads, not only the main thread

## ADDED Requirements

### Requirement: JIT facts per fork
The Java runner SHALL record per fork, from the fork's flight recording, the deoptimizations by method and reason, the compilation count of the most compiled methods, the compilation failures, and the methods compiled at the top tier more than 10 times as a recompilation storm. The native runner SHALL record these facts as null, and the checkpoint report SHALL list every storm by cell.

#### Scenario: Storm flagged
- **WHEN** a kernel method is recompiled at the top tier more than 10 times in one fork
- **THEN** the result document names it under the fork's recompilation storm and the report lists the cell
