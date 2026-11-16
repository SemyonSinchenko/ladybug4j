# Spec Delta

## ADDED Requirements

### Requirement: Per-fork medians in the result
The runner result SHALL state, per query and mode, the warm median of every fork beside the pooled statistics, so a query whose forks disagree is visible.

#### Scenario: Bimodal query
- **WHEN** a query runs in several forks whose warm medians differ
- **THEN** the result lists each fork's warm median and the pooled statistics unchanged
