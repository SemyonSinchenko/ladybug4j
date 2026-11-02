# Proposal

Depends on: 104-spike-execution-model.

## Why

Profiles of the LDBC SF0.1 regression queries (change 104, design "Per-execution overhead") show
that scanning dictionary string columns dominates most warm executions: 40–89 % of CPU samples in
8 of 10 profiled queries (q01, q07, q09, q17, q20, q23, q26, q27), against native times of 0.05–0.9
ms for the same queries. The work is not in the bytes copied but in the per-value calls around
them. For every non-null string, `Column.copyStrings` calls `Column.copyBytes`, which:
- looks up the dictionary data segment of the value;
- pins and unpins the value's page (`PagePins.pin` / `unpin`);
- issues one `MemorySegment.copy` of a few bytes, whose bounds and overlap checks
  (`AbstractMemorySegmentImpl.overlaps`) alone take 16–23 % of the samples;
- records the copied bytes and values in the scan metrics.

That is lease and metrics work per value inside a scan loop, which the hot-path rules of
`AGENTS.md` forbid. A second per-value path appears when a morsel's references are sparse:
`resolveSparseRanges` decodes each value's offset pair with `Column.valueAt` →
`IntegerBitpacking.decodeOne` → `unpackTail`, twice per row (q20: 28 % of samples).

## What Changes

- **Page-window copies.** `copyStrings` walks the morsel's resolved byte ranges in order and,
  per dictionary data page touched, pins the page once, copies every range that lies in it with a
  plain bounded loop over the pinned segment (or one bulk copy when consecutive ranges are
  contiguous in the dictionary), and unpins it once. A range that crosses a page boundary is split
  at the boundary, as today.
- **Batch accounting.** Copied-bytes and decoded-values metrics are accumulated in locals and
  recorded once per page window.
- **Grouped sparse offset decode.** Sparse references decode their offset pairs by bit-packing
  group: each group (the codec's unpack unit) that holds a referenced index is unpacked once into
  scratch, and every referenced pair in it is read from there. Dense spans keep their contiguous
  window.
- The guarantees of "Dictionary strings copy bytes once" stay: validation precedes any copy, and
  each value's bytes are copied exactly once.

## Non-goals

Predicate evaluation inside the scan without copying, and use of the native primary-key or ART
indexes for equality filters (both would remove whole scans; separate changes); the `CONTAINS`
kernel (q20, 24 % of samples), which belongs to the string-function tranche.

## Capabilities

### Modified Capabilities
- `storage/native-node-scan`: "Dictionary strings copy bytes once" (page-window copies, batch
  accounting); "Scattered references decode only their own offsets" becomes "only the bit-packing
  groups holding their offsets"; "Node-scan steady-state allocation budget" gains a scenario that
  a string morsel pins each touched data page once.
- `storage/native-csr-scan`: the same for string relationship properties, if its string path
  shares `Column.copyStrings` (to verify when the change is planned).

## Impact

`storage` (`Column`, `Codecs.IntegerBitpacking`, `PagePins` usage), its allocation-budget and
fixture tests, `LdbcExecutionBenchmark` and `StorageReadBenchmark` as the gate. No support-matrix
entry changes status.
