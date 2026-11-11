# Proposal

Depends on: 121-add-integer-widths-and-unsigned.

## Why

Floating-point columns are common. The ALP codec is parsed in metadata but not decoded.

## What Changes

- For FLOAT/DOUBLE, including the ALP codec (decoded, not only parsed), implement each of the following:
  - native decode for every codec the type uses at `v0.22.1` (fixture-tested), in node and relationship property columns;
  - binding with the native coercion rules: `DOUBLE` literals, implicit casts from the integer types, and native common types;
  - comparisons, casts, the arithmetic operators from change 119 where native defines
    them, and the type's functions, through the kernel contract of change 105, so
    each kernel serves both the build-time interpreter and fused stages:
    - comparisons follow native's NaN behavior, and arithmetic follows IEEE 754 without errors, as native does;
    - casts cover `CAST(x AS T)`, `CAST(x, 'T')`, `TO_FLOAT` and `TO_DOUBLE` between the floating types and the integer types;
    - the type's functions are `^`/`POW`, whose only native overload is `DOUBLE`, and `SUM`, `AVG`, `MIN` and `MAX` over `FLOAT` and `DOUBLE`;
  - query-parameter setters and mappings (change 120) for Java, the client session and Python's `float`;
  - Arrow export mapping (change 35);
  - key encoding for aggregate, DISTINCT and ORDER BY (changes 43–45) through the
    per-type operations of change 106.
- Update the contract `Types` table support levels and the `ALP` codec row. The maintainer approves contract
  edits.
- Exhaustive switches (change 30) list every site to extend; none may be skipped
  with `default`.
- **Tests:** unit tests over in-memory sources, plus compatibility fixtures for decode
  and for any native-defined edge semantics (NaN, signed zero, infinities, rounding of casts, value text).

## Non-goals

- Explicit Vector API kernels, which need a decision record (change 129).
- Types outside this change: `DECIMAL`, `INT128` and `UINT128` stay with change 123, apart from folding an `INT128` constant into a floating type.
- Casts from or to `STRING`, and the string forms of `TO_FLOAT` and `TO_DOUBLE`.
- Numeric functions other than `^`/`POW`: `ABS`, `FLOOR`, `CEIL`, `ROUND`, `SIGN`, `SQRT`, the logarithms, the trigonometric functions, `PI` and `RANDOM`. They have no owner in the order table.
- Native primary-key indexes over `FLOAT` or `DOUBLE` keys, and zone-map push-down of floating predicates.
- Floating parameters in the benchmark runner.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `storage/native-node-scan`, `storage/native-csr-scan`, `binder/query-binding`, `expression/scalar-engine`, `codegen/kernel-emitter`, `codegen/query-specific-simd`, `processor/order-by`, `processor/hash-aggregate`, `main/arrow-export`, `main/client-session`, `python/embedding`.

## Impact

`common`, `storage`, `binder`, `function`, `expression`, `codegen`, `processor`, `main`, `python/`; fixture generators under `tools/`.
