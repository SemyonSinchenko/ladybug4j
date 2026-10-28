# Proposal

Depends on: 47-spill-order-by.

## Why

An ID-keyed hash join build side can exceed the budget.

## What Changes

- Partitioned hash join: build and probe sides are partitioned by hash bits.
  Partitions that don't fit are spilled as Arrow IPC on both sides and joined one
  partition at a time.
- Semi-mask (SIP) semantics are preserved. When the build side spills, the mask is
  built from the full key set, which the existing semi-mask contract checks.
- **Tests:** identical results with tiny budgets; skewed keys; empty partitions.

## Non-goals

Hash joins on keys other than internal IDs (later operator changes).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/id-hash-join`: partitioned spilling.

## Impact

`processor`.
