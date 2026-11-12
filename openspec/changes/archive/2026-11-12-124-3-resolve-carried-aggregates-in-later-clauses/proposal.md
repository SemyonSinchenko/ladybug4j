# Proposal

Depends on: 124-1-run-night-performance-checkpoint (found the defect); the fix needs only change
115 (`WITH`) and the archived binder.

## Why

The change 124.1 coverage pass ran `a06_risk_score_case` and `a06_risk_score_case_ctl` from the
temporal workload. Both fail with a plain error, where native `v0.22.1` returns rows:

```
BinderException: Cannot evaluate expression with type AGGREGATE_FUNCTION.
  at binder.QueryBinder.requireNoAggregateToEvaluate(QueryBinder.java:238)
```

`QueryBinder.requireNoAggregateToEvaluate` (`binder/.../QueryBinder.java:226-252`) rejects any
aggregate it finds in three places:
- a match predicate;
- an order key of a projection that has no aggregates of its own;
- a `WITH … WHERE`, except where the aggregate belongs to that same part.

A later clause that refers to an alias such as `score` resolves to the original `sum(...)`
expression, so the check fires even though an earlier `WITH` already computed that aggregate as a
column.

Native raises this error only while mapping expressions, and only when the expression is not in
the input schema:
- `ExpressionMapper::getEvaluator` (`src/processor/map/expression_mapper.cpp:58-59, 103`) reads an
  expression whose unique name is in scope as a column reference;
- the native binder skips aggregates that are already in scope
  (`src/binder/bind/bind_projection_clause.cpp:109-124`).

Ladybug4j's `ExpressionMapper.map` (`processor/.../ExpressionMapper.java:69-72`) already resolves
by unique name, so only the binder check blocks these queries.

The defect is not limited to the workload. Native runs every one of these shapes, and Ladybug4j
rejects them (each checked on temporal `tiny`):
- `WITH a.id AS k, count(*) AS c RETURN k, c ORDER BY c`;
- `… RETURN k ORDER BY c`;
- `… RETURN k, c + 1 AS d ORDER BY d`;
- `… WITH k, c ORDER BY c LIMIT 3 RETURN k, c`;
- `… WITH k, c + 1 AS d RETURN k, d ORDER BY d`;
- `… WITH k, c WHERE c > 0 RETURN …`;
- a later `MATCH … WHERE c > 0`.

A scratch patch made `a06_risk_score_case_ctl` return native's rows on temporal `tiny`, and
`:binder:test` stayed green.

## What Changes

- **The check uses native's scope test.** `requireNoAggregateToEvaluate` receives the unique names
  of the columns carried into the current part (the previous part's projection expressions), and
  `firstAggregate` stops at any expression whose unique name is in that set. A carried aggregate,
  and an expression built on one such as `c + 1 AS d`, then resolves to its column in a later
  `ORDER BY`, `WITH … WHERE`, or match predicate.
- **Aggregates that are not carried still fail** with native's message, for example
  `RETURN a.id ORDER BY count(*)`.
- **Tests:** binder tests for each shape, a negative test, and one end-to-end unit test over an
  in-memory source with hand-checked values.

## Non-goals

- Cross products. A later `MATCH` on a carried aggregate may still stop at the existing
  `LBJ-processor-cross-product` diagnostic (change 146).
- Any change to aggregation execution.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `binder/query-binding`: "Aggregation and DISTINCT in WITH" gains scenarios for a carried
  aggregate used in a later clause. "Aggregate outside projection" states that a carried aggregate
  column is not an aggregate in a later match predicate, while an aggregate written again there
  still fails as natively.

## Impact

- `binder/.../QueryBinder.java` and tests in `main/src/test/.../main/binder/`.
- No `support-matrix.json` entry changes status. The temporal `a06` queries run, and the next
  measurement session checks this.
