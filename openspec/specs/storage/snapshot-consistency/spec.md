# snapshot-consistency Specification

## Purpose

How reads stay on one consistent checkpointed state of a database: pending-artifact refusal, the checkpoint fingerprint and the stale state, and validation before derived structures are published.

## Requirements

### Requirement: Pending-artifact refusal
Normal database open SHALL refuse before query initialization, and every read-snapshot acquisition SHALL refuse, when an active WAL, frozen WAL, or shadow artifact is present beside the database, without mutating any artifact. Storage reads inside an acquired snapshot MUST NOT repeat the check; an artifact that appears after acquisition MUST be detected no later than the next acquisition. Catalog inspection and index loads SHALL refuse the same way.

#### Scenario: Pending artifacts block open
- **WHEN** normal database open detects an active WAL, a frozen WAL, or a shadow artifact
- **THEN** open fails before exposing a queryable database and leaves every artifact untouched

#### Scenario: Artifact appearing after open blocks the next snapshot
- **WHEN** an active WAL appears beside an already open database and a new read snapshot is requested
- **THEN** snapshot acquisition fails with the pending-artifact diagnostic without mutating any artifact

#### Scenario: Reads within a snapshot do not touch the file system
- **WHEN** table opens, scans, degree helpers, and count helpers run inside an acquired snapshot
- **THEN** the pending-artifact existence check runs exactly once for that snapshot

#### Scenario: Pending artifacts block inspection and index loads
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database during catalog inspection or a first index load
- **THEN** each refuses without mutation

### Requirement: Pending-artifact diagnostic
The refusal diagnostic, identical for open and snapshot acquisition, SHALL name the path of every detected artifact in the order active WAL, frozen WAL, shadow, say that changes not yet checkpointed cannot be read, and tell the user to open the database once with Ladybug in read-write mode and close it, or run `CHECKPOINT`, before opening it again. It MUST NOT suggest deleting, moving, or renaming an artifact.

#### Scenario: Diagnostic is written for people
- **WHEN** open refuses for any combination of pending artifacts
- **THEN** the diagnostic contains no capability-level name, class name, or change number, and no instruction to delete, move, or rename an artifact

#### Scenario: Several artifacts are named at once
- **WHEN** an active WAL, a frozen WAL, and a shadow artifact are all present, and both open and snapshot acquisition refuse
- **THEN** one diagnostic names all three paths in the order active WAL, frozen WAL, shadow, and both diagnostics are identical

### Requirement: Open-time checkpoint fingerprint
A database SHALL record at open a fingerprint of its data file: the version its byte source reports for the location (identity, which is device and inode for a local file, size, and last-modification time), read from the location without the open handle, and the header-page bytes read through the database's one handle. Open SHALL capture it before reading the header and again after the catalog, storage metadata, index-store, and validation reads; when they differ, open SHALL fail with `LBJ-storage-database-changed`, release everything, and expose no database.

#### Scenario: Fingerprint components are recorded
- **WHEN** a clean fixture database is opened and validated many times while no process writes the file
- **THEN** its fingerprint holds the file's identity, size, modification time, and the exact bytes of page zero, every validation passes, and the database is not stale

#### Scenario: Rewrite during open
- **WHEN** a page of the data file is rewritten after the first open-time fingerprint and before the second
- **THEN** open fails with `LBJ-storage-database-changed` naming the changed components, and memory, page-cache, and lease balances return to their pre-open values

### Requirement: Fingerprint baseline is not racy
The open-time baseline SHALL be taken only once the current time is at least a bounded racy window past the file's modification time, so any later write changes the modification time; the wait SHALL be bounded by that window. A quiescent database written just before open MUST open successfully after at most that wait.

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
Validation SHALL compare the current fingerprint with the open-time baseline, once when each query starts. A mismatch SHALL fail with the stable diagnostic `LBJ-storage-database-changed`, naming the database file and every differing component: identity, size, modification time, or header. The comparison MUST NOT create, write, lock, or delete any file.

#### Scenario: Changed components are named
- **WHEN** after open a non-header page is rewritten in place, another file is renamed over the path, or the file is truncated or extended by whole pages
- **THEN** the next validation fails with `LBJ-storage-database-changed` naming the modification time, the identity, or the size respectively

#### Scenario: Header-only change with the modification time restored
- **WHEN** only the header page is rewritten after open and the file's modification time is then set back to its baseline value
- **THEN** the next validation fails naming the header only

### Requirement: A changed database stays stale
The first failed validation SHALL mark the database stale. Every later read-snapshot acquisition, query, and lazy load on a stale database SHALL fail with `LBJ-storage-database-changed` before it reads any page, and no read SHALL clear the stale state. Closing a stale database SHALL succeed and release everything as for any other database.

#### Scenario: Next query refuses
- **WHEN** a validation failed on a database and a new query is executed on any of its connections, even after the file's original bytes and modification time are restored
- **THEN** the query fails with `LBJ-storage-database-changed` before any worker runs and no page is read

#### Scenario: Stale database closes cleanly
- **WHEN** a stale database is closed
- **THEN** close releases the file handle once, and memory, page-cache, and lease balances return to zero

### Requirement: Checkpoint detection support entry
The support matrix SHALL carry a checkpoint-detection storage entry, diagnostic `LBJ-storage-database-changed`, whose scope states: each query starts on the checkpointed state open recorded, checked once at its start; without `exclusiveReads` native writers are never blocked, so a checkpoint mid-query can mix states; with it a running query keeps a starting native writer out; the racy-window bound; same-process native writers and attribute-caching network filesystems are unsupported.

#### Scenario: Matrix entry present
- **WHEN** the support matrix is regenerated
- **THEN** it contains the checkpoint-detection entry with diagnostic `LBJ-storage-database-changed` and the qualified scope, and the pending-artifact entry is unchanged

### Requirement: Statistics snapshot tag
Statistics SHALL be tagged with a snapshot identity derived from the database ID, the catalog and metadata page ranges, and the header's data-file page count, which a native checkpoint rewrites.

#### Scenario: Checkpoint changes the tag
- **WHEN** two headers differ only in the catalog page range, the metadata page range, or the data-file page count, including changes to two fields that a linear fold would cancel
- **THEN** their snapshot tags differ

### Requirement: Derived structures validate before publication
A lazy native index load, an index rebuild, and a statistics collection SHALL validate the checkpoint fingerprint after their last file read and before publishing or caching their result. On a mismatch they SHALL publish nothing, release every lease, pin, and buffer, leave the database stale, and fail with `LBJ-storage-database-changed`. On a stale database they SHALL fail with that diagnostic before any read.

#### Scenario: Rebuild or statistics overlapping a rewrite
- **WHEN** a page of the data file is rewritten while a rebuilt index is built for a lookup, or while direction statistics are computed for a statement
- **THEN** the build or optimization fails with `LBJ-storage-database-changed`, no index or statistics are published or cached, `DERIVED` bytes, leases, and pins return to their baselines, and the database is stale

#### Scenario: Loads on a stale database
- **WHEN** a lookup triggers a first-use index load, or a statement needs uncached statistics, on a database that is already stale
- **THEN** it fails with `LBJ-storage-database-changed` before any index or statistics page is read
