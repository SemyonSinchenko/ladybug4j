# Proposal

Order: after 118-1-restore-filter-selection, which fixed the filter-selection defect this change's
execution test exposed. The design uses only the archived baseline and change 118.1. The
`STRUCT` argument path reuses whatever `STRUCT_EXTRACT` binding exists when this change lands; that
binding comes from 112-add-struct-map-union-types and 113-add-node-and-rel-values.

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
- The registry gains a rewrite-function family. Native rewrite functions have overloads but no
  return type and no kernel. `ID` is its first and only registered set; the other native rewrite
  functions stay rejected as before.
- `=` and `<>` over `INTERNAL_ID` are already registered and implemented. This change only pins
  them with an execution test.
- **Tests:** unit tests for node, relationship, and STRUCT arguments, for `id()` in `WHERE`
  and `RETURN`, and for the error on other argument types; native binder-corpus captures for the
  messages and column names; an execution test over the `csr-deletes-db` data; LSQB q5 and q6
  against their native captures (change 104.7).

## Non-goals

`offset()` and other internal-ID functions; `rowid`.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`: `id()` binds as native's rewrite. Function registry descriptors gain the
  rewrite family, and registry version pinning covers rewrite sets.

## Impact

`binder`, `function`. The function registry version changes, as the registry fingerprint
requires. No support-matrix entry other than the function registry's changes status.
