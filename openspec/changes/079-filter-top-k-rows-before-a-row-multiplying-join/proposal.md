# Proposal

Draft stub from change 055 (2026-12-20); the maintainer places it in the order table.

Depends on: 055-reshape-plans-beyond-native-operators (candidates C6 and C44, design D1 and D2).

## Why

A top-k whose sort keys all come from one side of a join that only repeats that side's rows pays for every repeat
before rejecting it. LDBC-shaped ic09 (`... (f:Person)<-[:commentHasCreator]-(c:Comment) ... RETURN f.ID, c.ID,
c.creationDate ORDER BY c.creationDate DESC, c.ID LIMIT 20`) at SF1 takes 8,239 ms against native's 5,134 ms (013-1).
Its last pipeline (055 attribution: AWS host A, c7i.4xlarge, C1E/C6 off, 053 tree, interpreted, 1 worker, one
profiled warm run, indicative) is 8,864 ms: the probe that repeats each of 1,530,128 comments once per walk to its
creator 6,696 ms, the projection 750 ms and the top-k 1,316 ms over 10,461,599 one-row batches; the top-k rejected
10,441,121 of them (99.8 %) at its boundary. Scenario `hub-topk` reads `b.id` through a probe below its top-k (24 % of
the query, 054 attribution).

## What Changes

- Candidate: the top-k publishes its current k-th key to a boundary filter placed below the join, on the side the
  keys come from; a row strictly worse than the boundary is dropped there. Ties pass, so order and duplicates are
  unchanged. The boundary only tightens; workers read it once per batch.
- Measure together with drafts 068 (top-k over an unflat key group) and 071 (walk counts), whose savings overlap on
  ic09: each on top of the others.
- Gate: ic09, ic02 and `hub-topk` at 1 and 4 workers against native and the same tree with the rule off, noise cell,
  four forks; LDBC regression set unchanged within the noise band.

## Impact

`processor` (top-k sink, a boundary filter operator or a probe-side check), `planner` (placement below the join).
