## ADDED Requirements

### Requirement: Recursive extend with step state
A `RECURSIVE_EXTEND` with an applied time-respecting condition SHALL run every source through the state-carrying search on the coordinator, emit each passing level entry at or above the lower bound once per walk, keep the input and output masks and the limit, and lease its level buffers from the execution's governor.

#### Scenario: Limit completes early
- **WHEN** a rewritten query has `LIMIT 5`
- **THEN** it returns 5 rows

#### Scenario: Cancellation reaches every level
- **WHEN** the stop signal is set before a level is computed
- **THEN** the search returns without the level
