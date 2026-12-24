# Proposal

Draft stub from change 103 (2026-12-24); the maintainer places it in the order table.

Depends on: 103-stop-a-shortest-path-search-at-its-destinations.

## Why

With 103 a single-pair unweighted shortest search ends after the level that reaches its destination. LDBC-shaped
ic13 at SF1 then reads 21,518 list entries (levels 1 and 2 of the source's search); a bidirectional search would
read about 335 (085 design D1: exact counts from the SF1 `person_knows_person` CSV, AWS host C, 2026-12-23). A
laptop check of 103 (indicative, loaded laptop, 1 worker by default) still spends about 11-18 ms per ic13
execution, which 21,518 list entries do not obviously explain.

## What Changes

- Attribute ic13's remaining time first (async-profiler CPU and JFR on AWS c7i, 1 and 8 workers): list reads,
  per-execution runtime setup (node state arrays for every Person), masks, endpoint lookups.
- If list reads dominate: a bidirectional first-visit search for one source and one masked destination, meeting
  in the middle, with tied-path enumeration for `ALL SHORTEST` and path splicing for path consumers; if setup
  dominates, cut the setup instead.
- Gate: ic13 at 1 and 8 workers against native and the 103 tree, noise twin, four forks.

## Impact

`graph` (`FrontierRuntime` or a second search), `processor` (`RecursiveExtend`).
