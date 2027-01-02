# Proposal: Seed key lookups from carried values and join on expression equalities

Status: draft stub from change 417 (2026-12-28); scope to be designed. Consolidated on 2027-01-01
from 423 and items 3 and 4 of draft 456 (the upstream-issue audit of 2026-12-30; toy repros run on
a database built by native v0.22.1 and read by Ladybug4j), which the small-fix batch left out of
456.

## Why

Change 417 turns an equality between a carried value and a property into a value hash join when
the two sides meet at a cross product (`FilterPushDownOptimizer`, one build factorization group per
join). Key equalities elsewhere still become filters over large inputs or cross products:

- **ic6** (~350 ms at SF0.1 on the laptop on 2026-12-28; native 21.4 ms on AWS): `t:Tag {id:
  knownTagId}` is filtered after 243K post-tag rows, because the equality sits inside a match that
  joins the outer plan on a node ID, so it is pulled up as a filter. Native
  `tryPlanScalarSeededChain` (`plan_subquery.cpp` line 1261) decorrelates the leg: distinct key
  values feed a primary-key lookup of `t`, extends walk the leg from it, and the chain hash-joins
  back on the correlated node IDs plus the key. Not re-measured since changes 493 (moments) and 498
  (label infos); draft 407's audit measured ic6 with `friend:Person` written at 0.261 of the
  unlabelled time, a separate cause.
- **ic12** (~310 ms on 2026-12-28; native 39.2 ms): `tag.id IN tags`, `tags` collected earlier,
  filtered 73K rows after a one-row cross product on one worker. Native
  `tryPlanPropertySeededChain` (line 884) unwinds the list into primary-key lookups and expands
  backwards. Change 429's adaptive plans now run the `collect` prefix first and re-plan the rest
  with `tags` as a parameter (ic12 205 to 67 ms, laptop SF0.1); the IN-over-parameter key lookup
  that would complete it is item 1 of draft 456. Re-measure ic12 after 456 before porting this path.
- **Per-row key lookups from earlier rows** (upstream #1349, #822): `UNWIND $rows AS r MATCH (a:N
  {id: r.src}), (b:N {id: r.dst})` plans two full node scans in a `CROSS_PRODUCT`, then filters
  (quadratic memory).
- **Expression equi-joins** (upstream #1625): `MATCH (a:N), (b:N) WHERE b.id = a.id + 1` plans
  `CROSS_PRODUCT` + `FILTER`. Change 417 joins only when each operand is a property or an
  already-computed carried value, because an uncomputed expression may raise and would change error
  order (decision of 417).

Native also tries `tryPlanQueryPrimaryKeyLookup` (line 169) first in `planRegularMatch`. None of
the three native seeded paths is ported (the planner's `planRegularMatch` port starts at native's
predicate split; `QueryPrimaryKeyLookup` exists only as a join-order lookup join,
`JoinOrderEnumerator.lookupJoin`).

## What Changes

- Port the three seeded paths of native `planRegularMatch`, with their native conditions, or
  justify a narrower generic form (a correlated carried key reaching the leg's expressions scan).
- A key equality between a node and a value of an earlier row plans as a per-row key lookup or a
  hash join, never a cross product of full scans (#1349).
- Equalities between expressions over disjoint sides become hash joins with computed keys (#1625),
  only where the key expressions cannot raise or are evaluated in the error order of the filter.
- Until then, consider putting the one-row side of a cross product on the build side, so the large
  side streams in parallel (a beyond-native orientation; measure it).
- Measure ic6, ic12 and every corpus query whose plan changes; plan tests for the toy shapes.

## Evidence from the benchmark run of 2027-01-02 (ladybug4j 53a9826)

SNB SF1 (`aws-all10-main`, warm): ic6 takes 1,040 ms against duckpgq's 11.5 (90x); ic12 is 7.2x
the best engine and fails over Bolt (draft 543). In ic6 one pipeline is a single-worker
`CROSS_PRODUCT` from a one-row source expanding to 8K rows (draft 545 owns that part).

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `optimizer/rules`, `optimizer/cost-model`

## Impact

`planner` (`Planner.planRegularMatch`, primary-key lookups, join-condition extraction),
`optimizer` (`FilterPushDownOptimizer`).
