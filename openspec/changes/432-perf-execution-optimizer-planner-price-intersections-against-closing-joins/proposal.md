# Proposal: Price intersections against closing hash joins

Status: implemented on 2027-01-02 for part A item 2 (masked intersection builds credited, see
`design.md`); awaiting the maintainer's benchmark-project gate before archiving. Part A item 3, part B
and part C moved to draft 552. Originally a draft stub, from the maintainer's benchmark run of 2026-12-29 (ladybug4j 7ec36e8 against
86912b8b). Part of a batch of fixes that is measured together; not implemented. Consolidated on
2027-01-01 from 432, draft 487 (from change 410 item 6, 2026-12-31: to-one relationships out of
intersections) and item 7 of draft 407 (GOpt section 6.3.2, operator costs that match the engine):
all three decide how the join-order cost ranks a worst-case-optimal intersection against binary
hash-join closings, and share LSQB q2/q3 and the cyclic shapes as gates.

## Why

### A. Masked closing builds beat intersections they should not (the 428 credit)

The benchmark's `custom/cycles` queries (seeded by 100 Persons through `$personIds`) became
2-25x slower in all three modes between the two runs: SF1 c2 38 to 607 ms, c3 28 to 622 ms, c4
1084 to 4761 ms; SF0.1 c1 255 to 906 ms. SF1 c1 got 2x faster.

Laptop reproduction (SNB SF0.1, the benchmark's first seed list, one JVM, best of 10):

| Query | 7ec36e8 | 86912b8b | 86912b8b, `MaskedClosingBuilds` off |
|---|---|---|---|
| c1 (4-cycle) | 315 ms | 1220 ms | 317 ms |
| c2 (4-cycle with chord) | 117 ms | 251 ms | 79 ms |
| c3 (4-clique) | 192 ms | 289 ms | 55 ms |
| c4 (Person-Tag 4-cycle) | 135 ms | 187 ms | 98 ms |

A bisection over the planner commits (c2 plan with or without an `INTERSECT`) puts the change in
86912b8b. Switching off only `MaskedClosingBuilds` (change 428, on by default, still on in the tree
of 2027-01-01: `OptimizerRules.ON_BY_DEFAULT`) restores every query, so the credit of 428 is the
cause. The decision of 428 says to re-open it when a credited query gets slower.

Mechanism, as far as known:

- The credit applies only to two-key inner hash joins. An `INTERSECT`'s builds get the same
  probe-to-build masks (c2 before: `#18 INTERSECT ... sip=PROBE_TO_BUILD`, builds
  `maskedBy=[13]`, `[12]`), but keep native's full build cost. With a selective seed the closing
  hash joins look cheaper than the worst-case-optimal intersection, and the plan enumerates the
  open path `a-b-c-d`, accumulates it twice and closes it late.
- A prototype that credits each intersection build the same way (single key, same SIP
  conditions, share of the key's domain named by the probe) brought back c4's intersection
  (95 ms) but not c1-c3: they still choose the open-path-then-close plans. So the hash-join
  credit is also overstated for these shapes. The likely parts are the probe's flat key tuples
  (a factorized multi-hop probe), the accumulation and second materialization the closing plan
  adds, and masks that, after three hops from 100 seeds, name most of the Person domain; none of
  these is verified.

## What Changes (candidate)

1. Credit masked intersection builds as hash-join closing builds are credited, so both closings are
   priced alike; find why c1-c3 still pick the closing hash joins (estimates of `P`, the share and
   the accumulation against measured rows) and correct the credit, or restrict it to the shapes
   where it was measured to pay (bi17, bi18), with the rule's scope recorded. If no fair version
   keeps bi17/bi18 and the cycles, turn `MaskedClosingBuilds` off by default (opt-in), as the 428
   decision allows.
2. Each fix is an opt-in cost rule or a change of the default intersection candidates, decided by
   its gate, the way the batch-and-byte and semi-masked cost rules were.

## Gate

- custom/scan/sc4 without a mask on the comment scan and with no accumulation of its probe.
- custom/cycles c1-c4 at SF0.1 and SF1 against the 7ec36e8 times and against `MaskedClosingBuilds`
  switched off; bi17 and bi18 against 428's numbers.
- LSQB q2, q3, q8 and LDBC q30 at SF1 on AWS at 1 and 8 workers, noise cell, 4 rounds: q2's target
  is the no-intersection time (about 269 ms at 8 workers) or better; q3 and q30 keep their plans.
- The corpus digests; LDBC, LSQB and the rest of SNB/FinBench/custom with each rule on and off.

## Evidence from the benchmark run of 2027-01-02 (ladybug4j 53a9826)

SNB SF1 (`aws-all10-main`, warm), against relate, the best engine on these: c2 582 ms vs 30.7
(19x), c3 610 vs 9.8 (62x), c4 4,650 vs 52 (89x); native takes 400, 118 and 212.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (`MaskedClosingBuilds`; a new opt-in rule if item 4 or 2 is one)
- `optimizer/cost-model` ("Intersection candidates"; the SIP probe cardinality as join keys)

## Impact

`optimizer` (`NativeCostModel`, `HashJoinSipOptimizer`, the probe cardinality of
`CardinalityEstimator`, `JoinOrderStep`), `planner` (`JoinOrderEnumerator.planWorstCaseOptimalJoin`);
`MaskedClosingBuildsTest`, SIP plan tests, cycles plan tests. Rows are unchanged.
