# Design

## Context

Native `v0.22.1` parses four shortest-path kinds: `* SHORTEST`, `* ALL SHORTEST`, `* WSHORTEST(key)`
and `* ALL WSHORTEST(key)` (`Cypher.g4` `iC_RecursiveType`). Each runs as a recursive-join
function: `SINGLE_SP_PATHS`/`DESTINATIONS`, `ALL_SP_PATHS`/`DESTINATIONS`,
`WEIGHTED_SP_PATHS`/`DESTINATIONS` and `ALL_WEIGHTED_SP_PATHS`
(`query_rel_type.cpp`). Projection push-down swaps a paths function for its destinations variant
when the path value is unused. Native's rules, read at the tag:

- **Binding** (`bind_graph_pattern.cpp`):
  - every shortest kind has the acyclic semantic;
  - `SHORTEST` and `ALL SHORTEST` need lower bound 1, failing with "Lower bound of
    shortest/all_shortest path must be 1.";
  - the weight is a property of the intermediate relationship, of an integer, `FLOAT` or `DOUBLE`
    type;
  - a hidden `<name>_cost` `DOUBLE` is what `cost(e)` returns.
- **Unweighted search** is level-synchronous BFS: a node is first reached at its shortest level,
  and `ALL SHORTEST` keeps every parent at that level. `SHORTEST` keeps the first parent, so which
  tied path it returns depends on the scan and thread order.
- **Weighted search** relaxes costs in place over at most `upperBound` frontier rounds, comparing
  doubles exactly. It ignores the lower bound, and rebuilds a path by following parents until a
  zero cost.
- **Weights:** a negative weight fails at run time with "Found negative weight `<w>`. This is not a
  supported weight for `<function>`". A null weight is not checked: the raw slot is read.
- **Node predicates:** the path-node mask skips failing neighbours during the search, so a failing
  node is not even a destination.

Ladybug4j's parser rejected the four kinds (`RECURSIVE_RELATIONSHIP`); later stages never saw them.

## Goals / Non-Goals

**Goals:** native's four kinds with native's binding, error texts and results, wherever native's
result is defined.

**Non-Goals:**

- The destinations-only fast path. Rows are the same, so it is a later optimization.
- Shortest paths inside subqueries and optional matches. Both stay rejected, as every recursive
  relationship is there.

## Decisions

### D1. Parser and binder

- **Parser.** The kinds transform as recursive relationships. `RecursiveRelPatternInfo` carries
  the `WSHORTEST` key. `RECURSIVE_RELATIONSHIP` (code 61) and the parser's pattern category, which
  had no other member, are retired with its `UnsupportedPatterns` entry. The parser corpus entry
  becomes two parsed entries, regenerated against the native oracle.
- **Binder.** A new `RecursiveSearch` records the kind on `RecursiveInfo`, with the weight property
  and a virtual `_COST` `DOUBLE` property, which `cost(e)` returns. `PathSemantic.of` maps every
  shortest kind to `ACYCLIC`, as native does. The weight-type check and messages are native's.

### D2. Lower bound of the weighted kinds

Native ignores the lower bound of `WSHORTEST` and `ALL WSHORTEST`, so `WSHORTEST 2..3` silently
behaves like `1..3`. Ladybug4j does not ignore clauses. The weighted kinds fail like the unweighted
ones, with "Lower bound of weighted shortest path must be 1.". The alternative was to honour the
bound, which defines a result native never computes.

### D3. Unweighted kinds on the frontier runtime

A first-visit run already reaches every node at its shortest level. With parent recording it keeps
every edge of that level: exactly the parent graph of the node's shortest paths. `RecursiveRun`
used to forbid recording under first visits; that restriction is lifted.

