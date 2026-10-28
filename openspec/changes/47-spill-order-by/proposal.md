# Proposal

Depends on: 46-spill-aggregate-and-distinct.

## Why

Full ORDER BY over large inputs must complete under the budget.

## What Changes

- External merge sort: sorted runs are written as Arrow IPC under pressure, followed
  by a k-way merge with bounded fan-in, using multi-pass merging when the fan-in is
  exceeded.
- Top-k never spills, because its state is bounded by k.
- **Tests:** identical results with tiny budgets; ties under the change 42 contract.

## Non-goals

Sort codegen.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/order-by`: external sort.

## Impact

`processor`.
