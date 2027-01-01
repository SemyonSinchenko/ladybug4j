# Proposal: Stress the planner with equivalent phrasings of the corpus queries

Status: draft, maintainer request of 2026-12-31 ("I want to be sure that just adding `where 1 > 0`
to a query won't reduce performance like 200x"). Not implemented; unplaced. Related: draft 473
(a synthetic robustness workload over one generated graph); this change works on the queries we
already gate on, so that tuning for the corpus cannot hide a dependence on its exact wording.

## Why

Every gate and benchmark runs one fixed text per query. Planner work since change 133 has been
measured against those texts only, so a rule can win by matching how a query happens to be
written. A user who writes the same query a little differently (the operands of an equality
swapped, the comma-separated patterns in another order, a filter after `WITH *`) should get the
same plan, or at worst a plan of about the same cost. Nothing checks this today.

A scratch probe (2026-12-31; local laptop, one process per dataset, interpreted, default rules,
each variant run right after its original; SF0.1 LDBC: 7 runs, median of the last 5; LSQB SF1:
3 runs; LDBC shapes: plans only, their literals are SF1 ids) applied twelve textual rewrites that
cannot change the result to the 30 LDBC regression queries, 21 LDBC shapes and 9 LSQB queries:

| Rewrite | Applied | Plan changed | Worst ratio to the original |
|---|---|---|---|
| `WHERE c` → `WHERE 1 > 0 AND c`, `WHERE true AND c`, `WHERE (c) AND 1 = 1` | 132 | 0 | noise |
| `x.p = lit` → `x.p IN [lit]` | 26 | 0 | noise |
| `WHERE x.p = lit` → `(x:L {p: lit})` | 22 | 0 | noise |
| naming unused relationships (`-[:r]->` → `-[r1:r]->`) | 58 | 0 | noise |
| conjuncts of a `WHERE` in reverse order | 28 | 0 | noise |
| a single chain written from its other end | 39 | 3 (shapes bi06, ic01, ic12) | not timed (shapes) |
| `x.p = lit` → `lit = x.p` (first equality) | 26 | 7 | small (q07 swaps its join sides: it starts from the person seek, not the tag seek, presumably because the literal-first equality gets another estimate; not yet confirmed) |
| comma-separated patterns of a `MATCH` in reverse order | 18 | 10 | **LSQB q2 22.9x (0.63 s → 14.4 s)**: the intersection plan is lost; LDBC q22 4.2x |
| `WITH *` before the final `RETURN` | 60 | 56 (1 binder error, LSQB q1 has no variables) | noise; every property in scope is carried as payload |
| `MATCH … WHERE c` → `MATCH … WITH * WHERE c` | 44 | 42 | **LSQB q9 110x (39 ms → 4.3 s)**; at SF0.1 LDBC q27 115x, q10 90x, q26 80x |

Rows were equal everywhere. Ratios below one are the original's warm-up (it always ran first)
and mean nothing. The scratch is not evidence beyond this: one laptop, one process, single
runs for LSQB; the change itself has to measure properly.

## What Changes

1. **A mutation catalog** (`benchmark/harness/workload/phrasings/`): named rewrites, each with
   its equivalence argument and its preconditions, applied to the parsed query (ANTLR tree, not
   regular expressions) so that it is exact; plus hand-written variant files for rewrites that a
   tool cannot apply safely. The first set is in `design.md`: the twelve above, the rewrites the
   twin benchmark project's ports actually needed (node equality against id equality,
   `collect(n)` against `collect(n.id)`, chained comparisons split, `head(collect(...))` against
   an arg-max, `EXISTS {}` against a pattern predicate, one `MATCH` split into two over the same
   variables, `$param` against a literal), and a few common-knowledge ones (`count(*)` against
   `count(x)` of a non-null `x`, `SKIP 0`, `RETURN DISTINCT` against `WITH DISTINCT … RETURN`,
   `*1..1` against one hop).
2. **A plan-stability test in `check`**: every corpus query (LDBC regression, LDBC shapes, LSQB,
   temporal, the twin project's ladybug ports where our engine runs them) times every
   applicable rewrite is optimized over the committed benchmark-small fixture statistics and
   SF1-shaped fixed statistics, and its plan fingerprint (join encoding, operator kinds, index
   and SIP choices) must equal the original's. Known differences are listed in a committed
   allowlist, each entry naming the draft change that fixes it; an entry whose plans have become
   equal fails the test, so the list only shrinks.
3. **A phrasing workload for the matrix kit**: each original with its variants as one group;
   the report gives each variant's ratio to its original with a noise twin, and the gate fails
   a variant above 2x (and 1 ms) of its original at 1 and 8 workers. Maintainer-run on AWS.
4. **Fix drafts filed from the first findings**: `496-perf-execution-planner-binder-filters-after-pass-through-with`,
   `497-perf-execution-planner-normalize-comparison-operand-order`, `498-perf-execution-planner-pattern-order-independent-join-orders`,
   `499-perf-execution-planner-optimizer-prune-columns-through-with-star`. The allowlist starts with their entries.

## Scope

`benchmark` (catalog, generator, workload, report), a `main` plan-stability test with its
allowlist, the `benchmark/workloads` spec and a testing requirement in `openspec/specs`. No
engine change: the fixes are their own changes.

## Not in scope

Rewrites whose equivalence depends on data (an `OPTIONAL MATCH` that always matches) or on
schema facts a user cannot see; rewrites that change relationship uniqueness (splitting one
`MATCH` into two is only listed where the relationship types differ); result order without
`ORDER BY`, which is only a multiset (change 411-3).
