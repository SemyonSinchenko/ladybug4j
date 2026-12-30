# Proposal: Extend to-one relationships as columns of the bound group

Status: draft stub, from the maintainer's question about `custom/scan/sc2` (2026-12-29). Not
implemented; unplaced.

## Why

An extension flattens its bound group in place (`ScanRelTable` with `flatBound`, native's in-place
flatten) and serves one bound node per output batch. A relationship whose bound nodes have at most
one neighbour therefore turns every input row into its own batch, and every operator above runs once
per row.

`custom/scan/sc2` of the benchmark repository:

    MATCH (m:Post:Comment)-[:HAS_CREATOR]->(p:Person)
    RETURN count(*) AS messages, min(m.length) AS minLength, max(m.length) AS maxLength

Laptop, LDBC-shaped SF1 of this repository (`postHasCreator | commentHasCreator` in place of the
`HAS_CREATOR` group), 12 workers, adaptive, warm, one profiled run after four warm-ups:

| query | wall | CPU | batches in pipeline 0 |
|---|---|---|---|
| sc2 | 184 ms | 2.0 s | 9,170,308 (the rel scan 3,055,774 for 3,055,774 rows) |
| the same aggregate without the extension | 5.8 ms | 40 ms | 4,482 |

About 0.65 us of CPU per row is per-batch overhead: the rel scan's serve per parent
(`serveParent` and `publishSingle`), the projection and the aggregate once per batch. With two
scans (the group's two tables) the window serving of `ScanRelTable` is off as well (it requires one
scan), though it would only batch the decoding, not the output.

`custom/scan/sc4` (`(c:Comment)-[:HAS_CREATOR]->(p:Person)`, min and max of properties of both
ends) shows the planning side. Native planning never reads a neighbour's properties after an
extension, so with properties on both ends one end comes through a hash join. Today's plan scans
`Person` (9,892 rows), extends backward (full batches, about 180 neighbours per bound person),
accumulates, and joins a scan of all 2,052,169 comments on `c._ID`: 117 ms wall in three pipelines
on the laptop (12 workers), the join probe 379 ms and the semi masker 411 ms of CPU. Under the native
cost model the two directions tie: the chosen plan costs 6,186,183 at planning; the forward plan (scan
`Comment`, extend to `p`, join a build of the 9,892 persons on `p._ID`) costs about the same by the same
formulas (computed by hand, not printed by the enumerator, which retained 2 plans), since
the model counts the forward extension's 2 M output rows but no per-batch cost. With a to-one
extension the forward plan runs in full batches with a 9,892-row build, and the cost model must say so
for the planner to pick it.

The same plan shows a separate defect, left to its own draft: the SIP optimizer masks the comment
scan because the probe's cardinality (9,892, its flat tuples) is below the build's, but the probe
carries all 2,052,169 comment IDs in its unflat group, so the mask is fully dense (`maskDensity=1.0`)
and costs 411 ms of CPU for nothing.

Foreign-key relationships are to-one in the forward direction: in LDBC `HAS_CREATOR`,
`IS_LOCATED_IN`, `CONTAINER_OF`, `REPLY_OF`, `HAS_MODERATOR`. An earlier answer to the same cost was
narrower: change 096 carries a degree as a column of full bound batches, but only for keyed
`count(*)` under `DegreeCounts`.

## What Changes

A **to-one extension** keeps its bound group unflat. For each bound batch it reads the adjacency of
every selected bound node, writes the neighbour's internal ID and the relationship's read
properties as vectors of the bound group, at the bound node's position, and narrows the bound
selection in place to the nodes with a neighbour (inner semantics), as the degree column of change
096 does. No flatten, no second group, no copy of bound values: selections stay ordered and unique,
and every operator above sees full batches.

