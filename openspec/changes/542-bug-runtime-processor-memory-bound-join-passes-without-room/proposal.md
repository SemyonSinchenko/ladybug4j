# Proposal: hash-join passes explode when the budget leaves no room

Status: draft stub, from the benchmark analysis of 2027-01-02 (ladybug4j 53a9826); not implemented; unplaced.

## Why

The benchmark project's spill suite (`aws-spill` profile: cgroup `MemoryMax` 2G, `max_memory`
1536MiB, so a 384 MiB heap and a 1 GiB data budget, spill on, 16 threads, m7a.4xlarge) fails every
ladybug4j query at SNB SF1: a1/a2 time out, j1 ends in `java.lang.OutOfMemoryError: Java heap
space`, j2 in `page cache of 256 frames (1048576 bytes) exhausted: 256 pinned`, so1/so2 are
OOM-killed by the cgroup. DuckDB runs all of them.

Reproduced on the laptop at SNB SF0.1 (benchmark schema) with `max_memory` 512MiB, each query in a
fresh process: j1 and j2 both end in a Java heap OOM. A heap histogram taken during j1 held
2,734,847 `JoinPasses$Pass` records (87.5 MB) and as many `int[]`.

Cause (`processor/.../join/JoinPasses.java`): `room()` is
`max(0, limit - outstanding + residentRuns - sinkMinimum) / 2`. When it is 0, every partition is
"oversized", and the loop at line 222
`while (bits < MAX_PASS_BITS && need[p] / (1L << bits) > room / 2) bits++` runs to
`MAX_PASS_BITS` (30), after which `planPasses` adds `1 << bits` `Pass` records per partition. The
pass plan grows with 2^30 instead of with the data; no room must fail (or wait for room) rather
than plan a billion passes.

Follow-on seen in the same reproduction: run in one process after a2, every later query fails with
`page cache of 0 frames, 0 pinned`, so budget stays held after a query that spilled. This looks like
draft 531 (page cache starved by retained results) or 538 (statistics passes starve the page
cache); attribute it here or there.

so1/so2/a1 alone passed at SF0.1 with 512MiB (peak RSS 611 MiB including Python); the SF1 cgroup
kills of so1/so2 are not attributed yet (native memory outside the budget, or heap plus budget plus
JIT above 2G).

## What Changes (candidate)

1. Bound the pass plan: cap sub-pass bits by the data (`need[p]` over the minimum useful pass size)
   and treat zero room as "wait for room with a finite timeout, then fail with a managed memory
   error", never as "split without limit".
2. Keep pass records off the data-sized object graph (a primitive plan, not one record per pass).
3. Attribute the page-cache-0 follow-on and the so1/so2 cgroup kills at SF1 under the spill
   profile; fold them into 531/538 or fix them here.
4. A test that runs a spilling hash join with a budget that leaves no room and asserts a bounded
   plan and a managed error or a result; an allocation-budget test for the pass planner.

## Capabilities

### Modified Capabilities
- `processor` hash join spilling; `memory` budget release after a query

## Impact

`processor` (`JoinPasses`, `HashAggregateScan.MAX_PASS_BITS` use), `memory`; the benchmark spill
suite (j1, j2, a1, a2, so1, so2) at SF1.
