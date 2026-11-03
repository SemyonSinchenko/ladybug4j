# Proposal

Depends on: 151-add-table-functions.

## Why

The remaining scalar types complete the type tranche. Node and relationship values moved
to change 113 and path values to change 114.

## What Changes

- BLOB, UUID and JSON (if read-only decode is defined at `v0.22.1`), each with:
  - native decode, binding and casts;
  - comparisons;
  - query-parameter mappings (change 120);
  - Arrow export;
  - key encoding through the per-type operations of change 106.
- Contract table updates (maintainer-approved) and exhaustive-switch extensions.
- **Tests:** decode fixtures and export round-trips.

- Spill round-trip (change 138) for every type this change adds, because spilling
  lands before it.

## Non-goals

Writes; node, relationship and path values (changes 113 and 111).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `binder/query-binding`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `main`. Support-matrix: BLOB, UUID and, if decodable,
JSON move to QUERY.
