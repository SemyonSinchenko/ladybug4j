# Proposal

Depends on: 139-spill-order-by.

## Why

An ID-keyed hash join build side can exceed the budget.

## What Changes

- **Generated variants (since 2026-11-15):** change 136 now precedes this change, so its
  generated stages of this operator get the same spill differential tests as the interpreted one.

- The build side is already partitioned by hash bits (change 36); the probe side
  is partitioned the same way. Partitions that don't fit are spilled as Arrow IPC on both sides and joined one
  partition at a time.
- The same partitioned spilling covers every join on the shared hash-table core that
  lands before this change: the left join of `OPTIONAL MATCH` (change 116) and the mark
  and count joins of `EXISTS` and `COUNT` subqueries (change 117), with their
  null-extension, mark, and count semantics unchanged.
- Semi-mask (SIP) semantics are preserved. When the build side spills, the mask is
  built from the full key set, which the existing semi-mask contract checks.
- **Tests:** identical results with tiny budgets; skewed keys; empty partitions; inner, left,
  mark, and count joins.

## Non-goals

Join types other than INNER (changes 116 and 117).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/id-hash-join`: partitioned spilling.

## Impact

`processor`.
