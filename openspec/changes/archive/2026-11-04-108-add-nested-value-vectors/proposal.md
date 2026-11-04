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
  - LIST offsets are validated monotonic and within the child length once per batch;
    dense-union offsets increase within each member and remain in its child range.
  - Nesting depth is bounded by `Limits.MAX_NESTING_DEPTH = 32` (scalar depth zero,
    each child edge adds one). The operator explicitly approved this contract
    addition and its associated `contract.sha256` update on 2026-11-04.
  - Recursive operations never recurse per row.
- **Per-type operations** (change 106) gain the nested forms: encode, compare, hash and
  equality where native allows comparison, and payload copy.
- **Arrow export and the client stream** (changes 35, 37) handle child arrays
  supplied through internal result construction, without enabling nested SQL results.
  Native logical-type metadata stays unchanged; DENSE_UNION is an execution form,
  not a replacement for native UNION's tagged STRUCT declaration.
- **Spill-format readiness:** the layout must round-trip through Arrow IPC unchanged,
  so change 138 needs no nested-specific code. A unit test checks the round-trip.
- **Test-only builders:** the in-memory sources (change 101) gain nested columns, so
  tests can build nested data without native decode.
- **Tests:** empty, null and nested-null values; deep nesting at the limit; sliced and
  misaligned children; selection over parents; allocation budgets for steady-state
  batches.

## Non-goals

Native decode of nested columns, nested-type binding and functions (changes 109
and 112), graph/path value semantics (changes 113–114), nested SQL ORDER BY keys,
and spilling. MAP-specific functions and validation remain with change 112; its
structural storage here is a LIST of STRUCT children.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/vector-memory`: child vectors and nested forms.
- `common/contract-surface`: nesting-depth limit (maintainer-approved).
- `main/arrow-export`: nested export.
- `processor/hash-table`: nested key forms and shared nested payload storage.
- `processor/order-by`: nested payloads with existing order-key admission preserved.
- `codegen/kernel-emitter`: composite traversal reuses leaf definitions and combine.

## Impact

`common`, `function`, `processor`, `main`, storage test fixtures. Support-matrix: no type changes status;
the vector-memory contract scope text lists nested forms.
