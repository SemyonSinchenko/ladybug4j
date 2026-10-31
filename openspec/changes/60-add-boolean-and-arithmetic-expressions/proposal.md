# Proposal

Depends on: 91-consolidate-per-type-value-operations.

## Why

`OR`, `NOT`, arithmetic, and `CASE` have no scalar kernels yet, so they are neither supported nor generated.

## What Changes

- Scalar kernels with native semantics:
  - three-valued `OR`/`NOT`;
  - `+ - * / %` with native overflow and division-by-zero behavior and error order,
    over the supported numeric types;
  - simple and searched `CASE`.
- Scalar kernels only (change 89). A generated region that meets these expressions
  falls back visibly.
- `IS NULL`, which today is rejected while `IS NOT NULL` is supported.
- Binder support levels in the contract table are updated.

## Non-goals

New numeric types (changes 63–65); generated coverage (change 52 and later).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`, `binder/query-binding`.

## Impact

`function`, `expression`, `binder`. Support-matrix: OR, NOT, IS NULL, arithmetic and
CASE move from PLACEHOLDER to IMPLEMENTED.
