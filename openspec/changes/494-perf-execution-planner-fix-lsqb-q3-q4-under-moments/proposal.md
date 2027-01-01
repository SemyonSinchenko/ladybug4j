# Proposal: Fix LSQB q3 and q4 under degree moments

Status: draft stub, from the degree-moments rerun gate (2026-12-31, maintainer request: make
`DegreeMomentEstimates` a default); not implemented; unplaced.

## Why

The rerun of change 133's gate on the current engine (AWS c7i.4xlarge, C1E and C6 idle states off,
LSQB SF1, adaptive, 1 and 8 workers, 4 rounds, noise cell 0.98-1.00, checksums equal):

| Query | default ms (1 / 8 workers) | moments | moments + `NegatedEdgeDensity` | + `ClosureSampleEstimates` |
|---|---|---|---|---|
| lsqb-q3 | 2,273 / 351 | 1.49 / 1.49 | 1.49 / 1.51 | 0.44 / 0.42 |
| lsqb-q4 | 158 / 21.3 | 1.81 / 1.88 | 1.83 / 1.86 | 1.81 / 1.88 |
| lsqb-q8 | 8,446 / 1,275 | 1.49 / 1.68 | 1.09 / 1.11 | 1.10 / 1.11 |

- **q4** is a star around `message` (tag, creator, likers, replies) counted with `count(*)`. Both
  plans are one pipeline over `Message`; moments only reorders the extensions (default: replies,
  likers, tag, creator; moments: replies, creator, tag, likers). The 1.8x is the cost of that order,
  which the cost model does not see: a to-one or narrow extension before a wide one.
- **q3** is a triangle of `knows` with each person located in a city of one country. Moments
  replaces the default's intersections over persons with a plan whose intersection over cities
  runs per triangle, and is 1.49x. With `ClosureSampleEstimates` it is 0.42x the default: the cycle
  correction fixes it, so the question is whether moments may become a default only together with
  that rule, or whether moments alone must not pick the q3 plan.

## What Changes (candidate)

- q4: profile both orders, find which costs differ (flattening, list lengths kept unflat, the
  aggregate's count over factorized lists), and teach the estimator or the extension order the
  real cost; check against native's order.
- q3: attribute moments' estimate of the per-triangle city intersection against the true count;
  decide with the maintainer between turning moments and `ClosureSampleEstimates` on together and
  fixing moments alone.
- Gate on LSQB SF1 q1-q9 and the other screened queries, with a noise cell.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model` (degree-moment estimates, extension order)

## Impact

`optimizer` (`CardinalityEstimator`, join order).
