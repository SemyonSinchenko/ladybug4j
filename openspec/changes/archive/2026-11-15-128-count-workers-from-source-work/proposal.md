# Proposal

Depends on: 124-15-run-third-performance-checkpoint (the regression and its evidence),
124-13-cut-scheduler-hand-offs (the rule this change replaces), 126-fuse-filters-into-scans.

## Why

Change 124.13 starts `min(threads, ceil(morsels / M))` workers with M = 8 morsels per worker.
The node-scan morsel plan has two regimes: tables with fewer node groups than threads are split
into 2,048-row ranges, but a table with at least as many node groups as threads gets one morsel
per node group (131,072 rows). M = 8 was calibrated on the first regime only and starves the
second. Change 124.15 measured the result (its design, "Worker-count regression analysis"):

- typed `small` core at 4 and 7 workers 2.5x and 3.4x slower than 124.10, the extra workers idle;
- the fan-out ladder at 4 workers 1.5-2.5x more ns per bound node;
- LDBC SF1, one client, 4 workers: 78 -> 31 executions per second;
- under the default idle states, 124.13's 16 % gain at 4 workers is gone (HEAD / 124.12 0.99),
  while M = 1 keeps 30 % (0.70).

M = 1 fixes the multi-group regime (typed `small` 0.25-0.34 of M = 8) but spreads a few small
SF1 sources over workers that only cost wake-ups under shallow idle states (q21, q22 1.7-1.8x).

## What Changes

- **Worker count from the source's work:** a source reports its exact work before it starts (the
  rows its morsels cover; partitions or row ranges for the other counted sources), and the
  pipeline runs `min(threads, ceil(work / W))` workers, at least one, with W a measured bound of
  rows per worker. The morsel plan is unchanged.
- **Measurement seam:** `scheduler.minMorselsPerWorker` is replaced by `scheduler.rowsPerWorker`
  in the runner allowlist.
- **Gate (at most one hour):** typed `small` core, LDBC SF0.1 and SF1, the fan-out ladder, at 1, 4
  and 7 workers, under shallow and default idle states, the 124.13 tree (HEAD after 126) against
  HEAD, two forks per one-worker cell.

## Non-goals

- The morsel plan's sizes, caller-runs (124.13 D1), the scheduler implementation (124.14).
- **Parked (maintainer, 2026-11-15): what `threads` bounds under several clients.** Since
  caller-runs, dependency pipelines run on the clients' own threads, so with `threads = 1` and
  four clients the engine keeps about five cores busy (124.15 load cells, 1 worker per query:
  251 -> 1074 executions per second). Results, cancellation and the memory budget are
  unaffected; load comparisons with native, whose pool is fixed, are not like for like until this
  is decided.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/pipeline-runtime`: the worker count follows the source's exact work.
- `benchmark/perf-harness`: the allowlist entry for the worker bound.

## Impact

- `processor` (`Pipeline.workerCount`, `PhysicalOperator.morselCount` and its sources),
  `benchmark` (allowlist), `benchmark/harness/remote` (gate profile).
