## REMOVED Requirements

### Requirement: Spill options are accepted without effect
**Reason**: Spilling exists from change 137 on; the options now configure it (see "Spill options").
**Migration**: None; the options keep their names and accepted values.

## ADDED Requirements

### Requirement: Spill options
`--spill-dir` SHALL set the database's spill directory and so turn spilling on; without it spilling SHALL be off. The directory SHALL be an existing writable directory or creatable, and the engine SHALL create it when the database opens. `--max-spill` SHALL set the spill quota and SHALL be accepted only together with `--spill-dir`. `--help` SHALL say, in words for people, that the directory holds temporary files used when a query needs more memory than allowed and that spilling is off without it, and that the quota limits the disk space those files may use.

#### Scenario: Spill options reach the database
- **WHEN** the command runs a query with `--spill-dir` naming a writable directory and `--max-spill 1G`
- **THEN** the database opens with that spill directory and a quota of 1,073,741,824 bytes, and the directory holds no spill file after the command exits

#### Scenario: Spill directory is a file
- **WHEN** `--spill-dir` names an existing regular file
- **THEN** the command exits with status 2 naming `--spill-dir`, and no JVM starts

#### Scenario: Quota without a directory
- **WHEN** `--max-spill 1G` is given without `--spill-dir`
- **THEN** the command exits with status 2 naming both options, and no JVM starts
