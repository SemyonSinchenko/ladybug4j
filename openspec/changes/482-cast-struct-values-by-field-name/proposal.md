# Proposal: Cast struct values by field name

Status: draft stub, from change 449 (2026-12-31); not implemented; unplaced.

## Why

Change 449 lets struct *literals* take the struct type they meet: a null field takes the field's
type, and the same field names in another order combine by name (upstream #1855, #1870). Struct
values that are not literals still fail with `LBJ-binder-unsupported-casts`, because no run-time
STRUCT-to-STRUCT cast exists:

- `CASE WHEN c THEN {a: p.ID, b: p.firstName} ELSE {b: p.lastName, a: 1} END` (fields reordered);
- `{a: p.ID} = {a: 'x'}` (a field that needs a value cast; native casts at run time);
- `RETURN {a: 1, b: 'x'} AS s UNION ALL RETURN {b: 'y', a: 2} AS s`, and a struct with a null field
  in one UNION branch: UNION checks type equality and does not combine types at all.

## What Changes (candidate)

1. A run-time struct cast that maps fields by name to the target's order and casts each field with
   the existing casts, from the one kernel definition.
2. UNION combines the branch types as the list and CASE binders do and casts each branch.
3. Decide whether native's positional relabel of differently named fields (`[{a: 1}, {b: 1}]`
   becomes `[{b: 1}, {b: 1}]` natively) stays rejected; Ladybug4j rejects it today on purpose.
