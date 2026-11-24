# Proposal

Depends on: 144-add-interval-type (`TIMESTAMP - TIMESTAMP`, `TIMESTAMP ± INTERVAL`);
145-add-temporal-functions; 135-2-add-extend-step-kernels (owned extend predicates). Added by the
maintainer on 2026-11-18 from change 135.2's question D4.1.

## Why

The anti-money-laundering predicates that matter relate an edge to its bound node or to another
edge: `t.ts - a.createdAt < INTERVAL('7 days')` (temporal a05), the pair windows of b01 and b02
(`t2.ts - t1.ts < INTERVAL('6 hours')`). Change 135.2 made error-free predicates over an extend's
own relationship properties part of the extend, evaluated once per decoded window; predicates that
read a bound-side value stay in a filter above, evaluated per served bound node. They also need
the timestamp and interval arithmetic that change 144 adds, so they cannot run before it.

## What Changes

- **Bound-side values in owned predicates:** a conjunct that reads the extend's relationship
  properties and values that are flat per served parent (properties of the bound node, or of an
  earlier relationship or node flattened on the bound side) becomes an owned predicate; inside the
  window each run of a parent's rows reads that parent's value (no copy per row, no flatten).
- **Eligibility:** the guard rule of the main spec (change 135.16): a conjunct that may raise is
  owned only behind owned guards; a conjunct is never split.
- **Tests:** differential tests against the unfused plan with hubs, empty lists, nulls on both
  sides and both directions, interpreted and generated; allocation budgets.
- **Measurement:** temporal medium a05 against native in one AWS session, with b01 and b02 and the
  controls as no-change controls; kept only with a measured win.

## Non-goals

Predicates over the neighbour node's properties (they need the neighbour's scan); fusion across a
hash join. Pair predicates between two sibling extends of one bound node (b01 and b02 as planned
today), and the planner choices they open, are change 159 (maintainer, 2026-11-24).

Generated kernels are no longer a non-goal: change 135.16 measured the binding cost that change 135.2
D5 blamed at most 1.7 % of the extend and kept the generated extend predicate kernel, and the
maintainer decided in change 135.25 (design D2) that relation predicates may use that generated path.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`: "Extend owns its predicates behind their guards" (bound-side values), "Extend predicates that may raise stay behind their guards" (its scenario of a guard the extend cannot take), "Generated evaluation of owned extend predicates" (bound-side inputs).

## Impact

`processor`, `storage`, `codegen`.
