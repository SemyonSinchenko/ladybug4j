# Proposal: Sample correlations under degree moments (LSQB q3 and q8)

Status: draft stub, from change 415 (2026-12-31) and, for LSQB q3, split from change 494
(2027-01-01); not implemented; unplaced. Consolidated on 2027-01-01 from 492 (negated edge shares,
q8) and 505 (q3 under moments, with or without closure samples): both are the LSQB losses that keep
`DegreeMomentEstimates` opt-in after the maintainer's request of 2026-12-31 to turn the moment rules
on, both are correlation errors that independence estimates cannot see, and both are answered by
sampling the pattern before the condition. Part B decided by the maintainer on 2027-01-01: moments
become a default only together with `ClosureSampleEstimates`.

## Why

State of the moment rules (tree of 2027-01-01): `DegreeMomentEstimates` is opt-in. Change 493 fixed
ic12 under moments; change 414 removed the q9 loss; change 494 added the opt-in `EmptyListCosts`
(q4 0.37x) and split q3 here. The remaining LSQB losses under moments are q3 and q8.

### A. LSQB q8: the negated edge's share (from 492)

Change 415 added the opt-in rule `NegatedEdgeDensity`: join order estimates a filter
`NOT (a)-[r]-(b)` between two bound nodes as keeping `1 - edges(r) / (|a| * |b|)` of its input
instead of native's 0.1. The share assumes the two nodes independent. On LSQB q8 (SF1) the pattern
before correlates them: a reply's tags and its parent post's tags overlap, and the negated edge
keeps 7,242,906 of 8,694,715 rows (0.83) where independence says 0.9999. With
`DegreeMomentEstimates` and the rule, q8 is 1.11x the default plan's time at 1 and 8 workers on AWS
(moments alone 1.52x and 1.71x; AWS c7i.4xlarge, C1E/C6 off, SF1, adaptive, 4 rounds, noise twin
1.01); see `openspec/history/measurements.md`, "414, 415". The rest of that gap may be this
correlation, or costs that do not see the mark join's probe-to-build mask. `EmptyListCosts` left q8
level (494 gate).

### B. LSQB q3: moments only with closure samples? (from 505)

The rerun of change 133's gate (AWS c7i.4xlarge, C1E and C6 off, LSQB SF1, adaptive, 4 rounds,
noise 0.98-1.00) measured lsqb-q3 at 1.49x the default under `DegreeMomentEstimates` at 1 and 8
workers, and 0.44x / 0.42x with `ClosureSampleEstimates` as well. q3 is a `knows` triangle whose
persons are located in cities of one country: moments replaces the default's intersections over
persons with a per-triangle intersection over cities; the cycle correction fixes it.
`EmptyListCosts` does not change q3's plan.

Evidence (2027-01-01, laptop, LSQB SF1, subplan trace and exact counts; the trace retains several
plans per subgraph, their range is shown):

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
term alone would not reach either error. The default rules carry the same two errors and still pick
the faster plan.

## What Changes (candidate)

1. Decided (B, maintainer, 2027-01-01): `DegreeMomentEstimates` becomes a default only together
   with `ClosureSampleEstimates`; measure that pair, and the pair with `NegatedEdgeDensity`, on
   LDBC, LSQB and the shapes. Moments alone are not required to avoid the q3 plan.
2. For q8 (A): first attribute the remaining 1.11x (profile the moments-and-density plan against
   the default), so the sample is built only if the share is the cause. If it is: sample the negated
   edge's share over the pattern before it, as `ClosureSampleEstimates` samples cycles (a bounded
   number of start nodes, the paths they reach, how many of them close the negated edge), and use
   the sampled share where it differs from independence.
3. Gate on LSQB q3 and q8 with and without `DegreeMomentEstimates`, with and without
   `ClosureSampleEstimates`, with a noise cell; then the rule set proposed as default on the full
   LDBC/LSQB/shape corpus on AWS, 4 rounds, 1 and 8 workers.

## Evidence from the benchmark run of 2027-01-02 (ladybug4j 53a9826)

SNB SF1 (`aws-all10-bi`, warm): bi4 takes 650 ms against duckpgq's 41.1 (16x; native 30.9 s),
and fails over Bolt (draft 543). Its main pipeline starts from one row
(`TABLE_FUNCTION_CALL`(1) > `UNWIND`(100) > probe(18,383) > aggregate keyed by the list
`topForums`) and runs on one worker (draft 545); `topForum1.id IN topForums` and the list key are
also in drafts 424/455. bi13 is 5.6x the best engine, with pipelines at one worker despite expanding.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (default set, if moments become default; a sampled negated share),
  `optimizer/cost-model` (filter selectivity, statistics sampling)

## Impact

`optimizer` (`CardinalityEstimator`, `ClosureSampleEstimates`, `NegatedEdgeDensity`, statistics
collection), join order.
