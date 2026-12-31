## MODIFIED Requirements

### Requirement: One option table
Every option SHALL be defined in one table in code that names its engine or JVM target and its help text for people, and `--help` SHALL be generated from that table. `--help` is written for people: it SHALL show what each option does, its accepted values, and its default where one applies, and SHALL NOT show engine or JVM targets. The options SHALL be `--max-memory`, `--threads`, `--codegen`, `--work-dir`, `--max-spill`, `--log-dir`, `--log-level`, `--jvm-arg`, `--output`, and `--max-rows`.

#### Scenario: Help is written for people
- **WHEN** `ladybug4j --help` is run
- **THEN** it exits with status 0 without starting a JVM, lists every option of the table with its help text and its default where one applies, and shows no engine or JVM target

#### Scenario: Mapping table test
- **WHEN** each option of the table is given a valid value
- **THEN** the resulting start configuration and database options carry exactly the mapped value, and no other setting changes

## REMOVED Requirements

### Requirement: Spill options
**Reason**: the spill directory became the work directory, which can also keep stage profiles.
**Migration**: "Work directory options" (`--work-dir`).

## ADDED Requirements

### Requirement: Work directory options
`--work-dir` SHALL set the database's work directory: spilling is on, with spill files under its `spill` subdirectory; without it spilling SHALL be off. The command SHALL NOT switch stage profiles on, so no stage profile is read or written. The directory SHALL be an existing writable directory or creatable, and the engine SHALL create it when the database opens. `--max-spill` SHALL set the spill quota and SHALL be accepted only with `--work-dir`. Engine semantics are those of `common/memory` and `common/spill`. `--help` SHALL describe both options in words for people.

#### Scenario: Work directory help text
- **WHEN** `ladybug4j --help` is run
- **THEN** it says that `--work-dir` holds temporary files used when a query needs more memory than allowed and that without it such a query fails, and that `--max-spill` limits the disk space of the temporary files

#### Scenario: Work directory options reach the database
- **WHEN** the command runs a query with `--work-dir` naming a directory that does not exist yet and `--max-spill 1G`
- **THEN** the database opens with that work directory and a quota of 1,073,741,824 bytes, and its `spill` subdirectory exists and holds no spill file after the command exits

#### Scenario: Invalid work directory options
- **WHEN** `--work-dir` names an existing regular file, or `--max-spill 1G` is given without `--work-dir`
- **THEN** the command exits with status 2 naming `--work-dir`, or both options, and no JVM starts
