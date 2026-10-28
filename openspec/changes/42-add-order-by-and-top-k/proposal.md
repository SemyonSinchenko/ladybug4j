# Proposal

Depends on: 41-add-distinct.

## Why

ORDER BY with and without LIMIT is a core read construct. Top-k is the
native-optimized form chosen when a LIMIT follows the sort.

## What Changes

- **Full sort:** worker-local sorted runs with a global merge. Keys are encoded in a
  byte-comparable form for the supported types, using native null ordering and
  ASC/DESC per key.
- **Top-k:** bounded local heaps with a global merge, selected by the optimizer's
  existing top-k plan shape.
- **Tie semantics are a documented contract:** when ordering is not total, any member
  of the semantically valid tied set is correct. Tests and compatibility comparisons
  accept the tie set rather than one native choice.
- Run memory is leased from `EXECUTION`. The spill hook reports "not yet spillable"
  until change 47.
- **Tests:** keys of every supported type, nulls, mixed directions, ties, `SKIP` and
  `LIMIT` combinations, multiple workers, and allocation budgets.

## Non-goals

External sort (change 47).

## Capabilities

### New Capabilities
- `processor/order-by`: sort and top-k semantics, key encoding, and the tie contract.

### Modified Capabilities
- `processor/pipeline-runtime`: `OrderBy` implemented.

## Impact

`processor`.
