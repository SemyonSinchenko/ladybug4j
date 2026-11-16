# Proposal

Depends on: 128-count-workers-from-source-work; 124-15-run-third-performance-checkpoint (the
profiles and JMH allocation data this change starts from).

## Why

Every LDBC query allocates 84-376 KB of heap per execution in the change 124.15 JMH runs (GC
profiler, SF0.1, 1 worker), including q03, which runs in 68 us; native finishes q03 in about
10 us. The night's allocation profiles of the ten worst queries (second half of each recording)
attribute the bytes to per-execution, per-worker and per-operator state, not to rows:

| Share | Site |
|---:|---|
| 6.7 % | `SemiMask::create`: a heap `long[]` bitmap sized by the target table, per execution |
| 5.9 % | `HeapScratch::ensure` for the node-scan position scratch |
| 7.8 % | `OperatorProfile` arrays, one per worker; 2.9 % `QueryProfile` |
| 4.7 % | `HashJoinProbe$FlatKeyState` key arrays |
| 2.8 % / 2.5 % | `RelTableScanState` arrays; `PagePins` tables |
| 3.1 % | page-sized `byte[]`s: `StreamingTask.validateEndOfStream` and `PageFile.acquireReadSnapshot` |
| ~5 % | `MemoryOwner`, `BufferLease` and segment objects, one set per buffer |

The fixed costs that come with them are visible in the change 104.6 attribution of the same
night: root-pipeline setup 37-93 us, end of production 7-105 us, the result handshake 12-110 us,
and region chunks zero-filled per execution (`ExecutionRegion::drawChunk`, 1.4 % of CPU).

Data-sized heap arrays per execution also conflict with the hot-path rules: a semi mask over a
table of millions of nodes is a G1 humongous object allocated anew for every execution.

## What Changes

- **Inventory:** per site, bytes and objects per execution against plan size, worker count and
  data size, from a JFR allocation profile of every LDBC query at SF0.1 and SF1 and the JMH GC
  profiler; recorded in design.md.
- **Data-sized state off the heap:** semi masks become governed off-heap bitmaps (the same
  Arrow-polarity `Validity` word helpers as vector validity), leased from the execution's region
  and reused across executions of a prepared statement where the domain allows.
- **Per-execution state reused or sized by need:** profiles allocated lazily or per pipeline,
  scan scratch and key state from worker-local pools, no page-sized buffer per execution for the
  fingerprint checks, no zero-fill of region chunks that every writer overwrites.
- **A heap budget per execution** in the allocation-budget tests: independent of data size, with
  the bound the inventory measures.
- **Gate (at most one hour):** JMH `LdbcExecutionBenchmark` at 1 and 4 workers with the GC
  profiler, and LDBC SF0.1 and SF1, the 128 tree against HEAD.

## Non-goals

- Changing plans, operators or storage formats; native memory layout of vectors.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/pipeline-runtime`: per-execution heap independent of data size; semi masks off the
  heap.

## Impact

- `processor` (semi masker, profiles, task setup and end), `storage` (scan states, page pins,
  snapshot), `common/memory` (region chunk zeroing), allocation-budget tests in `processor` and
  `main`, the kit's gate profile.
