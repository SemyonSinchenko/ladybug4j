# Proposal: Seed primary-key chains from carried values

Status: draft stub from change 417 (2026-12-28); scope to be designed.

## Why

Change 417 turns an equality between a carried value and a property into a value hash join when
the two sides meet at a cross product. Two SNB Interactive shapes stay slow because the equality
sits inside a match that joins the outer plan on a node ID, so it is pulled up as a filter:

- **ic6** (~350 ms at SF0.1 on the laptop; native 21.4 ms on AWS): `t:Tag {id: knownTagId}` is
  filtered after 243K post-tag rows. Native `tryPlanScalarSeededChain` (`plan_subquery.cpp`
  line 1261) decorrelates the leg: distinct key values feed a primary-key lookup of `t`, extends
  walk the leg from it, and the chain hash-joins back on the correlated node IDs plus the key.
- **ic12** (~310 ms; native 39.2 ms): `tag.id IN tags`, `tags` collected earlier, filters 73K
  rows after a one-row cross product on one worker. Native `tryPlanPropertySeededChain` (line 884)
  unwinds the list into primary-key lookups and expands backwards.

Native also tries `tryPlanQueryPrimaryKeyLookup` (line 169) first in `planRegularMatch`. None of
the three is ported (the planner's `planRegularMatch` port starts at native's predicate split).

## What Changes

- Port the three seeded paths of native `planRegularMatch`, with their native conditions, or
  justify a narrower generic form (a correlated carried key reaching the leg's expressions scan).
- Until then, consider putting the one-row side of a cross product on the build side, so the large
  side streams in parallel (a beyond-native orientation; measure it).
- Measure ic6, ic12 and every corpus query whose plan changes.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `optimizer/cost-model`

## Impact

`planner` (`Planner.planRegularMatch`, primary-key lookups).
