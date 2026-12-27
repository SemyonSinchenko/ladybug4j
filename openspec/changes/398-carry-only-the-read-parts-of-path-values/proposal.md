# Proposal: Carry only the read parts of path values

Status: draft stub from the FinBench gap analysis after change 378 (2026-12-27); scope to be
designed. First of four drafts (398-401) for the recursive FinBench queries; this one is expected
to give the largest share.

## Why

Change 378 made FinBench tcr1, tcr2, tcr3, tcr5 and tcr8 run (all five official SF0.1 bindings
return the neo4j/duckpgq reference results). They are now 4-7x slower than the competitors.
Measured locally (maintainer laptop in the dev container, SF0.1, 12 workers, interpreted, one
session, 60 warm-up + 40 measured executions cycling the five official bindings, CPU frequency not
pinned, so proportions only), total / prepare / run in ms: tcr1 35.2 / 14.0 / 18.2, tcr2 35.7 /
18.5 / 16.0, tcr3 20.0 / 6.4 / 13.2, tcr5 27.8 / 12.3 / 14.1, tcr8 45.1 / 17.8 / 23.7. On run
`aws-all-main` (m7a.4xlarge, 16 workers) native 0.24.1 takes 2.0-8.3 ms and neo4j 0.8-2.0 ms per
query; native v0.22.1 cannot bind the benchmark's variants, so there is no same-host oracle.

Per-operator profiles (first binding, same setup) show one cost in every run phase: the path
property probe's relationship build scans every `Account` and every windowed `TRANSFER` edge with
all their properties (3,810 nodes, 13,087 edges; 31,273 `TRANSFER|WITHDRAW` edges in tcr8), about
30 ms of summed worker time and 8-19 ms of wall time, while the recursive extend returns 0 rows.
The path is tracked and every node and relationship property built because a whole path value is
read:

- tcr2 projects `p` in `WITH p, other, ts` and never reads it again;
- tcr3 reads `p` only in `p IS NULL` (change 378 made that test read the value);
- tcr1 reads `length(p)` and `properties(rels(p), 'createTime')`; tcr5 adds `properties(nodes(p),
  'id')`; tcr8 reads `properties(rels(p), 'amount')`, `id(list_extract(rels(p), k))` and
  `length(p)`. tcr8 also joins `src` and `dst` with every `Account` property only because the path
  value includes its end nodes.

## What Changes

- Drop a carried item no later part reads (native's projection push-down does this for plain
  variables; check what it does for paths before calling it beyond native).
- Rewrite reads of a carried path into its parts at the `WITH` that carries it: `length(p)`,
  `p IS NULL` (as the length's nullness for a recursive path, the first relationship ID's for a
  fixed one), `properties(rels(p), 'x')`, `properties(nodes(p), 'x')`, and `rels(p)[k]`/`nodes(p)[k]`
  field reads; keep the whole value only when it is read as a value.
- The path property probe then fetches only the read properties (and internal IDs), and stops
  tracking paths when only the length is read.

## Open questions

- Whether `p IS NULL` should bind to the length's nullness directly in the binder (as `length(p)`
  binds to `_LENGTH`), which also helps non-carried paths.
- Error order: a part read inside a lambda or `CASE` must keep the rows and errors of reading the
  whole value.

## Capabilities

### Modified Capabilities
- `binder/query-binding` (WITH rewrite), `planner/logical-query`, `function/graph-values`

## Impact

`binder` (`WithProjectionRewriter`, `ExpressionBinder`), `planner` (`PathTracking`,
`PropertyCollector`), `processor` (path property probe columns).
