# Proposal

Draft stub from change 013-3 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-3-rewrite-aggregation-and-counting (design D1).

## Why

013-3 adds the opt-in rule `AggregateKeysByNodeId`: an aggregate keyed by `STRING` properties of a node groups by
the node's internal ID and fetches the properties once per group. It runs after join order, which is computed from the
statement's collected properties, so the join order is still the one chosen while the names flowed through the joins.
On bi04 (country x tag pair counts) the rule takes 3.24 s to 2.19 s at 1 worker (host C), while the same query
written to return only the IDs runs in 1.40 s (host A; scope: AWS c7i, C1E/C6 off, LDBC SF1, warm jshell, two rounds
of 12 runs, medians; indicative only). The rest of the gap is the join order chosen for name payloads.

## What Changes

1. Apply the key rewrite to the bound statement before join order, so enumeration sees the ID-keyed aggregate and
   no name properties below it, and the property fetch is planned as a join above the aggregate.
2. Measure bi02, bi04, ic04 and q19 against the plan-level rule, native and a same-tree noise cell, at t1 and t8.
