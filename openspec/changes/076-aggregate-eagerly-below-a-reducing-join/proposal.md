# Proposal

Draft stub from change 050 (2026-12-19); the maintainer places it in the order table.

Depends on: 050-batch-aggregate-and-distinct-input (candidate C37, design D3), 047-group-by-node-id-before-join-order (`AggregateKeysByNodeId` with
withheld keys).

## Why

050 measured an eager aggregation by hand in the only form the query language offers: a `WITH a, count(*), max(...)`
pre-group by node before the grouping by `a.city` (scenario `edge-group-city`, AWS c7i host B, smoke). It is 1.79x
slower than the plain aggregate (1,053 ms against 588 ms at one worker; native 1,144 ms against 441 ms), because the
pre-group keys by a node of many groups and no join follows to shrink. That is not a fair test of eager aggregation
below a join that reduces rows, such as a pre-count of messages per creator before a join with a selective
person side; bi04's per-country grouping is already covered by `AggregateKeysByNodeId`. The idea stays open.

## What Changes

1. An upper bound on a query whose join after the extension discards most rows (a hand-written plan through the
   logical plan API), against the default sequence and native.
2. If it passes, an opt-in rule that pushes a decomposable aggregate (count, sum, min, max) below such a join, keyed
   by the join key, with a cost guard on group count against join output.
