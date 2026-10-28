# Proposal

Depends on: 75-add-list-and-array-types.

## Why

Nested types appear throughout real schemas and results. STRUCT, MAP and UNION need offset/validity-correct vectors, decode, and export.

## What Changes

- For STRUCT, MAP and UNION:
  - native decode (child columns, offsets, validity), with offsets validated as
    monotonic and in-range;
  - nested `ValueVector` support without a second hierarchy;
  - binding and functions;
  - Arrow export mapping;
  - key encoding where native allows comparison.
- Field access, map functions, union tag semantics, and nested Arrow export (struct, map and dense union).
- Update the contract `Types` table support levels (maintainer-approved), and extend
  every exhaustive switch.
- **Tests:** empty, null and nested-null values; deep nesting; sliced vectors;
  compatibility decode fixtures.

## Non-goals

Other types.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `common/vector-memory`, `storage/native-node-scan`, `binder/query-binding`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `function`, `main`.
