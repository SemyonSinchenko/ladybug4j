## 1. Sorted runs

- [x] 1.1 `SortRun.compactBlocks` into physically sorted blocks; block restore from a read-back batch; spill form with list groups as `large_list` of structs (`SpillSchema` and `RowBuffer` support)
- [x] 1.2 `SortedRun` (spillable run of blocks) and `OrderByConsumer` (design D1); `SpillableRun` creation of an already spilled run for pass outputs

## 2. Sink and scan

- [x] 2.1 Sink: register when the plan spills (full sort only), `checkGrant` per batch, seal at `combine`, drop on close; `OrderBySink.spillable()` for full sorts
- [x] 2.2 Scan: merge sources as block sequences with pinning, read-back and release (design D3)
- [x] 2.3 Merge passes when the blocks do not fit the room (design D4)

## 3. Tests

- [x] 3.1 Results equal without spilling under a small limit: string, integer, `DOUBLE` and nested payloads, nulls, one and several workers; ties under the tie contract
- [x] 3.2 Factorized payload groups with `SKIP` and `LIMIT`; top-k never spills
- [x] 3.3 Merge passes; cancellation while spilling and merging; no spill file, no leak

## 4. Gates

- [x] 4.1 Support metadata of `ORDER_BY`; regenerate `support-matrix.json` and `build-manifest.json`
- [x] 4.2 Focused tests, `checkFormat`, `check` and `pythonTest` on AWS
