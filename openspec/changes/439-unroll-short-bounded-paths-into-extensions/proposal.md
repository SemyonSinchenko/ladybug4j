# Proposal: Unroll short bounded paths into extensions

Status: draft stub, from the review of the published benchmark run `aws-all8-main` (2026-12-29).
Not implemented; unplaced.

## Why

The `custom/temporal` control queries are short bounded variable-length paths whose path is never
read:

    MATCH p = (a:Account)-[:Transfer*2..2 (r, _ | WHERE r.amount >= 15000.00)]->(b:Account)
    RETURN count(DISTINCT a) AS accounts          -- c01_ctl; c02_ctl returns count(*)

c04/c05_ctl use `*2..3`, c07/c08_ctl `*2..4`. Published (AWS m7a.4xlarge, ladybug4j 86912b8,
interpreted, temporal-sf10, 10 M transfers): c01_ctl 6,067 ms, c02_ctl 6,014 ms, c04/c05_ctl
12.6-12.7 s, c07/c08_ctl 23.8 s; duckpgq 27-147 ms (160-226x faster); native 35-79 s.

They run as one `RECURSIVE_EXTEND` that searches from every account (1,000,000 source runs, almost
all levels inline on one worker; see draft 440) and then materializes every walk. Written by hand as
plain extensions, the same query is planned from the middle node with two `SCAN_REL_TABLE`s and the
predicate pushed into both:

| laptop, temporal-medium (10 M transfers), 12 workers, warm, one profiled run | recursive | unrolled |
|---|---|---|
| c01_ctl `count(DISTINCT a)` | 4,714 ms wall (1,306 ms CPU) | 130 ms wall |
| c02_ctl `count(*)` | 5,101 ms wall | 94 ms wall |

Both forms aggregate the same 6,524,862 rows.

## What Changes

An optimizer rule (opt-in first, default after its gate) rewrites a recursive extension into
plain extensions when all of these hold:

- walk semantics (the default; not `TRAIL`, `ACYCLIC`, shortest or weighted forms);
- a small upper bound (at most 4, set by measurement) and a lower bound of at least 1;
- nothing reads the path, its relationships or nodes as lists (`p`, `rels(p)`, `nodes(p)`,
  `length(p)`), and the per-step predicates read only the step's relationship and node, so each
  step's predicate becomes the pushed predicate of one extension (intermediate nodes become fresh
  anonymous node variables with the step's node predicate);
- the relationship pattern and direction are the same at every step.

`lower == upper` becomes one chain of `upper` extensions; a range `lower..upper` becomes a
`UNION ALL` of the chains, one per length, under the same projection, so `count(*)` counts each walk
once per length as today and `count(DISTINCT a)` deduplicates across lengths in the aggregate above.
Join order then plans each chain as any pattern (middle start, masks, count-chain operators where
they apply).

## Open questions

- Native emits walks of a recursive extension in an order; an unordered aggregate above never sees
  it, but a `RETURN` without aggregation would change row order (allowed by the unordered-results
  requirement of 411-3).
- Whether a range is better as a union of chains or as one chain with an optional tail.
- The upper limit: chains of 4 extensions multiply rows; the cost model decides between the forms,
  or the rule applies only below a bound.

## Tests

Unit: rewritten and recursive forms give the same multiset for `*k..k` and `*j..k` with predicates
on relationships and nodes, nulls in the predicate column, self loops and parallel edges, empty
inputs, 1 and 4 workers; no rewrite when the path or its lists are read, for `TRAIL`/`ACYCLIC`,
shortest paths, or bounds above the limit. Plan tests for the chain and the union.

## Gate

AWS temporal-sf1 and sf10, all `custom/temporal` queries (the time-respecting twins must not
change), LDBC/LSQB unchanged (no recursive extension there qualifies, which the plan digests show).

## Capabilities

optimizer rules (new rule), planner (union of chains); decided in the design.
