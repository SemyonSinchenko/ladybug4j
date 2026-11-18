# Spec Delta

## ADDED Requirements

### Requirement: Shared-arena closes per execution bounded by plan and morsels
The number of shared arenas an execution creates and closes SHALL be bounded by a plan-shaped part plus a bounded number per morsel claimed; it SHALL NOT grow with the pages, segments or rows read within a morsel.

#### Scenario: One-row lookup at two scales
- **WHEN** the same primary-key lookup query, which claims the same morsels at both scales, runs over a database and over one ten times larger
- **THEN** both executions close the same number of shared arenas

#### Scenario: Export release
- **WHEN** a client releases an exported result of one batch
- **THEN** the release closes a number of shared arenas that does not depend on the pages the query read
