# Proposal: Sample negated edge shares

Status: draft stub, from change 415 (2026-12-31); not implemented; unplaced.

## Why

Change 415 added the opt-in rule `NegatedEdgeDensity`: join order estimates a filter `NOT (a)-[r]-(b)`
between two bound nodes as keeping `1 - edges(r) / (|a| * |b|)` of its input instead of native's
0.1. The share assumes the two nodes independent. On LSQB q8 (SF1) the pattern before correlates
them: a reply's tags and its parent post's tags overlap, and the negated edge keeps 7,242,906 of
8,694,715 rows (0.83) where independence says 0.9999. With `DegreeMomentEstimates` and the rule, q8
is 1.11x the default plan's time at 1 and 8 workers on AWS (moments alone 1.52x and 1.71x); see
`openspec/history/measurements.md`, "414, 415". The rest of that gap may be this correlation, or
costs that do not see the mark join's probe-to-build mask.

## What Changes (candidate)

- Sample the negated edge's share over the pattern before it, as `ClosureSampleEstimates` samples
  cycles: a bounded number of start nodes, the paths they reach, and how many of them close the
  negated edge; use the sampled share where it differs from independence.
- First attribute the remaining 1.11x of q8 (profile the moments-and-density plan against the
  default), so the sample is built only if the share is the cause.
- Gate on LSQB q8 with and without `DegreeMomentEstimates`, with a noise cell.

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `optimizer/cost-model` (filter selectivity, statistics sampling)

## Impact

`optimizer` (`CardinalityEstimator`, statistics collection).
