# Design

## Context

Change 135: JMH `gc.alloc.rate.norm` per query (jmh-a), runner memory and process facts
(`heapAllocatedBytesPerExecution`, `ownersPerExecution`, `arenaClosesPerExecution`, context
switches over the measured runs) for gaps-a SF0.1 and SF1, `perf stat` per engine, async-profiler
allocation profiles in the diagnostic forks.

## Decisions

### D1. Attribution set

q03, q09, q13, q19, q21, q29, q30 (point lookups, data-growing allocators, the heaviest hand-offs)
at SF0.1 and SF1, one worker, long warm-up: allocation by site (async-profiler `alloc` cut to the
measured window), owners by kind, hand-offs by cause. Output: a table of constant and
data-dependent parts per query, ranked by time share.

### D2. Steps and gate

One step per ranked cause, each with an allocation-budget test (AGENTS.md "Evidence") and an AWS
measurement against HEAD in the same session (the attribution set plus LDBC SF0.1 and SF1 at 1 and
4 workers). Kept when it lowers the target's time beyond the noise rule without regressions.
