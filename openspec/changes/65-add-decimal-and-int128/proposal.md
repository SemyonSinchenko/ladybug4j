# Proposal

Depends on: 64-add-float-double-and-alp.

## Why

Exact numerics complete the numeric tranche.

## What Changes

- For DECIMAL (all native precisions) and INT128/UINT128, implement each of the following:
  - native decode for every codec the type uses at `v0.22.1` (fixture-tested);
  - binding with the native coercion rules;
  - comparisons, casts, the arithmetic operators from change 60 where native defines
    them, and the type's functions, with scalar kernels only (change 89);
  - query-parameter setters and mappings (change 92);
  - Arrow export mapping (change 35);
  - key encoding for aggregate, DISTINCT and ORDER BY (changes 43–45) through the
    per-type operations of change 91.
- Update the contract `Types` table support levels. The maintainer approves contract
  edits.
- Exhaustive switches (change 30) list every site to extend; none may be skipped
  with `default`.
- **Tests:** unit tests over in-memory sources, plus compatibility fixtures for decode
  and for any native-defined edge semantics (overflow, rounding, time zones).

- Builds on the parameterized `LogicalType` from change 35.1.
- Builds on change 42.1, which already made `INT128` a return-only (`RESULT`) type with a
  16-byte execution layout and `decimal128(38, 0)` export. This change raises `INT128` to
  `QUERY` and removes the `RESULT` class if no row still uses it.

## Non-goals

Generated or SIMD coverage, which needs its own decision record; types outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `storage/native-node-scan`, `binder/query-binding`, `expression/scalar-engine`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `function`, `expression`, `main`.
