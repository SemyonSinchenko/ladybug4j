# Proposal: Fold constant-only query parts

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

Constant folding gaps in the optimizer:

| upstream | query | expected | ladybug4j |
|---|---|---|---|
| #889 | `WITH 1 AS gate WHERE gate >= 2 RETURN gate` | no rows | PlannerInvariantException (BoolFoldingOptimizer folds into EMPTY_RESULT, the FLATTEN_FREE checkpoint rejects it) |
| #1988 | `MATCH ... WITH DISTINCT 1 AS v WITH count(v) AS c RETURN c` | 1 | invariant "DISTINCT without keys" |
| #2048 | `MATCH (w:A) RETURN w.id LIMIT 0` and nested correlated subqueries under LIMIT 0 | no rows, no work | full plan runs, then LIMIT 0 |
| #1660 | `RETURN CASE WHEN true OR 1/0 > 0 THEN 1 ELSE 2 END` | 1 | "Divide by zero" (row-level short-circuit already right) |
| #669 | `x IS NULL OR x IS NOT NULL` | folded to true | a per-row scan predicate |

## What Changes (candidate)

1. EMPTY_RESULT may replace a query part over a dummy one-row source (#889).
2. DISTINCT over constant items only keeps its keys, or plans as LIMIT 1 over non-empty input (#1988).
3. LIMIT 0 (a literal, or a parameter that is 0 at bind) folds to EMPTY_RESULT like WHERE false (#2048).
4. Constant AND/OR/CASE fold with short-circuit; an operand that raises is left for run time (#1660).
5. `e IS NULL OR e IS NOT NULL` folds to true (#669).

## Scope

binder `ConstantFolder`, optimizer `BoolFoldingOptimizer` and the plan checkpoints. Small.
