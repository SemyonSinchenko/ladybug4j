# Proposal

Depends on: 105-add-single-source-kernel-emitter.

## Why

The type tranches (changes 119–126, 108–109, 112 and 152) add about twenty types. Today, the per-type logic for
key encoding, comparison, hashing, equality and payload copying is repeated across the
following classes:
- `HashTable`
- `RowBuffer` (`RowBuffer.Kind`)
- `OrderKeys` (`OrderKeys.KeyKind`)
- `JoinPayloads`
- `AggregateWorker` / `AggregateFunction`
- `VectorKeyEquality`
- `VectorHashFunctions`
- `CastRules`

Each new type would edit every one of them. The exhaustive-switch rule (change 30) is
right and stays. The duplication is the problem.

## What Changes

- One place per physical value form owns its row-format operations:
  - fixed width per byte width;
  - boolean;
  - UTF-8 with offsets;
  - internal ID.
- The operations are: key width, encode into a row/key buffer, compare encoded keys
  (with ORDER BY direction and null order), hash, equality against a vector value, and
  copy a payload out to a vector.
- The operators above call it through one exhaustive switch per batch or column, not
  per row. Per-row loops stay primitive and monomorphic.
- The design leaves a place for nested forms (change 108) without implementing them.
- Each operation is a per-value static method of the change 105 kernel contract,
  so change 142 can fuse key encoding, hashing and equality into generated hash and
  aggregate stages without a second implementation.
- No behavior changes. Existing tests and allocation budgets pass unchanged. `design.md`
  lists the switch sites before and after.

## Non-goals

New types; nested forms; generated hash or aggregate stages (change 142).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/hash-table`, `processor/hash-aggregate`, `processor/order-by`,
  `processor/id-hash-join`: per-type operations come from one owner.

## Impact

`common`, `processor`, `function`. No support-matrix entry changes status.
