# Proposal

Depends on: 60-add-integer-widths-and-unsigned.

## Why

Floating-point columns are common. The ALP codec is parsed in metadata but not decoded.

## What Changes

- For FLOAT/DOUBLE, including the ALP codec (decoded, not only parsed), implement each of the following:
  - native decode for every codec the type uses at `v0.21.1` (fixture-tested);
  - binding with the native coercion rules;
  - comparisons and the type's functions, with scalar kernels first;
  - Arrow export mapping (change 35);
  - key encoding for aggregate, DISTINCT and ORDER BY (changes 40–42).
- Update the contract `Types` table support levels. The maintainer approves contract
  edits.
- Exhaustive switches (change 30) list every site to extend; none may be skipped
  with `default`.
- **Tests:** unit tests over in-memory sources, plus compatibility fixtures for decode
  and for any native-defined edge semantics (overflow, rounding, time zones).

## Non-goals

Generated or SIMD coverage, which needs its own decision record; types outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `storage/native-node-scan`, `binder/query-binding`, `expression/scalar-engine`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `function`, `expression`, `main`.
