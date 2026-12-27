# Proposal

Draft stub from change 138 (2026-12-25); the maintainer places it in the order table.

Status (2026-12-27): scoped with local evidence; blocked before implementation on a maintainer
decision and on its AWS gate (see "Blocked" at the end). No code was written.

Depends on: 138-sample-closing-joins-for-closure-fractions (design D4, Gate).

## Why

With `ClosureSampleEstimates` under native costs (no `BatchAndByteJoinCost`), LSQB SF1 lsqb-q3 runs 5.4x slower at
1 worker and 19x at 8 workers than without the rule (AWS c7i host A, C1E/C6 off, interpreted, warm, one round,
session `z138-137-138`: 11,456 against 2,121 ms and 6,294 against 327 ms). With the triangle's closure corrected,
the join order joins the 1,081,028 triangle rows with `(country, city1)` on `country` alone. Independence misjudges
that skewed single-key join (111 countries, most persons in a few), so the plan builds a 131,569,598-row hash table
(about 19 GB at SF1, laptop profile in 138 D4). `DegreeMomentEstimates` with the closure rule loses the same way
(1.24 at 1 worker, 1.30 at 8). Correcting one estimate under native's cost profile exposes the next wrong one, the
class of loss recorded in 127 D4 and 133 D6.

## What Changes

- Candidate: an estimate for single-key equi-joins whose key has few distinct values, from per-value skew (the most
  frequent values of a join key, collected with the planner statistics) or from a sampled join size.
- Gate: `ClosureSampleEstimates` alone and with `DegreeMomentEstimates` no longer lose lsqb-q3 beyond noise, and the
  pairs of 138's gate keep their ratios.

## Impact

`optimizer` (cardinality estimator, planner statistics), `main` (statistics collection), optimizer cost-model spec.

## Local evidence (2026-12-27)

Laptop, SF1 database `sf1.lbdb`, explain and per-country counts only (no timed runs):

- `EXPLAIN` of lsqb-q3 with `ClosureSampleEstimates` reproduces the losing plan: a hash join on
  `country._ID` alone whose build holds the triangle rows (`city3, person3, city2, person2` payloads)
  and whose probe is `(country, city1)`. The default plan and the plans with `DegreeMomentEstimates`
  (alone or with the closure rule) never join on `country` alone.
- Per-country counts (111 countries; 1,343 cities; 11,000 persons; 1,081,028 triangle rows over 101
  countries) give, for that join, an independence estimate of 13,079,465 rows and a true size of
  131,569,598 (exactly 138 D4's figure): the true/independence ratio is 10.06. The two largest
  countries hold 595k of the triangle rows with 199 and 198 cities.
- Candidate corrections, as `nodes * sum(f * g) / (sum f * sum g)` over countries:
  - `DegreeMomentEstimates`' slot correlation (cities x cities): 6.12;
  - a chain moment (persons per country x cities): 6.03;
  - persons squared x cities: 13.51.

So the stub's first candidate, most-frequent key values collected with planner statistics, sees only
base-table distributions (cities, persons per country). The error comes from triangle density, a
property of the intermediate result that grows about quadratically with a country's population; no
base-table key statistic recovers the 10.06 without a model of the subplan. The slot correlation
already in `DegreeMomentEstimates` recovers 6.12 of it, and the closure rule with it plans a
different join order, which lost 1.24-1.30 on AWS (138 Gate). That loss has not been attributed.

## Blocked: maintainer decisions needed

1. Which mechanism to build, each with its gate on AWS (lsqb-q3 with `ClosureSampleEstimates` alone
   and with `DegreeMomentEstimates`, 1 and 8 workers, against the default and a HEAD-vs-HEAD
   noise cell):
   - (a) reuse `DegreeMomentEstimates`' single-key slot correlation inside `ClosureSampleEstimates`'
     estimator (cheap; recovers about 6 of 10 here, and the combined plan's 1.24-1.30 loss must be
     attributed first);
   - (b) a sampled join size for single-key joins over a small key domain: at planning, sample key
     values of the candidate build side's subplan (bounded rows, as the closure counts are bounded)
     and estimate `sum f * g` from the samples; the only candidate here that sees intermediate
     density;
   - (c) skew-robust costing: a penalty on single-key hash joins whose key domain is small relative
     to the build, independent of the estimate.
   Recommendation: attribute the 1.24-1.30 loss first (it is a profile of one plan, not a new
   mechanism), then (b) if it is the closing order, else (a).
2. Whether 322 stays a performance change behind opt-in rules (no default change), as 138's
   decision requires until batch-and-byte costs become the default.
