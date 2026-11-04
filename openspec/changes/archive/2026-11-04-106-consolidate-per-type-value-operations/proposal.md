# Proposal

Depends on: 105-add-single-source-kernel-emitter.

## Why

The type tranches (changes 119–126, 108–109, 112 and 152) add about twenty types. Today, the per-type logic for
key encoding, comparison, hashing, equality and payload copying is repeated across the
following classes:
- `HashTable` (three per-row key-equality switches)
- `RowBuffer` (`RowBuffer.Kind` plus nested width switches)
- `OrderKeys` (`OrderKeys.KeyKind`)
- `JoinPayloads`, `HashAggregateScan`, `AggregateMerge` and `QueryPrimaryKeyLookup` (payload
  and key copy-out)
- `AggregateWorker` / `AggregateFunction` (a scalar key hash; `AggregateFunction.Value` for
  `MIN`/`MAX`)
- `VectorKeyEquality`, `KeyEquality`
- `VectorHashFunctions`, `KeyHash`

The list of physical types a key cannot have is copied seven times, and the fixed-width
switch over 16/8/4/2/1 bytes nine times, with different coverage of width 16.

Each new type would edit every one of them. The exhaustive-switch rule (change 30) is
right and stays. The duplication is the problem.

## What Changes

- One place per physical value form owns its row-format operations:
  - fixed width per byte width (1, 2, 4, 8, 16);
  - boolean;
  - UTF-8 with offsets;
  - internal ID.
- One place maps a physical type to a key type and its value form, and rejects the
  types a key cannot have. Every other per-type switch is over these two closed sets.
- The operations are: key width, encode into a row/key buffer, compare encoded keys
  (with ORDER BY direction and null order), hash, equality against a vector value, and
  copy a payload out to a vector.
- The operators above call it through one exhaustive switch per batch or column, not
  per row, wherever the loop is a batch loop. The per-candidate key comparison of a hash
  chain walk keeps one per-key switch, in one place instead of three. Per-row loops stay
  primitive and monomorphic.
- The design leaves a place for nested forms (change 108) without implementing them.
- The value semantics of each operation (hash, key equality, `MIN`/`MAX` order and the
  ORDER BY key normalization) are per-value static methods of the change 105 kernel
  contract, so change 142 can inline them into generated hash and aggregate stages
  without a second implementation. The byte movement of each form (widths, stores,
  loads, copies) stays in the form owners, the same split change 105 uses, where the
  loop renderers emit loads by physical type.
- No query-visible behavior changes. Existing tests and allocation budgets pass
  unchanged. Two internal inconsistencies disappear because each form has one copy
  path: a 16-byte payload copied out of a hash table no longer fails as an internal
  error, and the aggregate scan counts the real key width in its copied-bytes metric.
  `design.md` lists the switch sites before and after.

## Non-goals

- New types; nested forms; generated hash or aggregate stages (change 142).
- `CastRules`: it holds binder cast costs over logical types and no row-format value
  operation, so it is left as it is.
- The Vector API internal-ID hash path of `VectorHashFunctions` and its pin; it keeps
  its existing measured flavor.
- Changing the stored row layout, the ORDER BY key bytes, or any hash value.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/hash-table`, `processor/hash-aggregate`, `processor/order-by`,
  `processor/id-hash-join`: per-type operations come from one owner.
- `codegen/kernel-emitter`: the value-semantic row operations are kernel definitions.

## Impact

`function` (new package `function.row`; new definitions in `function.kernel`; `KeyHash`
and `KeyEquality` replaced by definitions), `processor`, `main` (architecture tests,
support registry and architecture map rows). No support-matrix entry changes status;
the `KeyHash`, `KeyEquality`, `VectorHashFunctions` and `VectorKeyEquality` scope texts
change.
