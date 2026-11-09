# Proposal

Depends on: 116-add-optional-match, 36-generalize-hash-table.

## Why

`EXISTS { … }` and `COUNT { … }` subqueries require mark and count joins. Pattern expressions
in `WHERE`, such as `WHERE NOT (a)-[:R]->(b)`, are rejected by the parser today
(`LBJ-parser-unsupported-expressions`, `PATTERN_EXPRESSION`); LSQB q8 and q9 need them (change
104.7). Both queries also negate the pattern, and `NOT` is rejected by the binder today
(`LBJ-binder-unsupported-expressions`).

## What Changes

- Mark join and count join, plus binder and planner support for `EXISTS` and `COUNT`
  subqueries with correlated variables, following native plan shapes.
- Pattern expressions in `WHERE`, negated or not, bound and planned the way native binds
  them at the tag: the parser turns a bare pattern into an `EXISTS` subquery
  (`transform_expression.cpp:554-563`).
- Three-valued `NOT`, moved forward from change 119 by maintainer decision of 2026-11-09:
  native semantics (`NOT null` is null), one kernel definition under the change 105 contract,
  so fused stages cover it. Change 119 keeps `OR`, `IS NULL`, arithmetic and `CASE`.
- **Tests:** correlation, nesting, empty subqueries; negated and plain pattern expressions,
  and LSQB q8- and q9-shaped queries against their native captures over the graph-values
  fixture. LSQB q8 and q9 themselves run on the maintainer's AWS matrix.

Scope details, fixed by the design (plan step, 2026-11-09):
- Parser: `EXISTS { MATCH … }`, `COUNT { MATCH … }` and pattern expressions become subquery
  expressions. Their unsupported-syntax entries `SUBQUERY` (90) and `PATTERN_EXPRESSION` (91)
  are removed and the codes retired. A join hint inside a subquery keeps the join-hint rejection.
- Binder: native `bindSubqueryExpression`: a saved and restored scope, new inner variables, the
  `BOOL` or `INT64` type, the raw-text name, and the `COUNT_STAR` projection. `NOT` binds as
  native `bindBooleanExpression` does.
- Planner: native `planSubqueryIfNecessary` from filters and projections, including inside join
  enumeration, with the unnested and correlated strategies of `planSubquery`, a `MARK` join
  for `EXISTS`, and an aggregate plus a `COUNT` join for `COUNT`.
- Optimizer: every pass follows native's treatment of `MARK` and `COUNT` joins. The correlated
  subquery unnest solver also links subquery legs.
- Processor: a mark probe (flat, and unflat over a unique build key) and a flat count probe on
  the shared hash table.
- Exclusions with stable diagnostics, before side effects:
  - joins on keys that are not node internal IDs keep failing at mapping (maintainer decision
    of 2026-11-09, as change 116 accepted): a subquery correlated through a property;
  - an uncorrelated subquery keeps the change 146 cross-product placeholder at mapping;
  - recursive relationships and named paths inside a subquery;
  - a subquery inside an `OPTIONAL MATCH` WHERE, inside a lambda or quantifier, or in an
    `ORDER BY` key that is not a projected column.

## Non-goals

Clauses outside this change. Value-keyed hash joins (no owning change yet), the cross-product
operator (change 146), the anti-edge count rewrite of native `CountRelTableOptimizer` (stays a
placeholder sub-rule), `OR` and `IS NULL` (change 119), and `XOR`.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `parser/cypher`: subqueries and pattern expressions are transformed, no longer unsupported.
- `binder/query-binding`: subquery binding, scope, names and exclusions; `NOT`.
- `expression/scalar-engine`: three-valued `NOT`.
- `planner/logical-query`: subquery planning, `MARK` and `COUNT` joins, subquery accumulates
  and expressions scans.
- `optimizer/graph-aware`: `MARK` and `COUNT` joins in every pass, the solver over subquery
  legs, and the anti-edge count placeholder.
- `processor/id-hash-join`: mark and count join semantics on node internal-ID keys.
- `processor/pipeline-runtime`: subquery plans end to end and native captures.

## Impact

`parser`, `binder`, `function`, `expression`, `codegen` (kernel coverage of `NOT`), `planner`,
`optimizer`, `processor`, `main` (end-to-end tests and captures). No contract-surface edit.
Change 119's proposal loses `NOT`.

Support-matrix delta:
- `LBJ-parser-unsupported-expressions` stays PLACEHOLDER; it no longer receives subqueries or
  pattern expressions.
- `LBJ-binder-unsupported-expressions` stays PLACEHOLDER; it no longer receives `NOT` and gains
  the subquery position exclusions. The binder `Binder` scope gains subqueries and `NOT`.
- The function and kernel entries gain `NOT`.
- `LBJ-planner-join-type`: `INNER`, `LEFT`, `MARK` and `COUNT` supported.
- `LBJ-planner-unsupported-plans` stays PLACEHOLDER; it no longer lists subqueries.
- `CorrelatedSubqueryUnnestSolver`, `HashJoinSIPOptimizer`, `RemoveUnnecessaryJoinOptimizer`,
  `ProjectionPushDownOptimizer` and `CountRelTableOptimizer`: scope text for `MARK` and `COUNT`.
- `LBJ-processor-hash-join` stays PARTIAL; it gains `MARK` and `COUNT` on internal-ID keys.
- `LBJ-processor-cross-product` stays PLACEHOLDER.
