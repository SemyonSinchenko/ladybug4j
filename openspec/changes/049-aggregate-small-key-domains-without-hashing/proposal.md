# Proposal

Draft stub from change 013-3 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-3-rewrite-aggregation-and-counting (candidate C40, deferred there).

## Why

Every grouped aggregate hashes its keys, also when the key domain is a few values known from the type (BOOL, INT8)
or from statistics (a small dense integer range). Evidence (005 session; AWS c7i.4xlarge, C1E/C6 off, smoke, one
fork, indicative only): scenario `edge-group-channel` (4 groups) spends 22 % of its CPU in the hash table's
`locateAll`/`findOrAppend` and runs at 2.0-2.4x native (`openspec/history/measurements.md`, 005 losses). 013-3 took
the plan-shape candidates (C35, C36) and left this execution candidate: it needs a second aggregate-state layout,
its kernel decision record and allocation-budget tests, which did not fit that change.

## What Changes

1. An array-indexed aggregate state for keys whose domain is bounded by type or by planner statistics (bound and
   validity checked once per batch; a value outside the domain falls back to the hash state for the rest of the
   execution), merged across workers by index.
2. A kernel decision record measuring it against the hash aggregate at 1 and 8 workers for 2-256 groups, with the
   null group and selections.
3. Scenario `edge-group-channel` and the LDBC-shaped aggregates measured on the 005 matrix against the current
   hash aggregate (HEAD-vs-HEAD noise cell, four forks).
