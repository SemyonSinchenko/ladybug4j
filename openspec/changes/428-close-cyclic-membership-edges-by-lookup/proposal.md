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

## Capabilities

### Modified Capabilities
- `optimizer/cost-model` (join order), possibly `processor` (pair-existence probe)

## Impact

`planner` (`JoinOrderEnumerator`), `optimizer`.
