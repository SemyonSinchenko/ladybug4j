# Proposal

Depends on: 125-add-nested-value-vectors.

## Why

Nested types appear throughout real schemas and results. LIST and ARRAY need offset/validity-correct vectors, decode, and export.

## What Changes

- For LIST and ARRAY:
  - native decode (child columns, offsets, validity), with offsets validated as
    monotonic and in-range;
  - on the nested `ValueVector` forms of change 125 (no second hierarchy);
  - binding and functions;
  - Arrow export mapping;
  - key encoding where native allows comparison.
- List functions, list comprehension where native supports it. `UNWIND` arrives with change 142.
- Update the contract `Types` table support levels (maintainer-approved), and extend
  every exhaustive switch.
- **Tests:** empty, null and nested-null values; deep nesting; sliced vectors;
  compatibility decode fixtures.

- Builds on the parameterized `LogicalType` from change 35.1.

## Non-goals

Other types.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `common/vector-memory`, `storage/native-node-scan`, `binder/query-binding`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `function`, `main`.
