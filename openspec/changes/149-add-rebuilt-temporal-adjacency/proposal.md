# Proposal

Depends on: 135-2-add-extend-step-kernels (formerly change 148). It adds window-bounded decode to
those kernels: when a time-ordered adjacency exists for a predicate's property, the kernel is told
the qualifying neighbor range and is never run on edges outside it.

## Why

Hypothesis H1 of change 103: native CSR keeps each node's adjacency in insertion order
with no statistics on relationship properties. A time-window predicate therefore reads
every edge of every bound node. On transaction graphs, hub accounts carry millions of
timestamped edges while a query asks for one day, so the cost is proportional to
history, not to the window.

Ladybug4j cannot change the native file. It can do for adjacency what it already does
for indexes: build a derived, in-memory structure, disclose it, account for it and
evict it. A time-ordered adjacency turns a window predicate into two binary searches
per bound node.

This change is kept only if change 103 confirmed H1 at the tag. If H1 was rejected,
this change is closed with that reference.

## What Changes

- **Rebuilt temporal adjacency** per (relationship table, direction, timestamp-like
  property). It holds, for each source node, its edges sorted by the property, as
  primitive SoA buffers:
  - property values;
  - edge positions in the native CSR, so every other property still decodes from
    native columns;
  - neighbor IDs;
  - per-node offsets.

  Nulls sort first, following native null order, and ties keep native adjacency
  order.
- **Lifecycle:**
  - built lazily on first use, or eagerly by a database option naming relationship
    properties;
  - leased under the `DERIVED` pool of the memory manager, evictable, rebuilt on next
    use (`Evicted indexes rebuild on next use`), pinned by readers;
  - validated before publication;
  - cancellation-safe.

  It reuses the rebuilt-index machinery of change 10 and the change 33 accounting.
  There is no Java object per edge.
- **Use:**
  - an extend whose change 135.2 kernel contains a range predicate on the property
    narrows each node's neighbor range by binary search, then runs the remaining
    kernel only inside the range;
  - `ORDER BY t.ts LIMIT k` per bound node reads in order;
  - change 150 uses the order for time-respecting expansion.
- **Disclosure:** `EXPLAIN` and profiles report the access path as `REBUILT`
  (temporal adjacency) or `SCAN`, never as native. Row results are identical. Output
  order may change only where Cypher leaves order unspecified, and the result-ordering
  requirement is reviewed for that case.
- **Cost model:** the optimizer uses it when the estimated window selectivity and the
  build cost justify it. The build cost is reported, and the thresholds are recorded in
  `design.md`.
- **Tests:**
  - differential against plain extend with the same predicate;
  - ties, nulls, empty adjacency, both directions;
  - eviction and rebuild under pressure;
  - concurrent build requests;
  - cancellation during build;
  - allocation budgets.
- **Measurement:** class A and class B queries with narrow and wide windows, against
  plain extend kernels and native, recorded in `design.md`.

## Non-goals

Persisting the structure; secondary sort keys; non-temporal properties beyond what
the same code supports for free (any fixed-width orderable property works, but only
temporal ones are planned).

## Capabilities

### New Capabilities
- `storage/rebuilt-temporal-adjacency`: build, accounting, validation, lifetime and
  disclosure.

### Modified Capabilities
- `optimizer/graph-aware`: access-path choice for windowed extend.
- `processor/pipeline-runtime`: `Result ordering` review for range-bounded extend.

## Impact

`storage`, `optimizer`, `processor`, `main` (option). Support-matrix: a new `REBUILT`
access-path entry.
