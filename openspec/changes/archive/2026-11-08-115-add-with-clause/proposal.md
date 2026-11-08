# Proposal

Depends on: 114-add-path-values, 35-1-mid-run-follow-ups.

## Why

Multi-part queries (`WITH`) are the most common construct missing; today the binder accepts only single-part `MATCH … RETURN`.

## What Changes

- On the multi-part binder and planner structure from change 35.1, binding, planning
  and optimization of `WITH` follow native behavior: projection
  scopes, aggregation and DISTINCT in `WITH`, and `WITH … WHERE`.
- Mapping onto the existing operators. Pipeline cuts happen only where the native
  plan has them.
- **Tests:** scoping errors with native messages (compatibility), plus unit tests for
  results.

Scope details, fixed by the design (plan step, 2026-11-08):
- Parser: query parts, `WITH … WHERE`, and the star projection `*` for both `WITH` and
  `RETURN`, because one projection-body routine binds both and no later change in the
  order table owns `RETURN *`. `a.*` keeps its diagnostic.
- Binder: the native `bindWithClause` checks and messages, the scope reset to the
  projected aliases, the WHERE bound after it, and the native
  `WithClauseProjectionRewriter` (carried nodes and relationships become internal IDs
  plus the properties used later; constant items are dropped).
- Optimizer: the native group-key predicate push-down, which moves a `WITH … WHERE`
  conjunct over grouping keys below the aggregate, replaces its placeholder.
- Processor (maintainer decision of 2026-11-08, finding I8): the regular accumulate maps
  payloads in unflat groups, as native does, so a probe-to-build semi mask over a carried part
  executes instead of failing with `LBJ-processor-accumulate-factorized`.
- Exclusions with stable diagnostics: a recursive relationship or named path carried
  through `WITH`; a later `MATCH` that shares no node with the previous part plans a
  native cross product and keeps the change 146 placeholder at mapping.

## Non-goals

Clauses outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `optimizer/graph-aware`, `processor/pipeline-runtime`.
- Also, from the design: `parser/cypher` (query parts, `WITH … WHERE`, star projection).

## Impact

`parser`, `binder`, `planner`, `optimizer`, `processor`. No contract-surface edit.
