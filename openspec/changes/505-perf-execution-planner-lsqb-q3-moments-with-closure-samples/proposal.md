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

## Evidence (2027-01-01, laptop, LSQB SF1, subplan trace and exact counts)

Subplan cardinalities from the join-order trace against exact counts of the same subgraphs (the
trace retains several plans per subgraph; their range is shown):

| subgraph | true rows | default | moments | moments + closure samples |
|---|---|---|---|---|
| `knows` triangle | 3,107,478 | 45,258-69,650 | 45,258-269,467 | 2,798,663-10,827,570 |
| + person3's city and country | 3,107,478 | 45,258 | 45,258 | 2,798,663 |
| + person2's city in that country | 1,081,028 | 407-1,330 | 407-4,525 | 746,198-746,201 |
| + person1's city in that country (q3) | 753,570 | 3-11 | 3-40 | 198,942 |

Two terms are off, and neither is a moments term:

- the triangle closure is about 69x low (45,258 against 3,107,478): the independence closure of
  the cycle, which closure samples correct (0.90x);
- the same-country condition is about 39x too selective: person2's city in person3's country keeps
  0.009 of the rows by estimate (about 1/111 countries) and 0.348 in fact, because `knows` is
  strongly country-correlated. The condition closes a second cycle (person2, city2, country,
  city3, person3), so closure samples correct it too (0.267).

So "moments alone must not pick the q3 plan" would need a correlation estimate for cycles through
a shared node, which is what `ClosureSampleEstimates` already provides; a fix inside the moments
term alone would not reach either error. The default rules carry the same two errors and still pick the faster
plan. The choice between the options stays with the maintainer.

## Impact

`optimizer` (`CardinalityEstimator`, join order).
