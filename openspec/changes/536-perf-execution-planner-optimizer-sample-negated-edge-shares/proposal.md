# Proposal: Sample negated edge shares (LSQB q8)

Status: draft stub, from change 492 (2027-01-02), which carried part A of its proposal here; not
implemented; unplaced.

## Why

`NegatedEdgeDensity` (on by default since change 492) estimates a filter `NOT (a)-[r]-(b)` between
two bound nodes as keeping `1 - edges(r) / (|a| * |b|)` of its input, assuming the two nodes
independent. On LSQB q8 (SF1) the pattern before the filter correlates them: a reply's tags and its
parent post's tags overlap, and the negated edge keeps 7,242,906 of 8,694,715 rows (0.83) where
independence says 0.9999. Change 492's gate (AWS c7i.4xlarge, C1E and C6 off, LSQB SF1, adaptive,
4 rounds, noise 1.00) measured q8 at 1.08x the old default at 8 workers and 1.09x at 1 worker with
the three rules (1.66x and 1.49x without `NegatedEdgeDensity`). The remaining gap was not
attributed: it may be this share or costs that do not see the mark join's probe-to-build mask.

## What Changes (candidate)

1. Attribute the remaining gap first: profile q8's plan under the default rules against the plan
   of the rules before change 492, and plan q8 with the exact share substituted.
2. Only if the share is the cause: sample the negated edge's share over the pattern before it, as
   `ClosureSampleEstimates` samples cycles (a bounded, seeded draw of start nodes, the paths they
   reach, how many of them close the negated edge), and use the sampled share where it differs from
   independence.
3. Gate on LSQB q8 and the 492 gate corpus with a noise cell, 4 rounds, 1 and 8 workers.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (negated edge density), `storage/derived-structures` (statistics sampling)

## Impact

`optimizer` (`CardinalityEstimator`, `NegatedEdgeDensity`), `main` (statistics collection).
