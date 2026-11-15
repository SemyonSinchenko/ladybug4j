# Spec Delta

## ADDED Requirements

### Requirement: Bounded fixed cost per execution
The time an execution spends outside operator work (pipeline setup, end of production, and the hand-off to the client) SHALL stay within the documented per-execution bound for a one-row query, and the query profile SHALL report that time per execution.

#### Scenario: One-row query
- **WHEN** a prepared primary-key lookup runs 1,000 times on one worker
- **THEN** the median time outside operator work is within the documented bound, and the profile reports it
