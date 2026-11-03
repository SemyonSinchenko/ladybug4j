# Proposal

Depends on: 117-add-exists-and-count-subqueries, 113-add-node-and-rel-values, 112-add-struct-map-union-types.

## Why

`id()` is rejected today with `LBJ-function-unsupported-builtin` ("native built-in function ID is
not implemented"). LSQB q5 and q6 compare node identities with it (`WHERE id(tag1) <> id(tag2)`),
and change 104.7's scale map found no other blocker for them. No change owned it.

## What Changes

- The native `ID` function at the tag (`src/function/pattern/id_function.cpp`) is a rewrite,
  not a scalar kernel: for a node pattern it becomes the node's internal ID, for a
  relationship pattern the relationship's `_ID` property, and for any other NODE, REL or
  STRUCT value `struct_extract(value, "_ID")`. Ladybug4j binds it the same way, with the
  native overload set and messages.
- `=` and `<>` over `INTERNAL_ID` values where native allows them, if the function registry
  does not register them yet, through the per-type operations of change 106.
- **Tests:** unit tests for node, relationship, and STRUCT arguments, for `id()` in `WHERE`
  and `RETURN`, and for the error on other argument types; LSQB q5 and q6 against their
  native captures (change 104.7).

## Non-goals

`offset()` and other internal-ID functions; `rowid`.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`: `id()` binds as native's rewrite.

## Impact

`binder`, `function`. The function registry version changes, as the registry fingerprint
requires. No support-matrix entry other than the function registry's changes status.
