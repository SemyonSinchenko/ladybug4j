# Spec Delta

## ADDED Requirements

### Requirement: Per-execution setup grows with plan and morsels, not with pages or rows
The heap allocated by execution setup and teardown, the memory owners created and the thread hand-offs of one execution SHALL be bounded by a plan-shaped part (plan size and worker count) plus a bounded small part per morsel claimed; they SHALL NOT grow with the pages, segments or rows read within a morsel. Data-sized state (hash tables, dictionaries, semi-masks, result buffers) is not setup: it SHALL stay in memory-manager-accounted buffers and is measured separately.

#### Scenario: Same lookup at two scales
- **WHEN** the same one-row query, which claims the same number of morsels at both scales, runs warm over a database and over one ten times larger
- **THEN** the memory owners created per execution are equal, and the benchmark runner reports the setup heap and the thread hand-offs (context switches) per execution beside them

#### Scenario: Wider scan
- **WHEN** a scan query reads ten times more rows with the same plan
- **THEN** its memory owners per execution grow by no more than the morsels it claims

### Requirement: Growth of per-execution setup reported
The benchmark result SHALL report, per query and fork, the heap allocated, the memory owners created, the context switches and the source morsels claimed per execution, so that their growth between two data scales can be compared with the growth of the morsels claimed and of the query's own time.

#### Scenario: Growth table
- **WHEN** the same query file runs at two scales
- **THEN** the report lists, per query, the ratio of each setup fact between the scales beside the ratio of morsels claimed
