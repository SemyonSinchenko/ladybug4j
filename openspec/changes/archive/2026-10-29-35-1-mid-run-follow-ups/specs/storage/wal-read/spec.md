# Spec Delta

## ADDED Requirements

### Requirement: WAL reads survive thread interrupts
WAL inspection SHALL read through a handle that a thread interrupt does not close. An interrupt of the inspecting thread MUST NOT fail the inspection with a closed-handle error, and it SHALL leave the interrupt status set.

#### Scenario: Interrupted inspection
- **WHEN** the thread inspecting a valid WAL fixture has a pending interrupt or is interrupted during record reads
- **THEN** the inspection report equals the report of an uninterrupted inspection, the thread's interrupt status is still set, and a second inspection of the same artifact succeeds
