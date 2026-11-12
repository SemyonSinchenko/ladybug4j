# Spec Delta

## MODIFIED Requirements

### Requirement: Budget size
The budget SHALL be configurable per database. By default it SHALL be the contract's default
budget percentage of the physical memory visible to the process. A configured budget MUST be
positive, and the effective per-query limit SHALL be the smaller of the configured per-query limit
and the budget. By default the per-query limit SHALL be unlimited, so the effective per-query limit
is the budget; a per-query limit MAY be configured per database.

#### Scenario: Default budget
- **WHEN** a database opens with default options
- **THEN** its budget equals 80 percent of the physical memory reported for the process, and the memory status reports that value

#### Scenario: Explicit budget
- **WHEN** a database opens with an explicit budget of 256 MiB and a per-query limit of 4 GiB
- **THEN** the memory status reports a budget of 256 MiB and an effective per-query limit of 256 MiB

#### Scenario: Invalid budget
- **WHEN** a database is opened with a zero or negative budget
- **THEN** open fails with a deterministic argument error before any file is opened

#### Scenario: Default per-query limit
- **WHEN** a database opens with an explicit budget of 24 GiB and no per-query limit
- **THEN** the memory status reports an effective per-query limit of 24 GiB
