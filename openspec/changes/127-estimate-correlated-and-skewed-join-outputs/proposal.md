# Proposal

Draft stub from change 111 (2026-12-24); the maintainer places it in the order table.

Depends on: 111-cost-joins-by-estimated-batches-and-bytes (design D1, D2).

## Why

Change 111 found that the batch-and-byte cost form ranks forced-plan pairs right on exact counters but not on the
optimizer's estimates, and that native's terms lose ic04 to a tie for the same reason. The errors are all
cardinality errors, measured at SF1 on the laptop. These are planner estimates against exact counters, so they do
not depend on the host.

- ic04, the knows degree of a primary-key seed: 36.5 (the table average) against 250 for the parameter person.
- ic04, tags per post: 0.7 against 1.36. Posts without tags dilute the rate.
- ic06, `f.id <> $person`: native's selectivity is 0.1, which gives 989 rows against 9,891 actual.
- ic06, the output of a recursive extension followed by a further expansion: 52,647 estimated against 4.5 million
  actual.
- LSQB q2, the output of the two-key closing join: 4,767 estimated against 1,085,627 actual. The independence
  assumption misses the correlation between the two keys.
- q12, `IS NOT NULL`: native's selectivity is 0.1.

## What Changes

Measure each estimate correction on its own, under native's terms and under the opt-in batch-and-byte profile, over
the five pairs and change 111's 30 plan-changing queries:

- a degree estimate for a bound primary-key seed (maximum-to-average, or a percentile);
- selectivities for `<>` and `IS NOT NULL`;
- correlation-aware outputs for multi-key closing joins and intersections;
- a better estimate for a recursive extension times a further expansion.

## Impact

optimizer (cardinality estimator). This leaves the native-parity estimate path; each correction is opt-in until a
gate passes.

## Evidence from change 111's AWS gate (2026-12-24)

Rule / default over the 28 plan-changing queries (c7i, SF1, two rounds): geomean 1.49 at 1 worker, 1.22 at 8. The
losses this draft must explain first: q12 70 and 38 times, ic08 70 and 10, q01 8.1 and 7.3, q09 3.1 and 3.2 (primary-key
seed fan-out), and the not yet attributed LSQB q8 1.8 and 2.0, q2 1.2 and 1.1, ic13 2.6 and 2.1, q30 2.0 and 2.0.
The full table is in change 111's design.
