# Proposal

Draft stub from change 061 (2026-12-21); the maintainer places it in the order table.

Depends on: 061-prune-chunks-on-floating-and-int128-statistics (zone maps over every statistics domain).

## Why

061 pushes a zone-map hint only for a comparison of a property with a constant of the property's own type. The
binder often casts the property instead of the literal, and those comparisons get no hint:

- `n.risk < 5` over an `INT32` property binds as `CAST(n.risk, INT64) < 5` (integer widening to the literal's
  type);
- `n.balance > 100` over a `DECIMAL(18, 2)` property binds as `CAST(n.balance, DECIMAL(21, 2)) > 100` (precision
  widening at the same scale).

Both casts preserve order and never fail, so the comparison is equivalent to one of the uncast property with the
literal cast to the property's type, whenever that cast is exact. When it is not exact (`risk < 5000000000`, or a
decimal literal with more fraction digits than the column's scale), the comparison is still decidable from the
bounds: it is always true or always false for the whole type, or it becomes a comparison with the rounded literal
and an adjusted operator.

`ZoneMapHintMappingTest` pins today's outcome: no hint for `n.balance > 100` and `n.risk < 5`.

## What Changes

- Recognise in `PredicateForms` and `PhysicalMapper.columnPredicate` a property under an order-preserving widening
  cast (integer to a wider integer of the same signedness or to a signed type that holds it; decimal to a decimal of
  the same scale and a higher precision), and push the comparison over the uncast property with the constant cast
  back to its type, adjusting the operator when the cast back rounds, and pushing nothing when it does not fit.
- First a workload where it can prune: a load-order `INT32` or `DECIMAL(18, 2)` column compared with an integer
  literal in the scenario set (the 061 columns `seq` and `level` are compared with literals of their own type).
- Gate: the new probes' win, LDBC and LSQB plan identity, a head-vs-head noise cell.

## Impact

`planner` `PredicateForms`; `processor` `PhysicalMapper`; spec `optimizer/rules` "Zone-map predicate hints".
