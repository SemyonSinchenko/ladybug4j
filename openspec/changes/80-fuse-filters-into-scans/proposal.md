# Proposal

Depends on: 59-select-kernel-flavors-per-batch.

## Why

Filters applied after full decode waste decode work on rows that fail. Lowering filters into scan and decode (late materialization) is a candidate win, to be justified by measurement like every codegen extension.

## What Changes

- Filter predicates over scanned columns are pushed into the scan. The predicate
  column decodes first, and the other projected columns decode only for surviving
  rows.
- Zone-map or statistics skipping, where native metadata provides min/max.
- The operator boundary stays visible in `EXPLAIN`. Generated code fuses only within
  the scan's straight-line block, and CSR extend still ends a block.
- Kept only with a decision record from the change 27 harness on the change 47
  dataset. Otherwise the change is closed with the negative result recorded.

## Non-goals

Cross-operator fusion beyond scan+filter.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`, `codegen/query-specific-simd`.

## Impact

`storage`, `processor`, `codegen`.
