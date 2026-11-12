# Spec Delta

## ADDED Requirements

### Requirement: Distinct state bytes per entry
After the merge, the state of a distinct or keys-only aggregate SHALL hold at most twice the bytes of its key's physical width plus 16 bytes per distinct entry, directory and growth slack included. The aggregate profile SHALL report state bytes per distinct entry. Worker pre-aggregation resets SHALL NOT leave duplicate entries resident after the merge.

#### Scenario: Thirty-two-byte key
- **WHEN** a distinct over an INT64, a TIMESTAMP, and an INTERNAL_ID key aggregates 1,000,000 distinct combinations with 1 worker
- **THEN** the profile reports at most 80 state bytes per distinct entry (twice the 32-byte key plus 16), and the result holds each combination once

#### Scenario: Resets do not duplicate resident state
- **WHEN** the same distinct runs with 4 workers and a worker directory small enough to reset at least 10 times
- **THEN** the merged state bytes per entry stay within the same bound
