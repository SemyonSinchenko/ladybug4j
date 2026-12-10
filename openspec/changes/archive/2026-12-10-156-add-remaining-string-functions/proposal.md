# Proposal

Depends on: 155-measure-ldbc-parity-gate.

## Why

Native string and regex functions beyond the baseline (`CONTAINS`, `STARTS WITH`, and the rest) are needed for read parity.

## What Changes

- The native `v0.22.1` string function set: case, trim, pad, substring, split,
  concat, regex match/extract/replace, and the others. Byte-oriented implementations
  with native UTF-8 semantics.
- Regex: the native engine's dialect must match. Differences are documented
  and fail deterministically instead of silently diverging.
- Kernels follow the change 105 contract. Explicit SIMD flavors need a decision
  record (`docs/not-for-humans/kernel-decisions.md`).

## Non-goals

New string types.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `function/byte-strings`, `binder/query-binding`.

## Impact

`function`, `expression`.
