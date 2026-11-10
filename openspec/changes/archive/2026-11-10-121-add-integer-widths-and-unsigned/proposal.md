# Proposal

Depends on: 120-add-query-parameters.

## Why

Native schemas use narrower and unsigned integers, but only `INT64` is bound today. `INT32` and the narrow and unsigned widths decode as `SCAN` only, and `SERIAL` is declared in the catalog only.

## What Changes

- For INT8/INT16/INT32, UINT8–UINT64, and SERIAL, implement each of the following:
  - native decode for every codec the type uses at `v0.22.1` (fixture-tested);
  - binding with the native coercion rules;
  - comparisons, casts, the arithmetic operators from change 119 where native defines
    them, and the type's functions, through the kernel contract of change 105, so
    each kernel serves both the build-time interpreter and fused stages:
    - casts cover `CAST(x AS T)`, `CAST(x, 'T')` and the `TO_*` functions between integer types; the parser accepts the `CAST` syntax;
    - the type's functions are the `RANGE` overloads, `UNION_EXTRACT(u, 'tag')`, and `SUM`, `AVG`, `MIN` and `MAX` where their native result type is a query type;
  - query-parameter setters and mappings (change 120) for Java and the client session;
  - Arrow export mapping (change 35);
  - key encoding for aggregate, DISTINCT and ORDER BY (changes 43–45) through the
    per-type operations of change 106.
- Update the contract `Types` table support levels. The maintainer approves contract
  edits.
- Exhaustive switches (change 30) list every site to extend; none may be skipped
  with `default`.
- **Tests:** unit tests over in-memory sources, plus compatibility fixtures for decode
  and for any native-defined edge semantics (overflow, rounding, time zones).

## Non-goals

- Explicit Vector API kernels, which need a decision record (change 129).
- Types outside this change. In particular, `INT128`/`UINT128` stay with change 123, so a mixed `UINT64`/`INT64` operation, whose native common type is `INT128`, and `SUM` over unsigned widths, which returns `UINT128`, stay unsupported until then.
- Casts from or to `STRING`, `BOOL`, floating and decimal types.
- Numeric functions native defines for every number type (`ABS`, `FLOOR`, `CEIL`, `SIGN`, bitwise operators).
- Native primary-key indexes over key widths other than `INT64` and `SERIAL`.
- Zone-map push-down of predicates that go through an implicit cast.
- Python parameter mapping beyond `int` to `INT64`.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `storage/native-node-scan`, `storage/indexes`, `parser/cypher`, `binder/query-binding`, `expression/scalar-engine`, `codegen/kernel-emitter`, `codegen/query-specific-simd`, `processor/order-by`, `processor/hash-aggregate`, `main/arrow-export`, `main/client-session`.

## Impact

`common`, `storage`, `parser`, `binder`, `function`, `expression`, `codegen`, `processor`, `main`; fixture generators under `tools/`.
