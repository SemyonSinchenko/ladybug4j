# Design

## Context

See proposal.md, "Why", for the defect and the native code that decides it. Two facts shape the
fix:

- Native decides whether an aggregate is an error by scope, not by syntax. `ExpressionMapper`
  reads any expression whose unique name is in the input schema as a column reference. It raises
  "Cannot evaluate expression with type AGGREGATE_FUNCTION." only for an aggregate it would have
  to evaluate.
- Ladybug4j raises that native execute-phase error at bind time, in
  `QueryBinder.requireNoAggregateToEvaluate`. Before this change the check only knew the current
  part's own aggregates (for the `WITH … WHERE`). Its scope was therefore smaller than the scope
  native's mapper sees.

`ExpressionMapper.map` in Ladybug4j already resolves by unique name, so planning and execution
need no change.

## Goals / Non-Goals

**Goals:**
- Make the bind-time check use the scope native's mapper sees, so it accepts and rejects the same
  queries.

**Non-Goals:**
- Moving the error to mapping time to mirror native's phase. The binder corpus pins the message
  and span, not the phase, and every other check in `requireNoAggregateToEvaluate` stays at bind
  time.

## Decisions

### D1. The carried set is the previous part's rewritten projection

For part `i > 0`, the carried set holds the unique names of `rewritten.get(i - 1)
.projectionExpressions()`, which are the columns that `WithProjectionRewriter` actually carries
into part `i`. Part 0 has an empty set. The set is passed to every check of the part: match
predicates, order keys, and (joined with the part's own aggregates) the `WITH` predicate.

- Previous part only, not every earlier part: after a `WITH`, native's scope is exactly that
  `WITH`'s projection. A name projected earlier and dropped since fails sooner, with "Variable …
  is not in scope.". A name re-projected under a new alias is the same expression with the same
  unique name.
- Rewritten bodies rather than the bound ones: the rewriter replaces a node by its internal ID and
  read properties and drops constants. Neither replacement contains an aggregate, so the result
  is the same, but the rewritten body is what the next part's plan reads.

Alternative: resolve aliases in the binder to a column-reference expression. Rejected, because
the bound tree deliberately keeps the original expression (native shares the object), and the
planner and mapper already rely on unique-name resolution.

### D2. Stop at any carried expression, not only at aggregates

`firstAggregate` returns null as soon as an expression's unique name is in the set, whatever its
kind. A carried `c + 1 AS d` is then a column even though its subtree holds `COUNT_STAR()`. This
matches native's mapper, which checks the schema before it looks at the expression type.

Alternative: match only `AggregateFunctionExpression` nodes against the set, as before. Rejected,
because `ORDER BY d` would still find the aggregate inside `d` and fail where native returns rows.

### D3. An aggregate written again still fails

The binder gives an aggregate written in a later clause a fresh unique name (the existing
"Fresh aggregate in a later projection" behaviour). `WHERE COUNT(*) > 1` after `WITH a, COUNT(*)
AS c` is therefore not in the carried set and fails. Native v0.22.1 does the same. This was
checked on 2026-11-12 on a copy of temporal `tiny` with the released CLI (see Verification), and
the "Aggregate outside projection" requirement now states it.

### D4. Update "Aggregate outside projection" in this change

Its text ("An aggregate in a `WHERE` predicate … MUST fail") read literally covers a bound
predicate that contains a carried aggregate. A MODIFIED delta keeps the rule, scopes it to
aggregates that are not carried, and adds a scenario for each side.

## Risks / Trade-offs

- **[A future binder path gives a fresh aggregate the same unique name as a carried one]** → the
  check would then accept an aggregate that native evaluates and rejects. The negative binder test
  with a re-written `COUNT(*)` in a later match predicate guards this.
- **[The check and the mapper drift apart]** → both now resolve by unique name against the
  incoming columns. The end-to-end test runs a carried aggregate through `WITH … WHERE` and
  `ORDER BY` in every execution mode.

## Verification

- Binder tests in `WithBindingTest` cover each shape. The positive shapes failed on the code
  before the fix.
- `WithQueriesTest.carriedAggregateInALaterWhereAndOrderBy` returns hand-checked ordered rows in
  interpreted, eager and adaptive modes with 1 and 3 workers.
- On 2026-11-12, `a06_risk_score_case` (691 rows) and `a06_risk_score_case_ctl` (3,290 rows) ran
  on temporal `small` on the maintainer's laptop. They ran once each in interpreted, eager and
  tiered mode with 1 and 4 threads. All 12 runs matched the committed native captures in row
  count, column types (`INT64`, `INT128`), ordered checksum and unordered checksum. This was a
  correctness check, not a measurement.
- On 2026-11-12, native v0.22.1 (released `lbug_cli`) and Ladybug4j agreed on six edge queries
  over a copy of temporal `tiny`:
  - These ran in both: a carried `c` in a later match predicate, `c + 1 AS d` carried into an
    aggregate, and `ORDER BY c` in a later part.
  - Both failed with the native message: a re-written `COUNT(*)` in a later match predicate, in
    a later `WITH … WHERE`, and in a later `ORDER BY`.
