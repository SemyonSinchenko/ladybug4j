# Proposal: Partition hash aggregates by key hash

Status: draft stub, from the spill-suite analysis against DuckDB of 2026-12-29. Part of the
maintainer's fix batch; the largest piece of it. Not implemented.

## Why

Aggregates with millions of groups are slow and do not finish under the spill profile (SF1,
2 GiB cgroup): ladybug4j times out on a1 and a2 (300 s), where DuckDB takes 13.5 s and 91 s.
At SF0.1 (laptop, 86912b8b), a2's aggregate:
- resets each worker's table 294 times when it fills;
- keeps 9.85 M partial entries (525 MB) for 4.1 M groups;
- merges them in one final pass (`aggregate_merged` 5.7 M; the next pipeline's CPU is 4.9 s).

DuckDB 2.0.1 runs a2 in 242 ms against 861 ms.

DuckDB's aggregate:
- each thread pre-aggregates into a small cache-resident table;
- when that table fills, its rows go to radix partitions by key hash;
- each partition is finalized by one thread, all partitions in parallel;
- under memory pressure whole partitions spill and are read back one at a time.

So the merge is parallel and memory is bounded by one partition, not by the group count.

## What Changes (candidate)

- Radix-partition the thread-local overflow of the hash aggregate by key hash; finalize partitions
  in parallel; spill and reload partitions as the spill unit (Arrow IPC, as other spilled
  state), within the unified memory manager.
- Keep the small-group path (perfect hash, a single table) as it is; choose partitioning by the
  observed group count after the first resets.
- Compact per-group state (fixed-width keys and states in a row layout), measured against today's
  ~53-63 bytes per entry.

## Evidence from the benchmark run of 2027-01-02 (ladybug4j 53a9826)

The spill suite at SNB SF1 (`aws-spill` profile: cgroup 2G, `max_memory` 1536MiB, 16 threads) still
times out a1 and a2 at 300 s. On the laptop at SF0.1 with `max_memory` 512MiB, a2's final pipeline
`AGGREGATE_SCAN(4.58M) > ... > AGGREGATE()` took 17.8 s wall and 59 s CPU. `HashAggregateScan`
replaces a pass over its room by 16 deeper sub-passes, and `buildPass`/`copyRuns` re-read every run
of the partition for each pass, so the work grows as passes times partition size when the room is
small. Partitioning by key hash at the sink (above) removes the re-reads; a fix limited to the scan
would read each run once per level and route rows to the sub-passes. The hash-join side of the same
suite (j1, j2) fails for a different reason, owned by draft 542.

## Gate

a1, a2, j1, j2 at SF0.1 and SF1 under the spill profile; aggregate JMH with the GC profiler;
LDBC, LSQB, BI, custom and temporal for no slowdown on small-group aggregates; allocation-budget
tests for the partitioned path.

## Capabilities

### Modified Capabilities
- `processor` (hash aggregate), `memory/spilling`

## Impact

`processor` aggregate sinks and scans, spill units.
