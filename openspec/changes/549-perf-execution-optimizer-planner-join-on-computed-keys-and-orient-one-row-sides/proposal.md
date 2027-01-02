# Proposal: Join on computed keys and orient one-row sides

Status: draft stub from change 423 (2027-01-02), items 3 and 4 of its proposal that it left out.

## Why

- **Expression equi-joins** (upstream #1625): `MATCH (a:N), (b:N) WHERE b.id = a.id + 1` plans
  `CROSS_PRODUCT` + `FILTER`. Change 417 turns an equality into a value hash join only when each
  operand is a property or an already-computed carried value, because an uncomputed expression may
  raise (overflow, a failing cast) and a join would evaluate it for rows the filter never sees,
  changing the error or its order (decision of 417). Change 423's seeded lookups cover an equality
  between a primary key and a value of the plan before, not this shape.
- **One-row cross-product orientation**: a cross product whose one side has one row (an aggregate
  without keys, a looked-up node) builds the large side and streams the one row, so the large side
  is materialized on one worker. Putting the one-row side on the build side lets the large side
  stream in parallel; native does not, so this is a beyond-native orientation to measure.

## What Changes

- Hash-join an equality between expressions over disjoint sides when each key expression cannot
  raise (a closed list of infallible kernels over the operand types) or is evaluated in the error
  order of the filter; keep `CROSS_PRODUCT` + `FILTER` otherwise.
- Measure the one-row build orientation on the corpus queries with such a cross product (ic12's
  one-row prefix among them) before deciding a default.

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `optimizer/cost-model`

## Impact

`optimizer` (`FilterPushDownOptimizer`, cross-product orientation), `planner`.