- **When an extension is to-one**, from exact facts only:
  1. the catalog's declared multiplicity in the extension's direction (`MANY_ONE` forward,
     `ONE_MANY` backward, `ONE_ONE` both) for every rel table the extension scans; or
  2. the degree moments of the scanned tables in that direction: all degrees are 0 or 1 exactly when
     the sum of squared degrees equals the sum of degrees. This covers stores that declare
     `MANY_MANY` (the benchmark loader declares every rel table so). The moments are computed when
     the database opens (maintainer decision, 2026-12-29), for every rel table and direction; the
     store is read-only, so they stay exact. The design measures the open-time cost on SF1 and SF10.
- **Hostile bytes:** the scan checks each bound batch's prefix offsets once per batch and fails with
  a deterministic error if a bound node has more than one neighbour; it never drops or invents a row.
- **Undirected (`BOTH`) and multi-table extensions:** a bound node may have one neighbour per
  scanned table; the extension is to-one only when at most one scanned table can hold a neighbour for
  the bound node's table (as for `HAS_CREATOR` from `Post` or `Comment`). `BOTH` is out of scope for
  the first step.
- **Pushed relationship predicates and neighbour-side masks** narrow the same selection.
- **Neighbour properties** read later (`p.firstName`) come from a node-table gather over the
  neighbour ID column of the bound group, as for any unflat ID column.
- **The join order sees the to-one form.** The direction of an extension is chosen by the join-order
  enumerator under the native cost model, which has no per-batch term, so it cannot see that a
  flattening extension pays per bound node. The to-one fact is known before join order, so the
  cost model prices a to-one extension without the flatten: its output is in the bound group, and
  the tuples a hash join above it probes are its bound rows. This is a cost change beyond native and
  is the part that changes plan choices (see sc4 below); it is gated with the scan itself.
- The optimizer marks the extension with a new physical alternative; the factorization rewriter
  places the neighbour and the relationship in the bound group instead of a new one, and adds no
  flatten for it. `EXPLAIN` shows the form (`toOne`).

Not included: multi-parent output batches for extensions with larger degrees (a neighbour group
whose rows belong to several bound nodes through `PackedChildSlices`, which today only the graph and
recursive runtimes read). That needs every relational consumer to accept a parent mapping and is
its own change if this one pays.

## Open questions

- Is a declared multiplicity enforced by native on load at `v0.22.1` (then a violation means a
  corrupt store), and what does native do on a violation at read?
- Cost of the degree-moment pass at open (decided: at open); whether a cheaper exact test of
  "degrees at most one" (the CSR header's list lengths per node group) exists for the to-one fact
  alone.
- Whether a to-one extension should also read the neighbour's properties by a node-table gather over
  its ID column instead of a hash join with the neighbour's scan (sc4's forward plan would need no
  join). That changes the enumerator beyond native and may be a second step.
- An `OPTIONAL MATCH` over a to-one relationship: the same columns with null for a bound node
  without a neighbour and no narrowing. Probably a small extension of the same form; included only
  if the design shows it is.

## Tests

- Unit: a to-one extension over declared `MANY_ONE` tables and over `MANY_MANY` tables with degrees
  0 and 1 gives the rows of the flattening plan, with empty, null-property, sliced and masked bound
  batches, pushed predicates, and 1 and 4 workers.
- A store whose table declares `MANY_ONE` but holds a node with two neighbours fails deterministically
  before any row is emitted from that batch.
- A plan test: no `Flatten` below a to-one extension, the neighbour in the bound group.
- An allocation-budget test for the new scan loop.

## Gate

AWS, LDBC-shaped SF1, 1 and 8 workers, four forks: sc2 and the LDBC queries with a to-one extension
(ic/is/bi with `hasCreator`, `isLocatedIn`, `containerOf`, `replyOf`) against the head, with a
HEAD-vs-HEAD noise cell. Expected: sc2 near the cost of the same aggregate without the extension
plus the adjacency read; sc4 planned forward; no query worse beyond noise.

## Capabilities

processor/relationship-scan (or the spec that holds the extension's in-place flatten), planner
factorization, optimizer rules; decided in the design.
