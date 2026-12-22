# Proposal

Draft stub from change 063 (2026-12-22); the maintainer places it in the order table.

Depends on: 063-cut-random-csr-reads-in-time-respecting-steps, 069-batch-bound-nodes-through-chained-flat-extends.

## Why

063's proposal named two levers against the time-respecting step's memory latency that 063 did not take: decoding
a level's CSR headers per node group in one pass when the bound nodes are dense enough, and issuing the header and
adjacency reads of a vector of bound nodes before consuming them, so the misses overlap. 063's attribution (AWS
c7i.4xlarge host C, C1E/C6 off, temporal `medium`, interpreted, 1 worker, one profiled run, indicative; laptop
counters on temporal `small`) found the time spread over about 20 M very short runs per c02 query (about 4.3 values
each), with page pins hitting 92 % and pin capacity making no difference. Neither lever changes the number of runs,
and few misses remain to overlap.

## What Changes

- After 069 moves the per-run setup from per bound node to per batch of bound nodes, re-attribute c02-c05 on
  temporal `medium` and `large`. Implement a lever only if cache or page misses then dominate: header-pass decoding
  for dense levels (the span gap of draft 058) or a read-ahead of the next bound nodes' headers.
- Gate: temporal `medium` and `large` c02-c05 at 1 and 4 workers against the tree before it, 4 rounds, noise twin.

## Impact

`storage` (`RelTableScanState`, `Column`), `graph` time-respecting search.
