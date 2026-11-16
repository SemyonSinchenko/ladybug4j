# Spec Delta

## ADDED Requirements

### Requirement: Bounded per-bound-node cost of extend
The work a one-direction extend and the operators above it do per bound node SHALL stay within 8 times native `v0.22.1`'s per-bound-node time on the fan-out ladder, at one worker, for every query kind and degree of the ladder (change 129 measured at most 7.6 times).

#### Scenario: Degree-1 bucket
- **WHEN** the fan-out ladder's degree-1 count query runs at one worker
- **THEN** its time per bound node is within 8 times native's

### Requirement: Operator times only for a profiled execution
An execution SHALL record every operator's time only when it was started with its profile requested or the JFR operator-morsel event is enabled, as native `v0.22.1` times operators only under `PROFILE`. Without either, no operator SHALL read a clock per batch, its profile time SHALL be zero, and every other profile metric SHALL be recorded as before.

#### Scenario: Profiled execution
- **WHEN** a query runs with its profile requested and is read to its end
- **THEN** every operator that produced a batch has a positive time in the profile

#### Scenario: Unprofiled execution
- **WHEN** the same query runs without a profile request and without JFR
- **THEN** every operator's time is zero, and its output-row and batch metrics equal those of the profiled run

### Requirement: Amortized inline deadline check
A worker its coordinator runs inline SHALL check the interrupt flag and cancellation at every operator call, and the query deadline at its first and then every 64th cancellation check.

#### Scenario: Deadline passed before start
- **WHEN** an inline worker starts after its query deadline passed
- **THEN** its first cancellation check records the deadline failure
