# Proposal

Depends on: 42-add-tui-completion-explain-and-schema (order only; it uses the change 28–30
contract surface and the change 35 Arrow export).

## Why

Native `v0.21.1` `SUM` over a signed integer returns `INT128`
(`src/function/aggregate_function.cpp`, `appendSumOrAvgFuncs`). Change 43 implements `SUM`,
but today `INT128` is `CATALOG`-only: execution has no vector layout for it, and results and
Arrow export cannot hold it. Change 65 owns full `INT128`/`DECIMAL` support, but most of it
(coercion rules, arithmetic, narrow-width storage) needs changes 60, 63 and 64. This change
splits off the smallest part change 43 needs: `INT128` as a value that execution can produce
and return.

## What Changes

- A fifth contract type-support class, `RESULT`: values of the type are produced by literals
  and functions and returned in results. Stored values are not read, and no expression,
  comparison, ordering, grouping, or `DISTINCT` takes the type as input. `INT128` moves from
  `CATALOG` to `RESULT`, since `42.1`. This is a maintainer-approved contract edit (human-owned
  `Types.java` and `contract.sha256`).
- An `INT128` execution layout: 16-byte little-endian two's complement, low 64 bits first,
  which is byte-identical to native `int128_t` and to Arrow `decimal128`.
- Result batches, the root result collector, and the Java batch accessors carry `INT128`
  columns.
- Arrow export maps `INT128` to `decimal128(38, 0)` (format `d:38,0`), zero-copy, as native
  `ArrowConverter` does.
- An integer literal outside the `INT64` range binds as an `INT128` constant, as native
  does, so `RETURN 170141183460469231731687303715884105727` works end to end. Using it in any
  other expression fails with the stable unsupported-types diagnostic.
- **Tests:** layout round-trips with nulls, sliced and unaligned views, the boundary values
  `-2^127` and `2^127 − 1`, result collection, Arrow export through the C Data importer and
  pyarrow, the Python console writers, and rejection of every non-returning use.

## Non-goals

- Reading stored `INT128` columns, `UINT128`, `DECIMAL`, `INT128` comparisons, arithmetic,
  casts, hashing, and ordering/grouping/`DISTINCT` keys. These remain in change 65.
- `SUM` itself (change 43).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: the `RESULT` support class and the `INT128` row.
- `common/vector-memory`: the `INT128` execution layout.
- `binder/query-binding`: `INT128` literals bind; using the type as an input fails.
- `main/arrow-export`: the `INT128` mapping.

## Impact

`common` (contract, vectors), `binder`, `expression` (literal evaluator), `processor` (result
collector, `ResultBatch`), `main` (Arrow export, support matrix), and `python` (console
writers, if pyarrow's `decimal128` rendering needs it).

Support-matrix delta: the `INT128` type row changes from `CATALOG`/`PARTIAL` to
`RESULT`/`PARTIAL` with the new scope; the binder unsupported-literals entry drops `INT128`
from its scope; the Arrow-export entry adds `INT128`. `build-manifest.json` is regenerated.
Change 65's proposal is trimmed to the remaining `INT128` work.
