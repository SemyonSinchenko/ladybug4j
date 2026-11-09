# Proposal

Depends on: 107-add-adaptive-tiered-compilation.

## Why

`OR`, arithmetic, and `CASE` have no scalar kernels yet, so they are neither supported nor generated.

## What Changes

- Scalar kernels with native semantics:
  - three-valued `OR` (`NOT` moved to change 117 on 2026-11-09);
  - `+ - * / %` with native overflow and division-by-zero behavior and error order,
    over the supported numeric types;
  - simple and searched `CASE`.
- Every kernel follows the change 105 contract, so fused stages cover these
  expressions from the start. Checked arithmetic reports overflow and division by
  zero through the deferred-error protocol, in native error order.
- `CASE` is fused as branch-free selects where every branch is infallible, and
  otherwise evaluates each branch over the rows that select it, as native does.
- `IS NULL`, which today is rejected while `IS NOT NULL` is supported.
- Binder support levels in the contract table are updated.

## Non-goals

New numeric types (changes 121–123); explicit Vector API kernels (change 129).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`, `binder/query-binding`.

## Impact

`function`, `expression`, `binder`. Support-matrix: OR, IS NULL, arithmetic and
CASE move from PLACEHOLDER to IMPLEMENTED.
