# Proposal: Stress the planner with equivalent phrasings and synthetic shapes

Status: draft, maintainer request of 2026-12-31 ("I want to be sure that just adding `where 1 > 0`
to a query won't reduce performance like 200x"). Not implemented; unplaced. Consolidated on
2027-01-01 from 500 and draft 473 (a planner robustness shape workload, from the review of lance-csr
issues and pull requests #324-#358; upstream lance-csr #329, #330, whose `shapes.py` groups found
four planner gaps in one run, #332): both check that the planner does not depend on how a query is
written, 500 on the corpus queries, 473 on one generated graph with ideal ratios. The fix drafts
the first probe filed were delivered: changes 496 (filters after a pass-through `WITH`), 497
(comparison operand order), 498 (pattern order), 499 and 504 (pruning through `WITH *`), 503
(intersection build order); the remaining pattern-order ties are draft 508.

## Why

Every gate and benchmark runs one fixed text per query. Planner work since change 133 has been
measured against those texts only, so a rule can win by matching how a query happens to be
written. A user who writes the same query a little differently (the operands of an equality
swapped, the comma-separated patterns in another order, a filter after `WITH *`) should get the
same plan, or at worst a plan of about the same cost. And our workloads compare against native or
against a base tree; neither shows a plan that depends on wording, or that does not get faster when
a predicate gets more selective, as long as the comparison engine has the same weakness.

A scratch probe (2026-12-31; local laptop, one process per dataset, interpreted, default rules,
each variant run right after its original; SF0.1 LDBC: 7 runs, median of the last 5; LSQB SF1:
3 runs; LDBC shapes: plans only, their literals are SF1 ids) applied twelve textual rewrites that
cannot change the result to the 30 LDBC regression queries, 21 LDBC shapes and 9 LSQB queries.
Results before the fixes:

| Rewrite | Applied | Plan changed | Worst ratio to the original | Since |
|---|---|---|---|---|
| `WHERE c` → `WHERE 1 > 0 AND c`, `WHERE true AND c`, `WHERE (c) AND 1 = 1` | 132 | 0 | noise | |
| `x.p = lit` → `x.p IN [lit]` | 26 | 0 | noise | |
| `WHERE x.p = lit` → `(x:L {p: lit})` | 22 | 0 | noise | |
| naming unused relationships | 58 | 0 | noise | |
| conjuncts of a `WHERE` in reverse order | 28 | 0 | noise | |
| a single chain written from its other end | 39 | 3 (shapes bi06, ic01, ic12) | not timed | 498: 30 of 33 LDBC SF0.1 reversals plan alike; rest in 508 |
| `x.p = lit` → `lit = x.p` | 26 | 7 | small (q07 swapped join sides) | 497: 0 of 26 |
| comma-separated patterns in reverse order | 18 | 10 | **LSQB q2 22.9x**; LDBC q22 4.2x | 498/503: LSQB all alike, LDBC 14 of 16; ties in 508 |
| `WITH *` before the final `RETURN` | 60 | 56 | noise; every property carried | 499/504: only the `WITH` projection differs |
| `MATCH … WHERE c` → `MATCH … WITH * WHERE c` | 44 | 42 | **LSQB q9 110x**; SF0.1 LDBC q27 115x, q10 90x, q26 80x | 496: same join order |

Rows were equal everywhere. The "Since" column is each fix change's own laptop probe (history rows
496-499, 503, 504), not a gate. Each fix added a single-rewrite plan test over the benchmark
queries (`OperandOrderPlanningTest`, `PassThroughFilterPlanningTest`, `PatternOrderPlanningTest`
with its shrinking `ORDER_SENSITIVE` list, `WithStarPlanningTest`); there is no general catalog,
fingerprint, allowlist or workload yet.

## What Changes

1. **A mutation catalog** (`benchmark/harness/workload/phrasings/`): named rewrites, each with its
   equivalence argument and its preconditions, applied to the parsed query (ANTLR tree, not regular
   expressions) so that it is exact; plus hand-written variant files for rewrites that a tool cannot
   apply safely. The first set is in `design.md`.
2. **A plan-stability test in `check`**: every corpus query times every applicable rewrite is
   optimized over the committed benchmark-small fixture statistics and SF1-shaped fixed statistics,
   and its plan fingerprint must equal the original's. Known differences are listed in a committed
   allowlist, each entry naming the draft change that fixes it (508 first); an entry whose plans
   have become equal fails the test, so the list only shrinks. The four single-rewrite tests above
   fold into it where the catalog covers their rewrite.
3. **A phrasing workload for the matrix kit**: each original with its variants as one group; the
   report gives each variant's ratio to its original with a noise twin, and the gate fails a variant
   above 2x (and 1 ms) of its original at 1 and 8 workers. Maintainer-run on AWS.
4. **A synthetic shape workload** (from 473): a pinned-seed generated graph with a cheap and a hub
   relationship type and node and relationship properties for selectivity sweeps, whose report is a
   set of ratios with an ideal value (design D6). Answers checked across phrasings; the ratios
   recorded in measurements and gated as a regression check by the matrix kit.
5. A draft change for every new difference the first runs find.

## Scope

`benchmark` (catalog, generator, workloads, report), a `main` plan-stability test with its
allowlist, the `benchmark/workloads` spec and a testing requirement in `openspec/specs`. No engine
change: the fixes are their own changes. If change 317 (benchmark as a separate project) lands
first, the workloads and report move with it and only the plan-stability test stays here.

## Not in scope

Rewrites whose equivalence depends on data (an `OPTIONAL MATCH` that always matches) or on schema
facts a user cannot see; rewrites that change relationship uniqueness (splitting one `MATCH` into
two is only listed where the relationship types differ); result order without `ORDER BY`, which is
only a multiset (change 411-3).
