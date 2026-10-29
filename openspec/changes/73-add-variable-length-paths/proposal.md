# Proposal

Depends on: 72-add-gds-frontier-framework.

## Why

Variable-length relationship patterns (`-[:R*1..3]->`) are a core Cypher read feature and run on the GDS framework natively (`recursive_extend`).

## What Changes

- Bind, plan and execute variable-length patterns with native semantics: bounds,
  direction, relationship-uniqueness (trail) semantics, path multiplicity, and
  `RECURSIVE_REL` values as results where the type change has landed (otherwise the
  stable diagnostic).
- The native recursive-extend operator shape on the change 72 framework.
- **Tests:** bounds, cycles, direction, multiplicity, empty results, plus a
  compatibility subset.

## Non-goals

Shortest paths (change 74).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `processor`, `graph`.
