# Proposal

Depends on: 137-add-spill-manager-arrow-ipc.

## Why

Aggregate and DISTINCT state can exceed the budget on real data. Their state is already partitioned and Arrow-shaped (changes 43–44).

## What Changes

- **Generated variants (since 2026-11-15):** change 136 now precedes this change, so its
  generated stages of this operator get the same spill differential tests as the interpreted one.

- Radix-partitioned spilling: under pressure, the largest partitions are written as
  Arrow IPC runs and their memory is released.
- After input ends, spilled partitions are processed one at a time and recursively
  repartitioned if one still exceeds the budget. Recursion depth is bounded, and
  exceeding it is a managed error.
- Results are identical with and without spilling, which tests force with tiny
  budgets.
- Spill bytes and partition counts are reported in profiles.

## Non-goals

Spilling sort and join (changes 139–140).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/hash-aggregate`: spilling behavior.

## Impact

`processor`.
