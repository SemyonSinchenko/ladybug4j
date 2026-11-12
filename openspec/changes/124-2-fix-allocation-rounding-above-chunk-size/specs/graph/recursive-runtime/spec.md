# Spec Delta

## ADDED Requirements

### Requirement: Per-node state of large node tables
A recursive run's per-node state SHALL be leased for node tables of any size the query memory limit admits, including per-node state larger than the allocator's chunk size, and a run that the limit admits SHALL NOT fail with an internal error.

#### Scenario: One million nodes
- **WHEN** a walk-multiplicity recursive run starts over a node table with 1,000,000 offsets
- **THEN** its 24,250,000-byte per-node state is leased through the governor and the run completes with the same levels as over a smaller table with the same edges
