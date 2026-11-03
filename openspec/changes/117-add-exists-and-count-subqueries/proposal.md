# Proposal

Depends on: 116-add-optional-match, 36-generalize-hash-table.

## Why

`EXISTS { … }` and `COUNT { … }` subqueries require mark and count joins. Pattern expressions
in `WHERE`, such as `WHERE NOT (a)-[:R]->(b)`, are rejected by the parser today
(`LBJ-parser-unsupported-expressions`, `PATTERN_EXPRESSION`); LSQB q8 and q9 need them (change
104.7).

## What Changes

- Mark join and count join, plus binder and planner support for `EXISTS` and `COUNT`
  subqueries with correlated variables, following native plan shapes.
- Pattern expressions in `WHERE`, negated or not, bound and planned the way native binds
  them at the tag; the design verifies that shape (for example a rewrite into an existential
  subquery) before implementing it.
- **Tests:** correlation, nesting, empty subqueries; negated and plain pattern expressions,
  and LSQB q8 and q9 against their native captures.

## Non-goals

Clauses outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `optimizer/graph-aware`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `optimizer`, `processor`.
