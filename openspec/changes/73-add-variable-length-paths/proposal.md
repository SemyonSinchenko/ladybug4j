# Proposal

Depends on: 95-add-recursive-extend-runtime, 93-add-nested-value-vectors.

## Why

Variable-length relationship patterns (`-[:R*1..3]->`) are a core Cypher read feature and run on the GDS framework natively (`recursive_extend`).

## What Changes

- Bind, plan and execute variable-length patterns with native semantics: bounds,
  direction, relationship-uniqueness (trail) semantics, path multiplicity.
- The native recursive-extend operator shape on the minimal recursive runtime of
  change 95.
- `RECURSIVE_REL` (path) values as results, with the native struct-of-lists shape on
  the nested vectors of change 93.
- Unlabeled and multi-label patterns over several relationship tables (for example
  `(:City)-[*1..2]->(:Country)` across `CityIn` and `StateIn`).
- **Tests:** bounds, cycles, direction, multiplicity, empty results, multiple
  relationship tables, plus a compatibility subset.

## Non-goals

Shortest paths (change 74).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `processor`, `graph`.
