# Proposal

Depends on: 107-add-adaptive-tiered-compilation, 106-consolidate-per-type-value-operations.

## Why

`ValueVector` has five fixed buffer slots and no children, and `VectorLayout.Form` is
limited to BOOLEAN, FIXED_WIDTH, UTF8 and INTERNAL_ID. Several upcoming features need
child vectors:
- LIST and ARRAY (change 109);
- STRUCT, MAP and UNION (change 112);
- node and relationship values (change 113);
- path values (change 114).

This is a structural change to the one runtime hierarchy. It must be designed once,
before any nested type is decoded.

## What Changes

- **New forms:** `VectorLayout` gains LIST (offsets + one child), FIXED_LIST (ARRAY:
  fixed size + one child), STRUCT (named children) and DENSE_UNION (type IDs + offsets
  + children).
  - The layouts are exactly the Arrow physical layouts, so export stays zero-copy.
  - MAP is LIST of STRUCT(key, value), as in Arrow.
- **`ValueVector` children:**
  - `ValueVector` owns an ordered array of child `ValueVector`s.
  - Leases, selection, slicing and validity follow the Arrow rules.
  - A child's row domain is its own: offsets index the child, and a parent selection
    does not compact a child.
  - There is still exactly one hierarchy, and no second owning type.
- **Bounds:**
  - Offsets are validated monotonic and within the child length once per batch.
  - Nesting depth is bounded by a contract limit.
  - Recursive operations never recurse per row.
- **Per-type operations** (change 106) gain the nested forms: encode, compare, hash and
  equality where native allows comparison, and payload copy.
- **Arrow export and the client stream** (changes 35, 37) handle child arrays.
- **Spill-format readiness:** the layout must round-trip through Arrow IPC unchanged,
  so change 138 needs no nested-specific code. A unit test checks the round-trip.
- **Test-only builders:** the in-memory sources (change 101) gain nested columns, so
  tests can build nested data without native decode.
- **Tests:** empty, null and nested-null values; deep nesting at the limit; sliced and
  misaligned children; selection over parents; allocation budgets for steady-state
  batches.

## Non-goals

Native decode of nested columns and nested-type binding and functions (changes 109–112 and 136–143).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/vector-memory`: child vectors and nested forms.
- `common/contract-surface`: nesting-depth limit (maintainer-approved).
- `main/arrow-export`: nested export.
- `processor/hash-table`, `processor/order-by`: nested key forms.

## Impact

`common`, `processor`, `main`, test fixtures. Support-matrix: no type changes status;
the vector-memory contract scope text lists nested forms.
