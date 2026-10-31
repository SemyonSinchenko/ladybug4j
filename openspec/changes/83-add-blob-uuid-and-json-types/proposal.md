# Proposal

Depends on: 79-add-struct-map-union-types.

## Why

The remaining scalar types complete the type tranche. Node and relationship values moved
to change 94 and path values to change 73.

## What Changes

- BLOB, UUID and JSON (if read-only decode is defined at `v0.22.1`), each with:
  - native decode, binding and casts;
  - comparisons;
  - query-parameter mappings (change 92);
  - Arrow export;
  - key encoding through the per-type operations of change 91.
- Contract table updates (maintainer-approved) and exhaustive-switch extensions.
- **Tests:** decode fixtures and export round-trips.

## Non-goals

Writes; node, relationship and path values (changes 94 and 73).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `binder/query-binding`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `main`. Support-matrix: BLOB, UUID and, if decodable,
JSON move to QUERY.
