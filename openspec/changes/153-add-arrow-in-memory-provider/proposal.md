# Proposal

Status: draft stub from change 017 (2026-12-25), which shipped the storage provider SPI as code
shape only.

Depends on: 017-add-storage-provider-spi.

## Why

Change 017 proves the SPI with a test provider over the in-memory test tables. A production second
provider is Arrow in-memory tables: Cypher over pyarrow or polars data. Taking data from Python
conflicts with the FFI rule that Java never retains Python-owned memory.

## What Changes

- An Arrow in-memory provider (node and relationship tables from Arrow record batches, adjacency
  built at open). The design decides between a copy at import and a new ownership rule for imported
  buffers, and asks the maintainer.
- The in-memory test sources and the test-only row interpreter (`LogicalPlanInterpreter`,
  `NaiveMatcher`) become a provider conformance kit run by every provider; the two `BLOCKED`
  in-memory gaps of change 146 (two-pair relationship groups, relationship-property value ranges)
  close there.
- A capability descriptor on the handle (zone-map pruning, native index, statistics, visibility)
  replacing the parity ladder F0/W0/F1/I0/F2/Q1/A0; access paths reported as provided, derived or
  scan.
- Snapshot identity and `db_version()` for a non-native provider.

## Capabilities

### Modified Capabilities
- `storage/provider-contract`, `main/client-session`, `python/embedding`,
  `testing/storage-fixtures`.

## Impact

`storage`, `processor` (in-memory sources), `main`, `python`.
