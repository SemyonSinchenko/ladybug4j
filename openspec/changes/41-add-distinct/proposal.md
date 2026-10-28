# Proposal

Depends on: 40-add-hash-aggregate.

## Why

`RETURN DISTINCT` is a core read construct. It reuses the aggregate's key hashing and
partitioned state without aggregate states.

## What Changes

- A DISTINCT operator over fixed-width, internal-ID and byte-string keys, including
  multi-column keys, with worker-local sets and deterministic combine.
- `DISTINCT … LIMIT n` stops early once `n` distinct rows are final, with
  cancellation-safe completion.
- Same state layout and spill hook as change 40.
- **Tests:** duplicates, nulls as values, multi-column keys, limits, multiple
  workers, and allocation budgets.

## Non-goals

Spilling (change 46).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/hash-aggregate`: the DISTINCT variant.
- `processor/pipeline-runtime`: `Distinct` implemented.

## Impact

`processor`.
