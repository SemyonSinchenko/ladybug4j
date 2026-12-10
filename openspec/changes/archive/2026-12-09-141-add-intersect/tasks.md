# Tasks

## 1. Processor

- [x] 1.1 `HashJoinBuild` intersect mode: `INTERSECT_BUILD` type, list group led by the intersect ID, per-batch sort of the list positions in reused scratch (design D1)
- [x] 1.2 `RowBuffer.copyRows(long[] …)` with per-worker nested readers and absent vectors skipped
- [x] 1.3 `Intersect` operator: flat keys, build-tuple combinations, galloping run intersection with cross products, resumable output, payload gathers (design D2-D4)
- [x] 1.4 `PhysicalMapper`: map the logical intersection, remove the mapping rejection; `ProcessorContracts.INTERSECT` implemented
- [x] 1.5 Spill: intersect and path-property probes load spilled builds whole in `Task` and `StreamingTask` (design D5)
- [x] 1.6 Hot-method list and explain output

## 2. Planner and optimizer

- [x] 2.1 Cost-based enumeration offers intersections (remove `offersIntersections`)
- [x] 2.2 q30 against native's recorded plan; `BenchmarkNativePlanTest`, goldens, `hj-two-key-cycle` shape assertion
- [x] 2.3 Tests that expected the intersect diagnostic move to executing intersections

## 3. Tests

- [x] 3.1 Unit tests: the list sort over sorted, reversed, duplicated, mixed-table and random lists (`IdListSortTest`); duplicates, skew and empty lists through queries (3.2)
- [x] 3.2 Query tests: triangles, self-loops, parallel edges, empty lists, long lists over several batches, multiplicity, 1 and 4 workers, against hash-join closure results
- [x] 3.3 Spill tests: builds spill and read back; read-back that does not fit fails cleanly
- [x] 3.4 Allocation-budget test for the intersect probe

## 4. Gates

- [x] 4.1 `checkFormat`, `check` on AWS; regenerate `support-matrix.json` and `build-manifest.json`
- [x] 4.2 LSQB SF1 short queries and q30 at one worker against native on AWS; record in design
