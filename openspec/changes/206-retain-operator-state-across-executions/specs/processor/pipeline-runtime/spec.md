# Spec Delta

## ADDED Requirements

### Requirement: Retained operator local states
When every operator of a worker's pipeline supports a rebind to a new execution and a reset to its fresh logical state, the prepared statement MAY retain that worker's operator local states with its vectors; a reused state SHALL be rebound before its first use and SHALL rebuild every storage pin, snapshot and index read context per execution.

#### Scenario: Reused lookup state
- **WHEN** a prepared one-row lookup whose operators all support rebind and reset runs warm twice
- **THEN** the second execution constructs no operator local state and returns the same result as a fresh statement
