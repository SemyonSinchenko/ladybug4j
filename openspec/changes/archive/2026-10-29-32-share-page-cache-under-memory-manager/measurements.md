# Measurements: shared page cache (smoke)

**This is a smoke result, not a full benchmark.** It is one local run of the `smoke` preset. The
full AWS matrix was not run.

## Scope

- Command: `./gradlew jmh -Ppreset=smoke -Pinclude='StorageReadBenchmark'`, run in each tree.
- Preset `smoke`: 1 fork, 2 × 1 s warm-up, 3 × 1 s measurement, `-prof gc`.
- Fixture: `fixtures/native-v47/mid-scale/mid-scale-db` (48,672,768 bytes), the same file in both runs.
- Before: the committed tree at `a77ca59`, exported with `git archive`. The same
  `nodeScanWarmSharedCache` case was added to it. There it uses two scan states, each with its
  own per-scan `PageFrames`.
- After: the working tree of this change. Every scan reads through one `BufferManager` over a
  1 GiB `MemoryManager` (PAGE_CACHE share 400 MiB).
- Both runs used the same dev container, one after the other. No other build was running.
- `pageReads` is the total over every measurement iteration. Divide it by `ops` to get reads per
  operation.

## Results

| Benchmark | before ns/op | after ns/op | before B/op | after B/op | before pageReads | after pageReads |
|---|---:|---:|---:|---:|---:|---:|
| nodeScanBitpackedInt64 | 8,698.6 ± 374.3 | 7,227.3 ± 1,294.2 | 60.9 | 60.8 | 865,868 | ≈ 0 |
| nodeScanNullableDate | 7,965.0 ± 382.3 | 7,397.4 ± 250.6 | 54.9 | 54.8 | 384,383 | ≈ 0 |
| nodeScanDictionaryString | 58,476.2 ± 6,169.4 | 56,759.0 ± 4,017.7 | 126.6 | 126.5 | ≈ 0 | ≈ 0 |
| **nodeScanWarmSharedCache** | 7,778.2 ± 513.3 | 7,215.4 ± 853.2 | 60.8 | 60.8 | 968,301 | ≈ 0 |
| csrExpandHub | 24,908.4 ± 4,071.9 | 23,837.1 ± 2,435.1 | 144.2 | 144.2 | ≈ 0 | ≈ 0 |
| csrExpandSparse | 1,184.5 ± 481.4 | 1,235.2 ± 189.8 | 3,244.0 | 3,244.0 | ≈ 0 | ≈ 0 |
| csrRangeCount | 14,495.9 ± 359.0 | 14,419.1 ± 192.7 | 0.11 | 0.11 | ≈ 0 | ≈ 0 |

## Reading

- Warm shared-cache case: before, each of the two scan states re-read its pages from the file
  through its own 64-frame budget, about 2.5 reads per batch. After, the second state hits the
  pages the first one loaded, and steady-state batches do no file read. Time per op is within
  the smoke error bars.
- The cases whose working set is larger than one scan state's old frame budget behave the same
  way: the bit-packed INT64 and nullable DATE scans drop from 2.5 and 1 reads per batch to zero.
- The CSR cases did not change. Their working sets already fit the old per-scan frames.
- **Allocation:** the warm case allocates 60.8 B/op both before and after. The shared cache adds
  no allocation per page or per pin. The 60.8 B/op is the pre-existing per-batch write-view
  shells. These shells fall within `NodeTableScanState.SCAN_STATE_BUDGET_BYTES`, which
  `ScanAllocationBudgetTest` asserts. Removing them would mean changing the decode path, which
  this change does not touch; the task 5.2 criterion is therefore that the cache adds no
  allocation over the baseline.
