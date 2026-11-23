# Proposal

Depends on: 145-add-temporal-functions (`TIMESTAMP - TIMESTAMP`, `TIMESTAMP ± INTERVAL`);
144-add-interval-type; 135-2-add-extend-step-kernels (owned extend predicates). Added by the
maintainer on 2026-11-18 from change 135.2's question D4.1.

## Why

The anti-money-laundering predicates that matter relate an edge to its bound node or to another
edge: `t.ts - a.createdAt < INTERVAL('7 days')` (temporal a05), the pair windows of b01 and b02
(`t2.ts - t1.ts < INTERVAL('6 hours')`). Change 135.2 made error-free predicates over an extend's
own relationship properties part of the extend, evaluated once per decoded window; predicates that
read a bound-side value stay in a filter above, evaluated per served bound node. They also need
the timestamp and interval arithmetic that change 145 adds, so they cannot run before it.

## What Changes

- **Bound-side broadcast values in owned predicates:** a conjunct that reads the extend's
  relationship properties and properties of the bound node (flat per served parent) becomes an
  owned predicate; inside the window each row reads its parent's value through the served-parent
  descriptor (no copy per row, no flatten).
- **Eligibility:** error-free conjuncts only, as change 135.2; the temporal arithmetic of change
  145 must declare its error behavior, and conjuncts that may raise stay in the filter above.
- **Tests:** differential tests against the unfused plan with hubs, empty lists, nulls on both
  sides and both directions; allocation budgets.
- **Measurement:** temporal medium a05, b01 and b02 against native in one AWS session, with the
  change 135.2 controls; kept only with a measured win.

## Non-goals

Predicates over the neighbour node's properties (they need the neighbour's scan); fusion across a
hash join.

Generated kernels are no longer a non-goal: change 135.16 measured the binding cost that change 135.2
D5 blamed at most 1.7 % of the extend and kept the generated extend predicate kernel, and the
maintainer decided in change 135.25 (design D2) that relation predicates may use that generated path.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`: "Extend owns its error-free predicates" (bound-side values).

## Impact

`processor`, `storage`.
