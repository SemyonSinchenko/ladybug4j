# Proposal: Evaluate correlated subqueries only for undecided rows

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

A correlated EXISTS or COUNT inside AND, OR, CASE or coalesce is always evaluated in full as a mark or
count join over every outer row, even when the surrounding expression is already decided:

- #2063: `MATCH (w:A) RETURN (w.s IS NULL) AND EXISTS { MATCH (w)-[:L]->()-[:M]->() }` with no NULL
  `w.s`; #2062 the same with OR and a left operand true for every row;
- #2061: `coalesce(w.x, COUNT { ... })` with `w.x` never NULL; #1483 `coalesce(0, COUNT { ... })`;
- #2060: `CASE WHEN true-for-every-row THEN 0 ELSE COUNT { ... } END`.

Values are right; the cost is the whole subquery.

## What Changes (candidate)

1. Fold the constant cases first (coalesce with a non-null constant argument, CASE/AND/OR with a
   constant deciding operand) before subquery planning (#1483).
2. For row-dependent cases, pass the rows the outer operand leaves undecided as the subquery's input
   (a selection on the probe side, or a semi join skipped when the selection is empty).
3. A focused gate on toy and LDBC-sized cases; plan tests for the folding.

## Scope

binder (subquery unnesting), planner (mark/count joins), possibly execution of the outer expression. Related to 451.
