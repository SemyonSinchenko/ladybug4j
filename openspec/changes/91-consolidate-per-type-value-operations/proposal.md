# Proposal

Depends on: 90-add-java-benchmark-runner.

## Why

The type tranche (changes 60–83) adds about twenty types. Today, the per-type logic for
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
- The design leaves a place for nested forms (change 93) without implementing them.
- No behavior changes. Existing tests and allocation budgets pass unchanged. `design.md`
  lists the switch sites before and after.

## Non-goals

New types; nested forms; generated code.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/hash-table`, `processor/hash-aggregate`, `processor/order-by`,
  `processor/id-hash-join`: per-type operations come from one owner.

## Impact

`common`, `processor`, `function`. No support-matrix entry changes status.
