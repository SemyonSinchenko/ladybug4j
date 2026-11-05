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
  change 110. The per-element relationship predicate runs through the edge-step hook as
  a borrowed kernel: the build-time generated kernels of change 105, whatever the
  change 107 mode. Fused edge-step stages are changes 134 and 136.
- Path enumeration for `TRAIL`, `ACYCLIC` and node predicates: the runtime records
  parents, as native `BFSGraph` does, and the operator enumerates paths from them with
  native's output checks.
- Named paths (`p = (a)-[*1..3]->(b)`) bind so that `length(p)` works.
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
- `parser/cypher`, `binder/query-binding`, `planner/logical-query`,
  `optimizer/graph-aware`, `graph/recursive-runtime`, `processor/pipeline-runtime`.

## Impact

`parser`, `binder`, `function`, `planner`, `optimizer`, `graph`, `processor`, `main`
(tests and the support registry). Support-matrix: a new implemented
recursive-extend operator entry, whose scope text states the path-value limit and the
shortest-path limit; the binder, planner and graph scope texts change with it.
`support-matrix.json` has no QUERY level for features (it exists only for types), so
"moves to QUERY" means implemented contract entries.
