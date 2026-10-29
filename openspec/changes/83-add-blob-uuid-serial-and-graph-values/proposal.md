# Proposal

Depends on: 82-add-table-functions.

## Why

The remaining scalar types, plus node, relationship and path values as query results, complete the type tranche.

## What Changes

- BLOB, UUID and JSON (if read-only decode is defined at `v0.21.1`).
- Node, relationship and recursive-relationship values returned from queries
  (`RETURN n`), with native struct shapes and Arrow export mapping.
- Contract table updates (maintainer-approved) and exhaustive-switch extensions.
- **Tests:** decode fixtures and export round-trips.

## Non-goals

Writes.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `binder/query-binding`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `main`.
