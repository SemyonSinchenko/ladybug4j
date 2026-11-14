# Spec Delta

## ADDED Requirements

### Requirement: Reset proportional to written rows
A batch reset of a vector to `n` rows SHALL make validity bits `[0, n)` valid and every bit above zero while rewriting only bits below the larger of `n` and the end of the validity bits written since the last reset. Every path that may set a validity bit SHALL record how far it may have written. Offsets keep their full reset.

#### Scenario: One-row batch
- **WHEN** a nullable vector of capacity 2,048 has one row written and is reset for a batch of zero rows
- **THEN** the reset rewrites only the validity bits below that row's end, and every validity bit of the buffer is zero afterwards

#### Scenario: Unwritten vector
- **WHEN** a vector whose validity no tracked path wrote since its last reset is reset again for zero rows
- **THEN** no validity byte is written

### Requirement: Reusable view shells
Obtaining a view of a scalar batch vector (one owned by a chunk state) in steady state SHALL allocate no heap object: the vector SHALL refill and return its own read or write view shell, and SHALL run the generation, open-state and bounds checks on every request. Vectors without a chunk state (stores and child domains, which several workers may read) SHALL return a fresh view.

#### Scenario: Repeated views
- **WHEN** a warmed operator obtains views of the same vectors for many batches
- **THEN** per-thread allocated heap bytes for the views are zero

#### Scenario: View after a mutation
- **WHEN** a vector's count or buffers change after a view was obtained
- **THEN** the next view reflects the change and the checks run again
