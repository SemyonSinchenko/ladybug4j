# Spec Delta

## ADDED Requirements

### Requirement: Per-execution setup grows with plan and morsels, not with pages or rows
The heap allocated by execution setup and teardown, the memory owners created and the thread hand-offs of one execution SHALL be bounded by a plan-shaped part (plan size and worker count) plus a bounded small part per morsel claimed; they SHALL NOT grow with the pages, segments or rows read within a morsel. Data-sized state (hash tables, dictionaries, semi-masks, result buffers) is not setup: it SHALL stay in memory-manager-accounted buffers and is measured separately.

#### Scenario: Same lookup at two scales
- **WHEN** the same one-row query, which claims the same number of morsels at both scales, runs warm over a database and over one ten times larger
- **THEN** the owners created and the thread hand-offs per execution are equal, and the setup heap allocated per execution differs by no more than its result buffers

#### Scenario: Wider scan
- **WHEN** a scan query reads ten times more rows with the same plan
- **THEN** its setup heap, owners and hand-offs per execution grow by no more than the growth of the morsels it claims

### Requirement: Growth of per-execution setup reported
The benchmark result SHALL report, per query and fork, the setup heap allocated, the owners created and the thread hand-offs per execution, so that their growth between two data scales can be compared with the growth of the morsels claimed and of the query's own time.

#### Scenario: Growth table
- **WHEN** the same query file runs at two scales
- **THEN** the report lists, per query, the ratio of each setup fact between the scales beside the ratio of morsels claimed
