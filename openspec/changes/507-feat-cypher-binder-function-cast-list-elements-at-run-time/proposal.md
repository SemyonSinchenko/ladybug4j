# Proposal: Cast list elements at run time

Status: draft stub, from change 396 (2026-12-31); not implemented; unplaced.

## Why

Change 396 added the run-time casts between `STRING` and every scalar type, but a list whose
elements need a run-time cast still fails while binding. Bound over the benchmark schema after 396:

- `MATCH (p:Person) RETURN CAST([p.ID] AS STRING[])`, `CAST([p.ID] AS DOUBLE[])` and
  `CAST([p.firstName] AS INT64[])` fail with `LBJ-binder-unsupported-casts` (`cast to STRING[]`);
- `MATCH (p:Person) RETURN list_to_string(',', [p.ID])` fails with `LBJ-binder-unsupported-casts`
  (`cast of the INT64[] elements of LIST_TO_STRING to STRING`); native casts each element to text
  (binder corpus entry `list-to-string-needs-cast`, which binds natively).

Constant lists already retype at binding (`[p.ID] = ['1']` binds over `CAST(1, INT64)`), so only
lists with non-constant elements are missing. The `ARRAY` to `LIST` cast is draft 393, and struct
values are draft 482.

## What Changes (candidate)

1. A run-time `LIST(T)` to `LIST(U)` cast that keeps the offsets and validity and casts the child
   vector with the scalar cast kernel of `T` to `U` (one kernel definition, no second
   implementation), with native's error for the first failing element.
2. The binder inserts it where native does: explicit `CAST`, `LIST_TO_STRING` over non-`STRING`
   elements, and list arguments and combinations whose element types differ. Which of these native
   binds (for example `lower([p.ID])`, `CASE ... THEN [p.ID] ELSE ['a'] END`) is to be checked
   against the oracle first.
3. Binder corpus entries move from `unsupported` to `bound`; query tests over columns in every tier
   with 1 and 4 workers; allocation-budget cases.

## Capabilities

### Modified Capabilities
- `function/nested`, `binder/query-binding`

## Impact

`binder`, `function`, `expression`, binder oracle corpus.
