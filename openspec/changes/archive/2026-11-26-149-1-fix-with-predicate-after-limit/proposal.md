# Proposal

Status: draft. Found during change 149 (2026-11-25) and drafted on the maintainer's request on
2026-11-26.

Depends on: the archived baseline only (planner, optimizer, binder).

## Why

A `WITH` whose projection body has `ORDER BY`, `SKIP` or `LIMIT` and is followed by `WHERE` fails at
prepare with an internal error, for every query of that shape:

```cypher
MATCH (a:Account) WITH a LIMIT 10 WHERE a.id > 5 RETURN a.id
MATCH (a:Account) WITH a ORDER BY a.id LIMIT 10 WHERE a.id > 5 RETURN a.id
MATCH (a:Account) WITH a SKIP 3 WHERE a.id > 5 RETURN a.id
```

```
PlannerInvariantException: PLANNER_OUTPUT checkpoint: the WITH predicate GREATER_THAN(_0_a.id,_3_5)
is not applied directly above its part's projection
```

The same query with the `WHERE` moved into a second `WITH` (`WITH a LIMIT 10 WITH a WHERE ...`)
plans and runs, and so does `WITH a WHERE ...`. Implementation found the same failure for a
`DISTINCT` projection body: `WITH DISTINCT b WHERE b.ID > 2` fails, because native's body ends with
its `DISTINCT` there.

**The plan itself is native's, and the validator is too narrow.**
- Native `planProjectionBody` (`ladybug/src/planner/plan/plan_projection.cpp`, at tag `v0.22.1`)
  appends the projection and then, for `SKIP` or `LIMIT`, a `MULTIPLICITY_REDUCER` and a `LIMIT`.
  `planQueryPart` (`plan_single_query.cpp:40-42`) then appends the body's `WHERE` filter on top. So
  the filter's input is the `LIMIT`, and the predicate filters the rows the limit kept.
- Ladybug4j's `Planner` builds the same order (`planProjectionBody`, then `PlanBuilder.filters`).
- `PlanValidator.requirePredicatesAboveProjections` (`planner/.../PlanValidator.java:229-260`)
  accepts the filter's input only as a `PROJECTION`, possibly under `FLATTEN`. So it rejects the
  correct plan.
- The rule comes from main-spec scenario "Projection-body predicate" of `planner/logical-query`
  requirement "Query-part planning over a previous plan": "a filter for it is placed directly above
  that part's projection". The scenario ignores the `ORDER BY`, `SKIP` and `LIMIT` part of the
  projection body.
- Requirement "Multi-part plan validation" already says "above that part's projection body",
  which is the correct wording.

## What Changes

- **Spec correction.** The "Projection-body predicate" scenario places the filter directly above
  that part's projection body: its last operator, which is the `PROJECTION`, or the `LIMIT` (above
  its `MULTIPLICITY_REDUCER`) when the body has `SKIP` or `LIMIT`. A new scenario pins the
  `LIMIT` case and its semantics: the predicate filters the rows the limit kept, so
  `WITH a ORDER BY a.id LIMIT 10 WHERE a.id > 5` returns the ids 6–10 of the first ten, not ten
  ids above 5.
- **Validator.** `requirePredicatesAboveProjections` derives the body's last operator from the
  part's projection body and requires it as the filter's input, below any `FLATTEN`:
  - the `LIMIT` over its `MULTIPLICITY_REDUCER` when the body has `SKIP` or `LIMIT`;
  - then the `DISTINCT` for a `DISTINCT` body without `ORDER BY`;
  - else the `PROJECTION`.

  A filter moved below the `LIMIT` still fails.
- **Optimizer audit.** Every rewrite pass must keep the predicate above the `LIMIT`, because moving
  it below changes the result: `FilterPushDownOptimizer`, `GroupKeyPredicatePushDownOptimizer`,
  `LimitPushDownOptimizer`, and the top-k fusion of `ORDER BY` with `LIMIT`. The validator's
  rewrite checkpoint covers the optimized plan. Its rule for a predicate above a `LIMIT` is pinned
  by a test.
- **Tests (unit, hand-checked values, in-memory sources):**
  - `LIMIT` with `WHERE`;
  - `ORDER BY` with `LIMIT` and `WHERE`;
  - `SKIP` with `WHERE`;
  - `DISTINCT` with `LIMIT` and `WHERE`;
  - an aggregating `WITH` with `LIMIT` and `WHERE`;
  - the same predicate in a following `WITH`, which gives equal results.

  Each runs with and without optimization, in every code-generation mode, and with 1 and 4
  workers. A negative validator test uses a hand-built plan whose predicate sits below the `LIMIT`.
  The change 149 query `WITH a, t LIMIT n WHERE t.ts >= ...` joins
  `TemporalAdjacencyPlanTest`'s not-planned cases next to its two-`WITH` form.

## Non-goals

- Pushing such a predicate below the `LIMIT`. It is not a valid rewrite.
- Planning a temporal adjacency through a `LIMIT`.
- New syntax.

## Capabilities

### Modified Capabilities
- `planner/logical-query`: requirement "Query-part planning over a previous plan", scenario
  "Projection-body predicate", plus a new scenario for `SKIP` and `LIMIT`.

## Impact

`planner` (`PlanValidator`) and tests in `planner`, `optimizer` and `main`. No change to plans
that validate today; no storage, processor or codegen change.
