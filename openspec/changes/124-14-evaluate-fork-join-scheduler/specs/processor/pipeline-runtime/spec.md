# Spec Delta

## ADDED Requirements

### Requirement: One scheduler implementation chosen by measurement
The engine SHALL have exactly one scheduler implementation after this change, chosen by a recorded measurement against the alternative. Whichever is kept SHALL run a fixed number of threads with no compensation threads, and SHALL keep every bounded-wait, cancellation, first-error, interrupt, and shutdown guarantee of this capability.

#### Scenario: Guarantees hold
- **WHEN** the scheduler, saturation, shutdown, cancellation and interrupt tests run
- **THEN** they pass against the kept implementation, and the scheduler never grows beyond its fixed thread count
