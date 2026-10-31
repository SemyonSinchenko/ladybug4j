# Proposal

Depends on: 92-add-query-parameters.

## Why

Native schemas use narrower and unsigned integers; today only INT32 (as DATE storage) and INT64 are bound.

## What Changes

- For INT8/INT16, UINT8–UINT64, and SERIAL, implement each of the following:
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

## Non-goals

Generated or SIMD coverage, which needs its own decision record; types outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `storage/native-node-scan`, `binder/query-binding`, `expression/scalar-engine`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `function`, `expression`, `main`.
