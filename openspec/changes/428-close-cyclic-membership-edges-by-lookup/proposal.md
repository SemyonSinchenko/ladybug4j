# Proposal: Close cyclic membership edges by lookup

Status: draft stub from the SNB BI gap analysis against DuckPGQ (2026-12-28); scope to be designed.

## Why

bi17 (SNB SF0.1, laptop about 460-740 ms; AWS run 737 ms, DuckPGQ 19.7 ms, Neo4j 9.2 ms) is a
cyclic pattern: `forum1-[:HAS_MEMBER]-person2<-comment-[:REPLY_OF]->message2->person3-[:HAS_MEMBER]-forum1`.
The chosen plan expands `forum1` to all its members as `person2` (242,185 rows in one pipeline,
the most expensive one) and only then joins the tagged comments on `(comment, person2)`. DuckPGQ
starts from the few tagged replies, reaches `person2` through them, and checks
`(forum1, person2)` and `(forum1, person3)` as two-key membership lookups (closing edges). For the
published bindings the result is empty, so a selective start decides almost all of the cost.

## What Changes

- Find why join order prefers the `HAS_MEMBER` expansion (estimates of the tag-side chain, the
  closing-join candidate `PlanBuilder.closingJoin`, intersections) and make the closing form win
  where it is cheaper; consider an edge-existence probe (CSR lookup of a known pair) as a
  closing operator.
- Measure bi17, the LSQB cycles and every corpus query whose plan changes.

## Findings (2026-12-28, SNB SF0.1, laptop, warm, 12 workers)

- The costliest pipeline (about 270 ms wall) scans all 1,639 `person2`, expands `HAS_MEMBER`
  (48,437 rows), probes the `forum1` build (2,011 forums, about 5 comments each) and yields
  242,185 rows, which are filtered and then built keyed by `(comment, person2)`.
- The estimator puts that build at 2,006 rows; it holds about 232,000. The miss is a correlation
  the independence assumption cannot see: `person3` belongs to large forums, so the forums that
  survive the `person3` side are exactly the ones with many members.
- A second pipeline (about 51 ms) scans the `REPLY_OF` of all 163,000 comments to find the 5
  replies to the 3 tagged messages; a mask from the message side would bound it.
- The cheaper order starts at the tagged comments (5), reaches `person2` as their creator, and
  closes `(forum1, person2)` membership as a two-key lookup with the `HAS_MEMBER` side masked by
  the few `forum1` candidates.
- Both routes are large planner work: an edge-pair existence probe with enumerator candidates,
  or SIP-aware costing of the two-key closing join together with a correlation guard on the
  membership estimate. Not started; the maintainer chooses the route.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model` (join order), possibly `processor` (pair-existence probe)

## Impact

`planner` (`JoinOrderEnumerator`), `optimizer`.
