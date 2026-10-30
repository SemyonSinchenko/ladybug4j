# Spec Delta

## ADDED Requirements

### Requirement: Lazily built indexes are validated before publication
A lazy native index load or index rebuild SHALL validate the checkpoint fingerprint after its last file read and before it publishes the index to its slot. On a mismatch it SHALL publish nothing, release every lease, pin, and buffer it holds, leave the database stale, and fail with `LBJ-storage-database-changed`. A load on a stale database SHALL fail with that diagnostic before any read.

#### Scenario: Rebuild overlapping a rewrite
- **WHEN** a page of the data file is rewritten while a rebuilt index is being built for a lookup
- **THEN** the rebuild fails with `LBJ-storage-database-changed`, the slot holds no index, `DERIVED` bytes and page pins return to their baselines, and the database is stale

#### Scenario: Load on a stale database
- **WHEN** a lookup triggers a first-use index load on a database that is already stale
- **THEN** it fails with `LBJ-storage-database-changed` and no index page is read
