# Spec Delta

## MODIFIED Requirements

### Requirement: One handle per database file for its lifetime
A database SHALL read its data file through exactly one open file handle, opened read-only at database open and closed once at database close. No read path MAY open a second handle to the same file while the database is open. Header reads for checkpoint detection SHALL go through that handle as well.

#### Scenario: No handle churn
- **WHEN** a database is opened, queried by several concurrent connections, interrupted, and closed
- **THEN** exactly one handle to the data file was opened and closed by the database, and it was never reopened

#### Scenario: Validation reuses the handle
- **WHEN** a database is opened and several queries each publish several result batches
- **THEN** every header read made to validate the checkpoint fingerprint went through the database's one handle, and no other handle to the data file was opened

## ADDED Requirements

### Requirement: Checkpoint fingerprint of the main file
A database SHALL record, at open, a checkpoint fingerprint of its data file with four components: file identity (device and inode), size, last-modification time, and the bytes of the header page. The components that are file attributes SHALL be read from the path, and the header page through the database's file handle.

#### Scenario: Fingerprint components are recorded
- **WHEN** a clean fixture database is opened
- **THEN** its recorded fingerprint holds the fixture file's identity, size, modification time, and the exact bytes of page zero

#### Scenario: Unchanged file validates
- **WHEN** a database is opened and its fingerprint is validated many times while no process writes the file
- **THEN** every validation passes and the database is not stale

### Requirement: Open refuses a file that changes while opening
Open SHALL capture the fingerprint before it reads the header and again after the catalog, storage metadata, index-store, and open-time validation reads. When the two differ, open SHALL fail with `LBJ-storage-database-changed`, release everything it opened, and expose no database.

#### Scenario: Rewrite during open
- **WHEN** a page of the data file is rewritten after the first open-time fingerprint and before the second
- **THEN** open fails with `LBJ-storage-database-changed` naming the changed components, and memory, page-cache, and lease balances return to their pre-open values

### Requirement: Fingerprint baseline is not racy
The open-time baseline SHALL be taken only once the current time is at least the racy window past the file's modification time, so that any later write to the file changes its modification time. The racy window SHALL be bounded, and the wait it causes SHALL be bounded by it. A quiescent database written just before open MUST open successfully after at most that wait.

#### Scenario: Freshly written database opens
- **WHEN** a database file is written and closed by another process and opened immediately afterwards
- **THEN** open succeeds after waiting at most the racy window, and the recorded baseline modification time lies at least the racy window before the baseline was taken

#### Scenario: Old file opens without waiting
- **WHEN** a database file whose modification time lies further in the past than the racy window is opened
- **THEN** open does not wait for the racy window

#### Scenario: File changes during the racy wait
- **WHEN** the data file is written while open waits for the racy window
- **THEN** open fails with `LBJ-storage-database-changed` and exposes no database

### Requirement: Fingerprint validation names the changed components
Validating the fingerprint SHALL compare the current fingerprint with the open-time baseline. A mismatch SHALL fail with the stable diagnostic `LBJ-storage-database-changed`, which names the database file and every component that differs: identity, size, modification time, or header. The comparison MUST NOT create, write, lock, or delete any file.

#### Scenario: In-place page rewrite
- **WHEN** a non-header page of the data file is rewritten in place after open
- **THEN** the next validation fails with `LBJ-storage-database-changed` naming the modification time

#### Scenario: Replaced by rename
- **WHEN** another file is renamed over the data file's path after open
- **THEN** the next validation fails naming the identity

#### Scenario: Truncated or extended
- **WHEN** the data file is truncated or extended by whole pages after open
- **THEN** the next validation fails naming the size

#### Scenario: Header-only change with the modification time restored
- **WHEN** only the header page is rewritten after open and the file's modification time is then set back to its baseline value
- **THEN** the next validation fails naming the header only

### Requirement: A changed database stays stale
The first failed validation SHALL mark the database stale. Every later read-snapshot acquisition, query, and lazy load on a stale database SHALL fail with `LBJ-storage-database-changed` before it reads any page, and no read SHALL clear the stale state. Closing a stale database SHALL succeed and release everything as for any other database.

#### Scenario: Next query refuses
- **WHEN** a validation failed on a database and a new query is executed on any of its connections
- **THEN** the query fails with `LBJ-storage-database-changed` before any worker runs and no page is read

#### Scenario: Stale even after the file is restored
- **WHEN** a database became stale and the data file's original bytes and modification time are then restored
- **THEN** the next snapshot acquisition still fails with `LBJ-storage-database-changed`

#### Scenario: Stale database closes cleanly
- **WHEN** a stale database is closed
- **THEN** close releases the file handle once, and memory, page-cache, and lease balances return to zero

### Requirement: Checkpoint detection takes no lock
Ladybug4j SHALL NOT lock the data file and SHALL NOT read, create, or lock the native checkpoint sidecar files `<db>.checkpoint.intent.lock` and `<db>.checkpoint.apply.lock`. A native read-write process MUST be able to open, commit to, and checkpoint a database while Ladybug4j has it open.

#### Scenario: No lock on the data file
- **WHEN** a database is open in Ladybug4j and has served queries
- **THEN** the system's lock table lists no lock on the data file's inode held by the Ladybug4j process

#### Scenario: Leftover sidecar does not block reads
- **WHEN** a checkpoint sidecar lock file exists beside a clean database
- **THEN** open and queries succeed and the sidecar file is unchanged

### Requirement: Checkpoint detection is claimed with its qualified scope
The support matrix SHALL carry a storage entry for checkpoint detection that states the guarantee: every returned result is a consistent view of the checkpointed state that open recorded, and native writers are never blocked. Its scope SHALL state the racy-window bound and that same-process native writers and network filesystems with attribute caching are unsupported.

#### Scenario: Matrix entry present
- **WHEN** the support matrix is regenerated
- **THEN** it contains the checkpoint-detection entry with diagnostic `LBJ-storage-database-changed` and the qualified scope, and the pending-artifact entry is unchanged

### Requirement: Native checkpoint compatibility record
A one-off run against released `lbug_cli` `v0.21.1`, outside `check`, SHALL be recorded in the change that introduces checkpoint detection, with the asset URL, its SHA-256, the filesystem it ran on, and its observations.

#### Scenario: Native writer is detected
- **WHEN** a native read-write process opens a database Ladybug4j has open, commits, and checkpoints
- **THEN** the record shows that the native open succeeded, that the next Ladybug4j validation failed with `LBJ-storage-database-changed`, and which components changed
