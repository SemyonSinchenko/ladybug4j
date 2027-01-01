# Proposal: LSQB q3 under degree moments, with or without closure samples

Status: draft stub, split from change 494 (2027-01-01); a decision for the maintainer; unplaced.

## Why

The rerun of change 133's gate (AWS c7i.4xlarge, C1E and C6 off, LSQB SF1, adaptive, 4 rounds,
noise 0.98-1.00) measured lsqb-q3 at 1.49x the default under `DegreeMomentEstimates` at 1 and 8
workers, and 0.44x / 0.42x with `ClosureSampleEstimates` as well. q3 is a `knows` triangle whose
persons are located in cities of one country: moments replaces the default's intersections over
persons with a per-triangle intersection over cities; the cycle correction fixes it. Change 494
(`EmptyListCosts`) does not change q3's plan.

## What Changes (candidate)

- Decide with the maintainer: moments become a default only together with
  `ClosureSampleEstimates`, or moments alone must not pick the q3 plan.
- For the second: compare moments' estimate of the per-triangle city intersection with the true
  count on LSQB SF1, and correct the term that is off.

## Impact

`optimizer` (`CardinalityEstimator`, join order).
