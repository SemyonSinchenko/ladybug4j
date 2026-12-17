# Proposal

Draft stub from change 013-5 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-5-add-optional-catalog-rules (candidates C12, C13, C15, C16, C26, C43, deferred there).

## Why

013-5 measured one parallelism candidate (node-scan morsels per thread for every table, design D1). The other
execution-shape candidates of its list have no measurement yet:

- C12 parallel order-by scan and C16 concurrent independent pipelines: never measured.
- C13 parallel join finalize: 013-4 profiles found no serial finalize on the LDBC-shaped aggregates (bi04 at 8
  workers used about 4.2 CPUs, 92 % of its samples in the parallel hash-aggregate pipeline; AWS host A, SF1,
  async-profiler, one session), so no case for it yet.
- C15 direction-optimizing BFS: never measured.
- C26 runtime re-planning and worker and path choice from observed numbers: 013-4's `AdaptiveConjunctOrder` is the
  first mechanism that orders work from exact observed facts; join build sizing and re-planning stay open.
- C43 per-execution setup of point queries: LDBC fixed-cost group 1.41x at SF1 / 1 worker, 110-960 KB heap per
  execution (with 008).
- Node-scan morsels per thread for every table (013-5 design D1, measurement-only setting
  `scheduler.splitEveryNodeTable`): geomean 0.946 at 8 workers over LDBC SF1 and the scenario set, with losses
  only on queries of 1-3 ms. A default needs a size rule from table rows and threads and a 005-matrix measurement
  with a HEAD-vs-HEAD noise cell and four forks.
- C42 is done: change 007 sizes workers from expansion (`Pipeline.EXPANDING_WORK_DIVISOR`).

## What Changes

For each candidate: an upper bound first (forced switch or hand-built plan) on the 005 matrix at 1, 4 and 8
workers, then a measurement-only setting or opt-in rule where the bound pays.
