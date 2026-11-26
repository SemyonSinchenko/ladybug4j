# Proposal

Depends on: 135-16-investigate-extend-kernel-binding-cost (extends own their error-free predicates,
interpreted or as generated stages); 145-1-add-relation-predicates-to-extends (bound-side relation
predicates in extends); 146-migrate-semantic-oracle-tests (its predecessor in the order). It adds
window-bounded reads to owned extend predicates: when a time-ordered adjacency exists for an owned
range conjunct's property, the extend reads only the edges inside the conjunct's range, and the other
owned predicates never run on edges outside it.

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

Change 103 recorded H1 as `rejected` by the strict rule of `benchmark/temporal-workload`: native
keeps min/max statistics on relationship columns. Its own provenance note
(`fixtures/native-v49/provenance/temporal-hypotheses-native-facts.md`) adds that the skip unit is a
whole node group, so in practice it skips nothing for a window inside the data's range. Change 135.2
measured exactly that: native's `PROFILE` of `a01` emits all 10,036,794 edges with their properties
from `SCAN_REL_TABLE`. On 2026-11-25 the maintainer kept this change on those facts; change 103's
experiment did not test the practical case. The change rests on the practical fact: a window inside
the data's range reads every edge of every bound node.

## What Changes

- **Rebuilt temporal adjacency** per (relationship table, direction, timestamp-like
  property). It holds, for each source node, its edges sorted by the property, as
  primitive SoA buffers:
  - property values;
  - edge positions in the native CSR, so every other property still decodes from
    native columns;
  - neighbor IDs;
  - per-node offsets.

  Nulls sort last, as native ascending order puts them, and ties keep native adjacency
  order. A null never satisfies a range conjunct.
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
  - an extend that owns a range conjunct (`t.ts >= x`, `t.ts < y`, with literal or parameter
    bounds) on the property narrows each bound node's edges by binary search, reads the native
    positions inside the range in ascending native order, and runs its other owned predicates and
    its property decode only on them;
  - change 150 uses the order for time-respecting expansion through the same per-node range
    search.
- **Disclosure:** `EXPLAIN` and profiles report the access path as `REBUILT`
  (temporal adjacency) or `SCAN`, never as native. Row results and their order are identical to
  the plain extend's, because each range is read in ascending native position. When the structure
  is unavailable at run time (memory denied, evicted, build timed out), the extend reads every edge
  as before and the profile reports `SCAN`.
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
- **Measurement:** the class A window queries with narrow and wide windows, against the plain
  extend and native, recorded in `design.md`. Class B pair windows compare two edges of one path and
  become bound-side ranges only with change 159's chain plan; they stay controls here.

## Non-goals

Persisting the structure; secondary sort keys; reading a node's edges in property order for
`ORDER BY ... LIMIT` per bound node (it needs ordered decode of string columns; a follow-up may propose
it); class B pair windows (change 159); non-temporal properties beyond what the same code supports for
free (integer and `DATE` properties work through the same path, `DOUBLE` and `INTERVAL` do not).

## Capabilities

### New Capabilities
- `storage/rebuilt-temporal-adjacency`: build, accounting, validation, lifetime and
  disclosure.

### Modified Capabilities
- `optimizer/graph-aware`: access-path choice for windowed extend.
- `storage/native-csr-scan`: range-bounded expansion returns the plain extend's rows in adjacency
  order.
- `benchmark/perf-harness`: the engine option that switches temporal adjacency for ablations.

## Impact

`storage`, `optimizer`, `processor`, `main` (option). Support-matrix: a new `REBUILT`
access-path entry.
