# Proposal: Merge `MATCH` clauses across a pass-through `WITH` and around optional clauses

Status: draft stub, split from change 407 (GOpt JoinToPattern, 2027-01-01); not implemented;
unplaced. Needs the maintainer's choice of layer and of default or opt-in.

## Why

Join order sees one query graph per `MATCH` clause group, and consecutive plain `MATCH` clauses
merge only inside one query part whose reading clauses are all plain `MATCH` (binder/query-binding
"Match normalization", native's rewriter). Two equivalent phrasings therefore plan as a fixed join
of two separately planned graphs (change 407, `openspec/history/measurements.md` "407 — GOpt audit screens"; laptop, LDBC SF0.1, 12 runs, variant against a
twin of the original, rows equal):

- one comma `MATCH` split into two clauses with `WITH *` between them: q10 100x, q22 23x, q16 7.4x,
  q18 6.9x, q19 6.7x, q07 5.4x, q17 4.2x, q01 3.5x, bi04 3.4x, q03 2.9x, q30 2.7x (all 18
  splittable texts change plan);
- bi07's chain split into two `MATCH` clauses before its `OPTIONAL MATCH` legs: 3.3x.

Native has no relationship uniqueness, even inside one `MATCH` (released `v0.22.1` CLI: with one
`R` edge, `MATCH (a)-[r1:R]->(b), (a)-[r2:R]->(b)` returns 1 row), so merging plain matches never
changes rows. GOpt's JoinToPattern merges across a projection that keeps rows.

## What Changes (candidate)

- A part whose `WITH` keeps rows (no `DISTINCT`, aggregate, `ORDER BY`, `SKIP`, `LIMIT`, no
  predicate left after `PassThroughFilterRewrite`) and projects only node and relationship
  variables merges into the next part when its last and the next part's first reading clause are
  plain `MATCH` clauses; adjacent plain `MATCH` clauses of a part with optional clauses or unwinds
  merge too. Unique names keep a dropped variable apart from a later one of the same name.
- Decide the layer: in the binder, where merging re-runs label pruning over the merged graph and
  every reference gets the final pattern state (changes the requirement "Merging never crosses a
  part" and a scenario), or as a planner statement rewrite like `ShortWalkUnrolling`, which must
  reconcile node states pruned per part.
- Decide default or opt-in; gate the plan changes of the corpus and the phrasing stress test of
  draft 500 (rows equal, times against the current default on AWS).

## Impact

`binder` or `planner`, `optimizer` if a rule gates it; goldens of plans whose texts carry such
phrasings.
