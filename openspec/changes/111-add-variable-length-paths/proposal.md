# Proposal

Depends on: 110-add-recursive-extend-runtime, 109-add-list-and-array-types.

## Why

Variable-length relationship patterns (`-[:R*1..3]->`) are a core Cypher read feature
and run on the GDS framework natively (`recursive_extend`). They are also the base of
the time-respecting paths of change 136, which is the main test of the thesis on
temporal graphs.

Path values (`RETURN p`, `nodes(p)`, `rels(p)` as results) need node and relationship
values (change 113) and STRUCT (change 112). This change therefore covers the patterns
whose results do not materialize a path. Change 114 adds path values.

## What Changes

- Bind, plan and execute variable-length patterns with native semantics:
  - lower and upper bounds, direction;
  - the native default path semantics and the `TRAIL` and `ACYCLIC` modifiers;
  - path multiplicity in counts;
  - the per-element recursive comprehension `(r, n | WHERE …)` of
    `iC_RecursiveComprehension`, where the predicate tests each relationship or node
    on its own.
- The native recursive-extend operator shape on the minimal recursive runtime of
  change 110. The per-element predicate runs through the edge-step hook as a borrowed
  kernel, so it is generated or interpreted under the change 107 modes.
- Results may project endpoint nodes' properties, `length(p)`, and aggregates over
  them. A query that returns or otherwise materializes a path value fails with the
  path-value placeholder diagnostic until change 114.
- Unlabeled and multi-label patterns over several relationship tables (for example
  `(:City)-[*1..2]->(:Country)` across `CityIn` and `StateIn`).
- **Tests:**
  - bounds, cycles, direction, multiplicity and empty results;
  - `TRAIL` and `ACYCLIC`;
  - per-element predicates, generated and interpreted;
  - multiple relationship tables;
  - the placeholder for path values;
  - a compatibility subset.

## Non-goals

Path values (change 114); shortest paths (change 144); pairwise path predicates
(change 136).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `processor`, `graph`. Support-matrix: variable-length patterns
move to QUERY with the path-value limit stated in their scope text.
