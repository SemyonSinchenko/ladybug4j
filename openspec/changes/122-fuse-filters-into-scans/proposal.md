# Proposal

Depends on: 121-select-kernel-flavors-per-batch.

## Why

Filters applied after full decode waste decode work on rows that fail. Lowering filters into scan and decode (late materialization) is a candidate win, to be justified by measurement like every codegen extension. Temporal predicates are the main target: timestamps are stored with frame-of-reference and bit-packing codecs, and a range predicate on them can be tested on the still-encoded values.

## What Changes

- Filter predicates over scanned columns are pushed into the scan. The predicate
  column decodes first, and the other projected columns decode only for surviving
  rows.
- Zone-map or statistics skipping, where native metadata provides min/max.
- **Predicates on encoded values:** for the integer, date and timestamp codecs of
  `v0.22.1` (constant, bit-packed with frame of reference, and others found by
  inventory), a comparison with a constant is rewritten at compile time against
  the encoded domain, for example `ts > c` becomes `packed > c - base` per chunk.
  It is evaluated without decoding. A value outside the encoded range decides the
  whole chunk. Per-chunk codec facts come from change 119.
- Applies to node scans and to relationship property columns that extend reads,
  for change 123.
- The operator boundary stays visible in `EXPLAIN`. Generated code fuses only within
  the scan's straight-line block, and CSR extend still ends a block.
- Kept only with a decision record from the change 27 harness on the change 47
  dataset and the change 103 class A queries. Otherwise the change is closed with the negative result recorded.

## Non-goals

Cross-operator fusion beyond scan+filter.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`, `codegen/query-specific-simd`.

## Impact

`storage`, `processor`, `codegen`.
