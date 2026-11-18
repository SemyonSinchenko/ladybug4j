# Proposal

Depends on: 135-run-fourth-performance-checkpoint (per-execution facts); 135-4-investigate-point-lookup-growth
(shared-arena closes, which this change does not repeat); 130, 131, 131-1 (earlier fixed-cost cuts).

## Why

Every warm execution pays a setup and teardown cost that native does not. Change 135 measured, per
execution of the LDBC regression queries at one worker (runner memory and process facts):

| Fact (geometric mean over 30 queries) | SF0.1 | SF1 |
|---|---|---|
| Heap allocated per execution | 110-512 KB (q03 111 KB) | 1.47x SF0.1; q13 3.2 MB, q19 1.6 MB |
| Memory owners per execution | 26-168 | grows (q03 26 -> 46, q04 35 -> 73, q25 52 -> 101) |
| Context switches per execution | 4-193 | grows (q03 4 -> 41, q30 193 -> 513) |

JMH confirms the heap figure (q03 79 KB in 46 us, about 1.7 GB/s). `perf stat` over the LDBC set at
one worker counted 1.33 million context switches against native's 3,000, and
`StreamingTask$Worker.create` is about a quarter of q03's SF0.1 time. Part of the cost is fixed
(plan-shaped setup per execution); part grows with data, which per-execution setup should not do.

## What Changes

- **Attribute:** per execution, heap allocation by allocation site, memory owners by kind, and
  thread hand-offs (main thread, worker, completion) by cause, for a fixed small query set at SF0.1
  and SF1; split each into plan-shaped (constant) and data-dependent parts (design D1).
- **Bound the growth rate:** per-execution setup may grow with the plan and, by a small bounded
  amount, with the morsels an execution claims (the AGENTS.md allocation budget: per query bounded
  by plan size, per morsel a bounded number of small objects, nothing per row). It may not grow with
  the pages, segments or rows read inside a morsel. Data-sized state (hash tables, dictionaries,
  masks, result buffers) is not setup; it stays in accounted buffers and is reported separately.
  Cut the setup that grows faster than the morsels first (spec delta). Maintainer, 2026-11-17: the
  question is the speed of the growth, not absolute flatness.
- **Report the growth:** per query, the SF0.1-to-SF1 ratio of setup heap, owners and hand-offs
  beside the ratio of morsels claimed and of the query's time.
- **Cut the constant parts** that D1 ranks highest (for example per-execution worker state,
  per-execution owner creation, the main-to-worker hand-off of single-worker executions), each step
  measured separately.

## Non-goals

- Cold start and the first execution (maintainer, 2026-11-17). Shared-arena closes (change 135.4).

## Capabilities

### Modified Capabilities

- `processor/pipeline-runtime`: per-execution setup bounded by plan and morsels; its growth reported.

## Impact

- `processor` (StreamingTask, worker state, result hand-off), `common/memory` (owners per
  execution), `main` (Connection.execute, ResultStream), `benchmark` (attribution facts).
