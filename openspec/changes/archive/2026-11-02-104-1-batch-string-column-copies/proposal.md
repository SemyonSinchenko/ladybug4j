# Proposal

Depends on: 104-spike-execution-model.

## Why

Profiles of the LDBC SF0.1 regression queries (change 104, design "Per-execution overhead") show
that scanning dictionary string columns dominates most warm executions: 40–89 % of CPU samples in
8 of 10 profiled queries (q01, q07, q09, q17, q20, q23, q26, q27). Native runs the same queries in
0.05–0.9 ms. The cost is not in the bytes copied. It is in the per-value calls around them. For
every non-null string, `Column.copyStrings` calls `Column.copyBytes`, which:
- looks up the dictionary data segment of the value;
- takes and releases a local page pin (`PagePins.pin` / `unpin`, a hash lookup plus two counter
  updates);
- issues one `MemorySegment.copy` of a few bytes, whose bounds and overlap checks
  (`AbstractMemorySegmentImpl.overlaps`) alone take 16–23 % of the samples;
- records the copied bytes and values in the scan metrics.

That is pin and metrics work per value inside a scan loop, which the hot-path rules of `AGENTS.md`
forbid. A second per-value path appears when a morsel's references are sparse:
`resolveSparseRanges` decodes each value's offset pair with two `Column.valueAt` calls. Each call
pins a page, dispatches through the codec interface, and decodes with the byte-at-a-time
`IntegerBitpacking.unpackTail`, even when the value lies far from the page end (q20: 28 % of
samples in `unpackTail`).

## What Changes

- **Page-run copies.** The string copy walks the morsel's resolved byte ranges in output order. A
  run of consecutive values whose bytes lie in the same dictionary data page shares one local pin.
  Inside a run, ranges that are contiguous in the dictionary merge into one bulk copy. A range that
  crosses a page boundary is split at the boundary, as today.
- **Page-run offset gathers.** Sparse references gather their offset pairs page run by page run.
  Consecutive offset positions in the same offsets page share one pin and one codec call, which
  decodes every position with the codec's word-load path. Dense spans keep their contiguous window.
- **Batch accounting.** Copied-bytes, values-decoded, and scratch-decode counters accumulate in
  locals and are recorded once per page run. Their totals per scan stay as they are. Only page-pin
  and page-hit counts drop.
- The guarantees of "Dictionary strings copy bytes once" stay: validation precedes any copy, each
  value's bytes are copied exactly once, and sparse spans decode only their own offset pairs.

## Non-goals

Predicate evaluation inside the scan without copying, and use of the native primary-key or ART
indexes for equality filters. Both would remove whole scans and belong to separate changes. The
`CONTAINS` kernel (q20, 24 % of samples) belongs to the string-function tranche. Reordering a
morsel's values by dictionary position to get fewer pins is also out of scope (see design D1).

## Capabilities

### New Capabilities

None.

### Modified Capabilities
- `storage/native-node-scan`: adds "Dictionary string copies pin per page run" and "Scattered
  dictionary offsets decode per page run". The existing "Dictionary strings copy bytes once" stays
  unchanged.

Relationship string properties decode through the same `Column` string path
(`RelTableScanState` → `Column.scan`), so `storage/native-csr-scan` needs no delta of its own.
Its string-property tests run as regression coverage.

## Impact

- Code: `storage` (`Column`, `Codec`/`Codecs`, `DecodeScratch`), `PagePins` call pattern
  unchanged.
- Tests: storage fixture, copy-accounting, page-access, and allocation-budget tests.
- Gate: `StorageReadBenchmark` (smoke, local attribution), and `LdbcExecutionBenchmark` through
  kit phase 11 on AWS.
- Support matrix: no entry changes status.
