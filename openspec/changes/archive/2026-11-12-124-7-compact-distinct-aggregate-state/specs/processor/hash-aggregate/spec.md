# Spec Delta

## ADDED Requirements

### Requirement: Distinct state bytes per entry
When the sink finalizes, the state of a distinct or keys-only aggregate SHALL hold at most twice the bytes of its key's physical width plus 16 bytes per distinct entry. The state counts every stored entry, including duplicates left by worker pre-aggregation resets, plus unused chunk capacity and allocator rounding. The aggregate profile SHALL report the state's bytes by component and the duplicates its result source merged, and SHALL derive the state bytes per distinct entry from them.

#### Scenario: Thirty-two-byte key
- **WHEN** a distinct over an INT64, a TIMESTAMP, and an INTERNAL_ID key aggregates 1,000,000 distinct combinations with 1 worker
- **THEN** the profile reports at most 80 state bytes per distinct entry (twice the 32-byte key plus 16), and the result holds each combination once

#### Scenario: Resets do not break the bound
- **WHEN** the same distinct runs with 4 workers and a worker directory small enough to reset at least 10 times
- **THEN** the state bytes per distinct entry, duplicates included, stay within the same bound
