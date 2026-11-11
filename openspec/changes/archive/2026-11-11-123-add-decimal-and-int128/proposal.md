# Proposal

Depends on: 122-add-float-double-and-alp.

## Why

Exact numerics complete the numeric tranche. `INT128` is still a return-only type, `DECIMAL` and `UINT128` are declared in the catalog but never read, and `SUM` over unsigned integers cannot bind.

## What Changes

- For DECIMAL (all native precisions) and INT128/UINT128, implement each of the following:
  - native decode for every codec the type uses at `v0.22.1` (fixture-tested), in node and relationship property columns: `INT128` bit-packing with frame of reference, 16-byte constants, and uncompressed `UINT128`;
  - binding with the native coercion rules: `UINT128` literals, `DECIMAL(p, s)` and `NUMERIC(p, s)` type names in casts, native common types (a decimal common type above precision 38 becomes `DOUBLE`), and implicit casts from the narrower integer types;
  - comparisons, casts, the arithmetic operators from change 119 where native defines
    them, and the type's functions, through the kernel contract of change 105, so
    each kernel serves both the build-time interpreter and fused stages:
    - `DECIMAL` arithmetic is `+`, `-`, `*`, `%` and `NEGATE` with native's result precision and scale; `/` binds native's `DOUBLE` overload, because native defines no decimal division;
    - 128-bit arithmetic is checked, with native's `INT128`/`UINT128` overflow and zero-divisor messages;
    - casts cover `CAST(x AS T)`, `CAST(x, 'T')`, `TO_INT128` and `TO_UINT128` among the decimal, 128-bit, integer and floating types, with native's rounding (half away from zero for decimals);
    - the type's functions are `SUM`, `AVG`, `MIN` and `MAX` over `INT128` and `UINT128`, and `SUM` over the unsigned integer types (result `UINT128`). Native defines no aggregate over `DECIMAL`, and the binder reproduces native's error, except for `COUNT`, which Ladybug4j binds beyond native;
  - query-parameter setters and mappings (change 120): Java `BigInteger` as `INT128` and `BigDecimal` as `DECIMAL`, the client session, and Python's `int` beyond the `INT64` range and `decimal.Decimal`;
  - in fused stages, a decimal's scale and precision are compile-time constants:
    rescaling is a multiplication by a constant, and `DECIMAL` with precision ≤ 18
    never takes the `INT128` path;
  - Arrow export mapping (change 35): `DECIMAL(p, s)` as `decimal128(p, s)`; `UINT128` stays not exportable, as in native;
  - key encoding for aggregate, DISTINCT and ORDER BY (changes 43–45) through the
    per-type operations of change 106.
- Update the contract `Types` table support levels: `DECIMAL`, `INT128` and `UINT128` become `QUERY`. No row then uses `RESULT`, so the `RESULT` class is removed from the contract vocabulary, with the binder's result-only gate. The maintainer approves contract edits.
- Exhaustive switches (change 30) list every site to extend; none may be skipped
  with `default`.
- **Tests:** unit tests over in-memory sources, plus compatibility fixtures for decode
  and for any native-defined edge semantics (overflow, rounding, rescaling, value text).

- Builds on the parameterized `LogicalType` from change 35.1.
- Builds on change 42.1, which already made `INT128` a return-only (`RESULT`) type with a
  16-byte execution layout and `decimal128(38, 0)` export. This change raises `INT128` to
  `QUERY` and removes the `RESULT` class, because no row still uses it.

## Non-goals

- Explicit Vector API kernels, which need a decision record (change 129).
- Types outside this change: `UUID` keeps its row, although it shares the `INT128` physical type.
- Casts from or to `STRING`. The client's value text for the new types is in scope.
- `ABS`, `FLOOR`, `CEIL` and the other numeric functions, which still have no owner in the order table (change 122, P2).
- Native primary-key indexes over `DECIMAL`, `INT128` or `UINT128` keys, and zone-map push-down of their predicates.
- `UINT128` query parameters: native's C API has no way to bind one.
- Decimal and 128-bit parameters in the benchmark runner.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `common/vector-memory`, `catalog/native-metadata-read`, `storage/native-node-scan`, `storage/native-csr-scan`, `binder/query-binding`, `expression/scalar-engine`, `codegen/kernel-emitter`, `codegen/query-specific-simd`, `processor/order-by`, `processor/hash-aggregate`, `processor/hash-table`, `main/arrow-export`, `main/client-session`, `python/embedding`.

## Impact

`common`, `catalog`, `storage`, `binder`, `function`, `expression`, `codegen`, `processor`, `main`, `python/`; fixture generators under `tools/`.
