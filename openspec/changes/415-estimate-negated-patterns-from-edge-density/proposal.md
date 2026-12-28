# Proposal: Estimate negated patterns from edge density

Status: draft stub from the change 322 measurement (2026-12-28); scope to be designed.

## Why

A filter `NOT (a)-[r]->(b)` over a mark join keeps one tenth of its input in planning estimates,
native's fixed guess for a predicate without statistics. A negated edge between two bound nodes
usually keeps almost every row. On LSQB q8 (SF1, laptop, one worker), `NOT
(comment)-[:Message_hasTag_Tag]->(tag1)` keeps 7,242,906 of 8,694,715 rows (83 %). Default
planning estimates the input at 2,684,582 and the output at 268,458, and still builds the 16,080
`tag2` rows. `DegreeMomentEstimates` estimates the input exactly (8,694,715), so the fixed tenth
alone (869,471) makes the filtered side the build of `HJ[comment]`: a 7.2M-row build (8.6 s) and a
19 s probe under host load. Best of two laptop passes: 6.8 s default, 10.3 s `moments`. The
correction exposes the constant, as the closure correction exposed independence in change 322.

## What Changes

- Estimate the share a negated single-edge pattern between two bound nodes keeps as
  `1 - edges(r) / (domain(a) * domain(b))`, clamped to `[0, 1]`; for the q8 edge about 0.9999.
  Consider a sampled share, as `ClosureSampleEstimates` samples cycles, where tag correlation
  makes independence too high (q8: 0.83).
- Not native, so an opt-in rule first. Gate it alone and with `DegreeMomentEstimates` on LSQB
  q1-q9, SNB and FinBench, with a HEAD-vs-HEAD noise cell; rows equal in every cell.

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `optimizer/cost-model` (filter selectivity)

## Impact

`optimizer` (`CardinalityEstimator` filter estimates, a new opt-in rule in the catalog).
