# Proposal

Depends on: 133-spill-order-by.

## Why

An ID-keyed hash join build side can exceed the budget.

## What Changes

- The build side is already partitioned by hash bits (change 36); the probe side
  is partitioned the same way. Partitions that don't fit are spilled as Arrow IPC on both sides and joined one
  partition at a time.
- Semi-mask (SIP) semantics are preserved. When the build side spills, the mask is
  built from the full key set, which the existing semi-mask contract checks.
- **Tests:** identical results with tiny budgets; skewed keys; empty partitions.

## Non-goals

Join types other than INNER (changes 143 and 145).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/id-hash-join`: partitioned spilling.

## Impact

`processor`.
