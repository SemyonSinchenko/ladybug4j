# Proposal

Depends on: 111-add-variable-length-paths, 149-add-rebuilt-temporal-adjacency.

## Why

This is the central test of the thesis on temporal graphs (hypothesis H3 of change 103).

A time-respecting path is a path whose consecutive edges satisfy a pairwise condition,
usually increasing timestamps, often with a maximum gap or a total window. Money that
moves through accounts follows such paths, and so do infection chains and supply
flows. Native Ladybug accepts only predicates on single elements inside a recursive
pattern. Pairwise conditions must be written as quantifiers over `rels(p)`, for example:

```cypher
MATCH p = (a:Account)-[:Transfer*2..4]->(b:Account)
WHERE all(i IN range(1, length(p) - 1)
          WHERE rels(p)[i].ts < rels(p)[i + 1].ts)
RETURN a.id, b.id, count(*)
```

Natively, this enumerates every path up to the bound and then filters. The number of
enumerated paths grows with the degree raised to the bound. The number of
time-respecting paths is usually orders of magnitude smaller. CSR and factorization
cannot help, because the condition couples successive levels of the recursion.

The temporal-graph literature solves this by carrying state through the expansion (Wu
et al., "Path Problems in Temporal Graphs", VLDB 2014; Xuan et al., "Computing shortest,
fastest, and foremost journeys in dynamic networks", 2003). A frontier entry is
(node, arrival time) instead of a node. A step only follows edges that respect the
condition. For existence and earliest-arrival forms, dominated entries are pruned.

The semantics stay identical to native: the same rows, the same multiplicities, the same
errors. Only the evaluation strategy changes, and only for predicate forms the rewrite
recognizes.

## What Changes

- **Recognized forms**, pinned by binder and planner golden tests; `design.md` lists
  them with their exact native semantics:
  - `all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'x')[i + 1] <op>
    properties(rels(p), 'x')[i])`, with `<op>` one of `<`, `<=`, `>`, `>=`, either operand order
    (`rels(p)[i].x` does not parse at the tag);
  - gap bounds, e.g. `rels(p)[i + 1].ts - rels(p)[i].ts <= $gap`, conjoined inside the
    same quantifier;
  - total-window bounds over the first and last relationship, e.g.
    `rels(p)[length(p)].ts - rels(p)[1].ts <= $window`, and bounds on the first edge;
  - only error-free conjuncts; a declined form keeps its post-filter and `EXPLAIN` says
    why.

  Any other predicate over `rels(p)` or `nodes(p)` keeps the native evaluation order, as a
  post-filter over enumerated paths.
- **Rewrite:** a recognized conjunct is removed from the post-filter and becomes a step
  predicate of the recursive extend.
  - The frontier carries the last relationship's property value, and the window start
    when needed, as a fixed-width state tuple (change 110 hooks).
  - The edge-step kernel tests each candidate edge against the entry's state, as a
    build-time or generated kernel (change 107 modes). Natively independent
    per-element predicates are fused into the same kernel.
  - With a time-ordered adjacency (change 149), a step reads only the edges after the
    entry's arrival value, by binary search.
- **Result forms and their algorithms**, each proven equal to enumerate-then-filter in
  `design.md`:
  - **Counting and endpoint forms** (`count(*)`, `RETURN a, b`, grouped counts):
    multiplicity-carrying frontier entries keyed by (node, state). Entries with equal
    state merge by adding multiplicities, so paths are never enumerated one by one.
  - **Existence forms** (`EXISTS`, `LIMIT 1`, `count(*) > 0`): dominance pruning. For
    an increasing condition without an upper gap bound, an entry with a later arrival
    at the same node is dominated by an earlier one.
  - **`TRAIL` and `ACYCLIC`:** the rewrite applies only where the uniqueness check can
    be kept exactly. Otherwise the query uses the unrewritten plan, and `EXPLAIN` says
    why.
- **Visibility:** `EXPLAIN` shows the rewrite, the state tuple and the chosen algorithm.
  The profile reports frontier sizes per level, merged entries, pruned entries and
  edges skipped through the ordered adjacency.
- **Safety:** state tuples are bounded fixed-width primitives, and frontier memory is
  leased from `EXECUTION` with the change 110 bounds. Cancellation and early completion
  reach every level. There are no per-path or per-edge Java objects.
- **Tests:**
  - for every recognized form and result form: differential results against
    enumerate-then-filter, run on in-memory graphs small enough to enumerate (cycles,
    parallel edges, equal timestamps, nulls in the property, bounds 1..k), with
    seeded random graphs;
  - forms that must not be rewritten;
  - native compatibility on the change 103 class C queries;
  - allocation budgets per level.
- **Measurement:** class C queries in every mode against native in the same session,
  recorded in `design.md`. The generated step kernel, dominance pruning and the ordered
  adjacency move to a follow-up (design D7).

## Non-goals

New syntax; temporal shortest paths (fastest or foremost journeys) as named functions,
which a later change may add after change 152; persisted temporal indexes.

## Capabilities

### New Capabilities
- `graph/time-respecting-expansion`: recognized forms, the rewrite, the state-carrying
  frontier, result-form algorithms and their equivalence obligations.

### Modified Capabilities
- `optimizer/graph-aware`: the path-predicate rewrite.
- `processor/pipeline-runtime`: recursive extend with step state.

## Impact

`binder`, `optimizer`, `planner`, `processor`, `graph`, `codegen`.
