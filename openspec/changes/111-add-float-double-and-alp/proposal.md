# Proposal

Depends on: 110-add-integer-widths-and-unsigned.

## Why

Floating-point columns are common. The ALP codec is parsed in metadata but not decoded.

## What Changes

- For FLOAT/DOUBLE, including the ALP codec (decoded, not only parsed), implement each of the following:
  - native decode for every codec the type uses at `v0.22.1` (fixture-tested);
  - binding with the native coercion rules;
  - comparisons, casts, the arithmetic operators from change 108 where native defines
    them, and the type's functions, through the kernel contract of change 105, so
    each kernel serves both the build-time interpreter and fused stages;
  - query-parameter setters and mappings (change 109);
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

Explicit Vector API kernels, which need a decision record (change 118); types outside
this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `storage/native-node-scan`, `binder/query-binding`, `expression/scalar-engine`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `function`, `expression`, `main`.
