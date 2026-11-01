# Spec Delta

## MODIFIED Requirements

### Requirement: Native checkpoint compatibility record
A one-off run against released `lbug_cli` `v0.22.1`, outside `check`, SHALL be recorded in the change that introduces checkpoint detection and again in the change that retargets the pinned native tag, with the asset URL, its SHA-256, the filesystem it ran on, and its observations.

#### Scenario: Native writer is detected
- **WHEN** a native read-write process opens a database Ladybug4j has open, commits, and checkpoints
- **THEN** the record shows that the native open succeeded, that the next Ladybug4j validation failed with `LBJ-storage-database-changed`, and which components changed

#### Scenario: Record is repeated for the retargeted tag
- **WHEN** the pinned native tag moves to `v0.22.1`
- **THEN** that change's design records the same run against released `lbug_cli` `v0.22.1`, and its observations agree with the scenario above
