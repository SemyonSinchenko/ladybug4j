# Proposal

Depends on: nothing beyond the implemented baseline.

Status: draft stub from change 005 (2026-12-14); the maintainer places it in the order table.

## Why

The LDBC-shaped query `ic13-shortest-path` of change 005 fails to plan on every LDBC scale (SF0.1, SF1), while
native v0.22.1 returns its row:

```
MATCH (a:Person {ID: 4398046512376}), (b:Person {ID: 13194139534340})
MATCH p = (a)-[:knows* SHORTEST 1..10]-(b)
RETURN length(p)
```

fails with `PlannerInvariantException: optimizer pass HashJoinSIPOptimizer: FLATTEN_FREE checkpoint, operator #7
SCAN_NODE_TABLE: PRIMARY_KEY_SCAN keeps the primary-key lookup candidate it replaced`. The same failure occurs
when only the far end carries the inline map (`(a)-[:knows* SHORTEST 1..10]-(b:Person {ID: …})`), and the query
plans and runs when both keys are written as `WHERE a.ID = … AND b.ID = …`. So a primary-key scan chosen for an
inline property map on a recursive pattern's endpoint keeps its replaced lookup candidate, which the plan
validator rejects after the SIP pass.

## What Changes

- Find where the inline-map primary-key rewrite leaves the candidate on the operator when the node is a
  recursive extend's endpoint (planner or `HashJoinSIPOptimizer`), fix it, and add a unit test with both
  spellings and a native-checked result.
- Add `ic13-shortest-path` back to the `ldbc-shapes-*` timing plans once it plans.

## Impact

`planner`, `optimizer`; `benchmark/harness/matrix/plans/ldbc-shapes-*.json`.
