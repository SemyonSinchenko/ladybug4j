# Proposal

Depends on: 138-spill-aggregate-and-distinct.

## Why

Full ORDER BY over large inputs must complete under the budget.

## What Changes

- **Generated variants (since 2026-11-15):** change 135 now precedes this change, so its
  generated stages of this operator get the same spill differential tests as the interpreted one.

- External merge sort: sorted runs are written as Arrow IPC under pressure, followed
  by a k-way merge with bounded fan-in, using multi-pass merging when the fan-in is
  exceeded.
- Top-k never spills, because its state is bounded by k.
- **Tests:** identical results with tiny budgets; ties under the change 45 contract.

## Non-goals

Sort codegen.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/order-by`: external sort.

## Impact

`processor`.
