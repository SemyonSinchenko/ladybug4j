# Spec Delta

## ADDED Requirements

### Requirement: Collected statistics are validated before publication
A statistics collection SHALL validate the checkpoint fingerprint after its last file read and before it caches any table's statistics. On a mismatch it SHALL cache nothing, release every lease and pin, leave the database stale, and fail with `LBJ-storage-database-changed`. A collection on a stale database SHALL fail with that diagnostic before any read.

#### Scenario: Collection overlapping a rewrite
- **WHEN** a page of the data file is rewritten while relationship direction statistics are being computed for a statement
- **THEN** optimization fails with `LBJ-storage-database-changed`, no table's statistics are cached, lease and pin balances return to their baselines, and the database is stale

#### Scenario: Collection on a stale database
- **WHEN** a statement is optimized on a database that is already stale and its tables' statistics are not yet cached
- **THEN** it fails with `LBJ-storage-database-changed` before any statistics page is read