- `ALL SHORTEST` enumerates every recorded path.
- `SHORTEST` reports the first path to each destination (`PathEnumerator`'s new one-path flag), as
  native returns one path. The spec leaves unspecified which one, as native's choice depends on
  thread order.

A node predicate holds for intermediate nodes in every recursive pattern of Ladybug4j
(`pipeline-runtime` "Recursive node predicates on intermediate nodes"). Under first visits it must
act during the search, not only at enumeration: otherwise a failing node reached first would hide
a longer valid path. `FrontierRuntime.expandOnly` therefore restricts expansion above the sources:
a failing node is reached and recorded as a destination, but never expanded. Native drops it as a
destination too. Ladybug4j keeps its own rule for every recursive relationship, and native's tests
(`shortest_path_node_filter.test`) filter destinations by the same predicate, so they agree.

### D4. Weighted kinds: an exact search within the hop bound

Native's in-place relaxation mixes paths of different rounds. With the hop cap, its result is
neither the cheapest path within the bound nor stable across threads.

`WeightedShortestSearch` (graph module) defines the result instead: the lowest total weight over
every path of at most `upperBound` hops. It runs one source at a time:

1. Round `k` expands the states created in round `k - 1` and collects every candidate arrival.
2. A node then takes the round's lowest candidate, but only when it is lower than every cost the
   node reached in fewer hops (equal is enough under `ALL`).
3. A state that is not lower is dominated: the same extension of the cheaper, shorter state reaches
   the same nodes within the bound at no greater cost. So dropping it keeps the result exact.
4. Each kept state records every candidate edge of the round's minimum, and paths are rebuilt
   along these records.

Two of native's defects follow from this and are not reproduced:

- Native rebuilds a path by stopping at the first zero cost, which truncates paths that start with
  zero-weight edges.
- Under `ALL`, a path that repeats a node over zero weights is dropped, as the acyclic semantic
  requires.

For `WSHORTEST`, the first state that sets a node's best cost wins.

- **Weights.** Weights are read as `DOUBLE` (unsigned 64-bit exactly). A negative one fails with
  native's text and function name: `WEIGHTED_SP_DESTINATIONS` when the path is not used,
  `WEIGHTED_SP_PATHS` when it is, `ALL_WEIGHTED_SP_PATHS` always for `ALL`. The graph module throws
  its own `InvalidWeightException`; the processor reports it as a native runtime error. A null
  weight fails the same way ("Found null weight."), because native's result is undefined there.
- **Memory.** Node columns, states, records and candidates are off-heap columns leased from the
  governor and grown geometrically.
- **Emission.** The coordinator emits each source's paths before the next source runs; the
  extend's cost column is last.

Alternatives considered:

- Dijkstra without the hop cap: it ignores the bound.
- Native's in-place rounds: thread-dependent and inexact.
- A full per-level dynamic program: exact, but it keeps states that domination already rules out.

### D5. Planner and physical plan

The logical recursive extend reads the kind and weight from `RecursiveInfo`:

- Explain prints `*l..u KIND(w)` in place of the semantic.
- The schema appends the cost after the length and element IDs.
- `PhysicalMapper` makes every shortest kind a recording extend. A weighted one projects each
  step's weight column and passes a `RecursiveExtend.Shortest` with the per-step columns and types.

The planner's placeholder label for the native `GROUPED_REACHABLE_COUNT` operator was "shortest
paths". It becomes "grouped reachable counts", which is what that operator is.

## Risks / Trade-offs

- [Thread-dependent native choice] `SHORTEST` and `WSHORTEST` may return a different tied path
  than native. → The spec leaves the choice unspecified. Tests check membership in the tied set.
- [Weighted search on one thread] The coordinator runs it, as for time-respecting paths. →
  Acceptable for parity; parallel sources are a later optimization.

## Gate (task 3.2)

`check` ran on a c7i.4xlarge host on 2026-12-09. It passed except for:

- `checkDatasetManifest`, which fails at HEAD too;
- `SpillAllocationTest`, which passes alone;
- `pythonTest`, because of the host's Python environment.

The Python suite ran in the container against the host's vendored jar: 838 passed, 1 skipped.
The shortest-path query tests ran with 1 and 3 workers. The parser corpus was regenerated against
the pinned native oracle, and its checker passes (207 entries). No performance gate: the change adds
operators, and its weighted search runs on the coordinator, as the time-respecting search does.
