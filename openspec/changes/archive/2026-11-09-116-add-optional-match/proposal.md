# Proposal

Depends on: 115-add-with-clause, 36-generalize-hash-table.

## Why

`OPTIONAL MATCH` needs a left hash join on node IDs, which is a placeholder today. The parser rejects the clause, the planner, mapper and join reject every non-`INNER` join, and LSQB q7 cannot run.

## What Changes

- A left (outer) ID hash join with native null extension, plus the planner and optimizer paths for `OPTIONAL MATCH`.
- The left probe goes onto the shared hash-table core (change 36), using the ID hash join as it is. Change 141 makes it spill, as it does for the inner join.
- **Tests:** null extension, chained optional matches, `WHERE` inside optional patterns, and a native capture of an LSQB q7-shaped query over the graph-values fixture. LSQB q7 itself runs on the maintainer's AWS matrix.

Scope details, fixed by the design (plan step, 2026-11-08):
- Parser: `OPTIONAL MATCH` becomes a match clause of type `OPTIONAL_MATCH`. Its unsupported-syntax entry is removed and code 42 is retired.
- Binder: native normalization. Matches merge only in a part made solely of plain `MATCH` clauses. Label pruning skips optional clauses. Variables an optional clause introduces become nullable, without changing native types.
- Planner: native `planOptionalMatch` and its correlated-leg decision.
  - An optional match that is the first clause plans an `OPTIONAL_` accumulate.
  - A correlated leg is planned either as an unnested left join, or as a correlated left join whose build side starts from an expressions scan over the probe side's accumulate.
  - An uncorrelated leg plans a native optional cross product.
- Optimizer: the native `CorrelatedSubqueryUnnestSolver` replaces its placeholder. Every pass follows native's treatment of `LEFT` joins and `OPTIONAL_` accumulates.
- Processor:
  - a flat left probe that null-extends unmatched, null-keyed and empty-build probe tuples;
  - nullable internal-ID payloads;
  - an `OPTIONAL_` accumulate that yields one null row over empty input;
  - an expressions scan that reads the outer accumulate's table;
  - relationship scans that skip null bound nodes.
- Exclusions with stable diagnostics, before side effects:
  - an uncorrelated leg keeps the change 146 cross-product placeholder at mapping;
  - a leg native would plan as a value-keyed primary-key lookup;
  - a join on a key that is not a node internal ID (a leg correlated through a property);
  - recursive relationships and named paths inside an optional match.

## Non-goals

Clauses outside this change. Value-keyed hash joins, mark and count joins (change 117), the cross-product operator (change 146), and `IS NULL` (change 119).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `parser/cypher`: `OPTIONAL MATCH` is transformed, no longer unsupported.
- `binder/query-binding`: optional-clause normalization, label pruning, nullability, and exclusions.
- `planner/logical-query`: native optional-match planning, `LEFT` joins, `OPTIONAL_` accumulate, and the expressions scan.
- `optimizer/graph-aware`: the correlated-subquery unnest solver, plus `LEFT`-join rules in removal, SIP, projection and existence passes.
- `processor/id-hash-join`: left join semantics on node internal-ID keys.
- `processor/pipeline-runtime`: left probe, optional accumulate, expressions scan, and build-depends-on-probe pipelines.

## Impact

`parser`, `binder`, `planner`, `optimizer`, `processor`, `main` (end-to-end tests and captures). No contract-surface edit.

Support-matrix delta:
- `LBJ-parser-unsupported-clauses` stays PLACEHOLDER; its scope no longer covers `OPTIONAL MATCH`.
- `LBJ-binder-normalized-query-part` and `LBJ-binder-bound-match-clause`: scopes gain optional clauses.
- `LBJ-planner-join-type`: `INNER` and `LEFT` supported. `LBJ-planner-accumulate-type`: `REGULAR` and `OPTIONAL_` supported.
- `LBJ-planner-unsupported-plans` stays PLACEHOLDER; it no longer lists optional match, and it lists the primary-key lookup leg.
- `CorrelatedSubqueryUnnestSolver`: PLACEHOLDER → IMPLEMENTED.
- `HashJoinSIPOptimizer`, `RemoveUnnecessaryJoinOptimizer` and `ProjectionPushDownOptimizer`: scope text for `LEFT` joins.
- `LBJ-processor-hash-join` stays PARTIAL; it gains `LEFT` on internal-ID keys.
- `LBJ-processor-accumulate-factorized` stays PARTIAL; `OPTIONAL_` without a mark is mapped.
- `LBJ-processor-cross-product` stays PLACEHOLDER.
