# Spec Delta

## ADDED Requirements

### Requirement: Reset proportional to written rows
Resetting a vector for reuse SHALL cost time proportional to the rows written since its last reset, not to its capacity. A vector that was not written since its last reset SHALL be reset without touching its buffers.

#### Scenario: One-row batch
- **WHEN** a nullable vector of capacity 2,048 has one row written and is reset
- **THEN** the reset rewrites at most the validity word that holds that row and its publication tail, and a later view reports every row valid and none published

#### Scenario: Unwritten vector
- **WHEN** a vector that no operator wrote since its last reset is reset again
- **THEN** no buffer byte is written

### Requirement: Reusable view shells
Obtaining a view of a vector in steady state SHALL allocate no heap object: the vector SHALL refill and return its own view shell, and SHALL run the generation, open-state and bounds checks whenever it refills the shell after a change of the vector.

#### Scenario: Repeated views
- **WHEN** a warmed operator obtains views of the same vectors for many batches
- **THEN** per-thread allocated heap bytes for the views are zero

#### Scenario: View after a mutation
- **WHEN** a vector's count or buffers change after a view was obtained
- **THEN** the next view reflects the change and the checks run again
