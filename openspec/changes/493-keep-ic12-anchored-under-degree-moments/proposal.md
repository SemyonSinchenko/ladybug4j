# Proposal: Keep ic12 anchored under degree moments

Status: draft stub, from the degree-moments rerun gate (2026-12-31, maintainer request: make
`DegreeMomentEstimates` a default); not implemented; unplaced.

## Why

`DegreeMomentEstimates` stays opt-in because two query families lose under it. The rerun of
change 133's gate on the current engine (AWS c7i.4xlarge, C1E and C6 idle states off, SF1, adaptive,
1 and 8 workers, 4 rounds, noise cell 0.97-1.02, checksums equal) puts the LDBC shape
`ic12-friend-expert-replies` at 2.49x the default plan at 1 worker and 2.68x at 8 workers
(default 133 / 124 ms, moments 332 / 331 ms); change 133 saw 2.54x. The other plan changes under
moments win: LDBC q07 0.21, temporal c03 0.17 / 0.34, ic05 0.38 / 0.47, bi06 0.67 / 0.73.

The query anchors one person by primary key, walks `knows` to the friends, their comments, the
posts they reply to, the posts' tags and the tag classes, and keeps the class `MusicalArtist`.
The default plan expands from the person (masking the tag-class extension with the one class). The
moments plan starts from the class instead: it expands every tag of the class, every post with
such a tag and every comment replying to one, builds all of them keyed by the comment's creator,
and probes that build with the person's friends. The build is independent of the anchor and
much larger than the friend side, so the moments estimates must rate the class-side chain below
the anchored chain, or the anchored chain above it.

Draft `423-seed-primary-key-chains-from-carried-values` concerns LDBC ic12 (`tag.id IN tags`), a
different shape; it is not the cause here.

## What Changes (candidate)

- Attribute the choice: print both plans' estimated and true cardinalities per join under
  moments, and name the estimate that inverts the order (a degree moment of the reverse
  `replyOfPost` or `postHasTag` direction, the class filter's selectivity, or the friend side's
  `knows` expansion from one bound node).
- Fix the estimate, not the plan: a correction keeps the winners above unchanged (q07, c03, ic05,
  bi06) and is tested by planning-cardinality assertions on a small in-memory graph with the same
  skew.
- Gate on the screened queries whose plan changes under moments (LDBC SF1, the LDBC shapes,
  temporal-medium, LSQB SF1), with a noise cell.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model` (degree-moment estimates)

## Impact

`optimizer` (`CardinalityEstimator`, degree statistics).
