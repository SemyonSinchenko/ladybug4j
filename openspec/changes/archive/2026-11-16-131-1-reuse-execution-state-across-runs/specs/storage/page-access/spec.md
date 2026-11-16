# Spec Delta

## MODIFIED Requirements

### Requirement: Checkpoint detection takes no lock
Unless the database was opened with the `exclusiveReads` option, Ladybug4j SHALL NOT lock the data file. It SHALL NOT read, create, or lock the native checkpoint sidecar files `<db>.checkpoint.intent.lock` and `<db>.checkpoint.apply.lock`. Without the option, a native read-write process MUST be able to open, commit to, and checkpoint a database while Ladybug4j has it open. With the option, Ladybug4j SHALL hold one shared whole-file record lock on the data file while any query of the database runs, and no lock otherwise.

#### Scenario: No lock on the data file
- **WHEN** a database is open in Ladybug4j and has served queries
- **THEN** the system's lock table lists no lock on the data file's inode held by the Ladybug4j process

#### Scenario: Leftover sidecar does not block reads
- **WHEN** a checkpoint sidecar lock file exists beside a clean database
- **THEN** open and queries succeed and the sidecar file is unchanged

#### Scenario: Exclusive reads lock only while queries run
- **WHEN** a database opened with `exclusiveReads` runs two overlapping queries, and then both end
- **THEN** the system's lock table lists one read lock on the data file's inode held by the Ladybug4j process while either query runs, and none after both ended

### Requirement: Checkpoint detection is claimed with its qualified scope
The support matrix SHALL carry a storage entry for checkpoint detection that states the guarantee: every query starts on the checkpointed state that open recorded, checked once when it starts; without `exclusiveReads` native writers are never blocked, so a checkpoint while a query runs can mix states in that query's results; with `exclusiveReads` a running query keeps a native writer that starts during it from opening the file. Its scope SHALL state the racy-window bound and that same-process native writers and network filesystems with attribute caching are unsupported.

#### Scenario: Matrix entry present
- **WHEN** the support matrix is regenerated
- **THEN** it contains the checkpoint-detection entry with diagnostic `LBJ-storage-database-changed` and the qualified scope, and the pending-artifact entry is unchanged
