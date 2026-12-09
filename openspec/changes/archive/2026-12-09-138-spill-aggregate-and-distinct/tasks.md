## 1. Memory and spill plumbing

- [x] 1.1 `MemoryScope.markSpillable()`; allocations in a spillable scope use owner arenas counted as `RegionFallback.SPILLABLE` (design D6), with a test under an execution region
- [x] 1.2 `SpillableRun` hook for files beyond the main one, deleted on drop; tests
- [x] 1.3 `common.spill.SpillVectors` and `SpillSchema`: Arrow fields, field nodes and buffers of a canonical store tree, and a restore into adopted spillable owners; round trips covered by the list, struct and node-payload spill queries

## 2. Hash-table seal, spill and restore

- [x] 2.1 State column widths on the table; chunks closed for appends at a seal; per-chunk string stores; lazy merged-partition arrays when spilling
- [x] 2.2 `WorkerPartitions.seal()` producing runs; `RowBuffer` spill description and restore; chunk restore from a read-back batch
- [x] 2.3 Copy of stored entries into a pass table (`appendStored`) and a one-partition pass table factory
- [x] 2.4 Hash-table round-trip tests: seal, write, restore for every column form and string state

## 3. Aggregate consumer and runs

- [x] 3.1 `HashTableRun` and `AggregateConsumer` (design D1-D3); `OperatorSpill` per operator with counters
- [x] 3.2 Sink: register when the plan spills, `checkGrant` per batch, final seal at `combine`, drop on close; `HashAggregate.spillable()`
- [x] 3.3 Scan: pin and read back a partition's runs, drop at release; passes for partitions larger than the room (design D5)
- [x] 3.4 Profile metrics and the JFR spill event (design D8)

## 4. Tests

- [x] 4.1 Results equal without spilling, forced with tiny limits: fixed-width, string, internal-ID, nested and node keys and payloads; `DISTINCT` aggregates; distinct; one and several workers; interpreted, eager and adaptive modes
- [x] 4.2 Passes: one hash partition larger than the room; the depth limit
- [x] 4.3 Failure and cancellation during a run write and during read-back; quota exhaustion; corrupted file; no spill file, no leak
- [x] 4.4 Profile counters and JFR events (the sink's spilling-off allocation budget is pinned by the existing allocation tests; checkGrant allocates nothing)

## 5. Gates

- [x] 5.1 Support metadata of `AGGREGATE` and `DISTINCT`; regenerate `support-matrix.json` and `build-manifest.json`
- [x] 5.2 Focused tests, `checkFormat`, `check` and `pythonTest` on AWS
- [x] 5.3 Smoke with spilling off (typed medium group, agg, distinct) against HEAD; a spilling run with a small limit for the record
