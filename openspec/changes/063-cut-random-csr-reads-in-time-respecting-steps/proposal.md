# Proposal

Draft stub from change 039 (2026-12-17); the maintainer places it in the order table.

Depends on: 039-speed-up-time-respecting-step.

## Why

After 039's level sort, the time-respecting step on temporal `medium` (AWS host C, c7i, interpreted, 1 worker,
async-profiler, one session, `c02_paths_k2_count`) spends about 44 % in relationship-column decode and 16 % in
CSR header reads. Both are memory latency, not instructions: per-value word loads instead of byte loads, a
branch-free decode loop and a binary segment search moved the samples between frames without changing the time
(039 design D2). The bound nodes of a level are sorted but sparse over 1M accounts, so every header pair and every
adjacency run touches a cold line or page.

## What Changes

- Measure, each with its own gate: decoding a level's headers per node group in one pass when the bound nodes are
  dense enough (the span gap of draft 058), issuing the header and adjacency reads of a vector of bound nodes before
  consuming them (software pipelining across nodes, so misses overlap), and skipping the null-mask decode of a
  column chunk without nulls.

## Impact

`storage` relationship scans (`RelTableScanState`, `Column`), `graph` time-respecting search.
