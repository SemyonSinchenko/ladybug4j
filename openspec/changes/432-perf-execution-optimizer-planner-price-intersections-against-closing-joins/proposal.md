# Proposal: Price intersections against closing hash joins

Status: draft stub, from the maintainer's benchmark run of 2026-12-29 (ladybug4j 7ec36e8 against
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
- **The probe's join keys, not its flat tuples** (added 2026-12-29 from `custom/scan/sc4`,
  maintainer's decision). `HashJoinSipOptimizer` gives a join probe-to-build masks when the probe's
  planning cardinality is below the build's, and the credit above uses the probe's flat key tuples.
  Planning cardinality counts flat tuples, as native does, so a join key in the probe's unflat group
  is not counted. In sc4 (`(c:Comment)-[:HAS_CREATOR]->(p:Person)` with properties of both ends,
  LDBC-shaped SF1, laptop, 12 workers) the probe `S(p) E(c)` is judged 9,892 rows while it carries
  2,052,169 comment IDs; the mask on the comment scan is fully dense (`maskDensity=1.0`), and the
  plan pays the accumulation of the probe (about 98 ms of CPU in its collector plus a second pass),
  the semi masker (411 ms of CPU marking every comment) and the masked scan, for no row removed.

### B. An intersection over a to-one build is a key lookup (from draft 487)

Change 410 measured LSQB q2 with and without worst-case optimal joins. The no-WCOJ tree was a
scratch copy whose `JoinOrderEnumerator.planWorstCaseOptimalJoin` returned at once. The q2 plan with
the intersection was slower:

| Query (LSQB SF1, warm median ms) | workers | head | head noise twin | no intersections |
|---|---|---|---|---|
| lsqb-q2 | 1 | 2,137 | 2,106 | 2,001 |
| lsqb-q2 | 8 | 335 | 329 | 269 |
| lsqb-q3 | 1 / 8 | 2,366 / 361 | 2,365 / 356 | 8,449 / 1,076 |
| LDBC q30 (SF1) | 1 / 8 | 165 / 24.2 | 161 / 24.5 | 518 / 76.5 |

Scope: AWS c7i.4xlarge (Xeon Platinum 8488C, eu-west-1), C1E and C6 disabled by the matrix
harness, JDK 25.0.4.1, interpreted mode, 4 rounds of one fork each, cpus 2,3 and 2-9. Rows and
unordered checksums are equal in every cell. Removing all intersections is not an option: q3 and
q30 lose about 3x without them.

The q2 intersection on `person2` has two builds: `#10`, `Person_knows_Person` forward keyed by
`person1` (lists average 42.5 entries), and `#9`, `Message_hasCreator_Person` forward keyed by
`Post`, every one of whose 3,809,607 lists holds exactly one entry. The degree sequence of that
direction is all ones, which the planner statistics already know exactly from the CSR headers
(`ToOneExtensions`, change 438: `PlannerStatistics` `boundKeysUnique`). Intersecting with a
one-entry list is a key lookup, so the intersection gains nothing over a hash join and costs more:
at 8 workers build `#9` stores all 3,809,607 messages (299 MB, 163 ms wall); the binary plan masks
its builds and stores 1,260,767 edges (94 ms wall). The intersect builds take no semi mask
(`sip=NONE`). The intersect builds of q3 and q30 average 5.2 to 260.6 entries per list. Change 410
item 6 asked for a run-time choice only if no plan-time estimate could predict the winner; here a
plan-time fact predicts it (decision of 410: "The worst-case-optimal or binary choice stays a
plan-time choice"). Intersection build order by variable name (change 503) does not change this.

### C. Does the intersection cost rank the alternatives right? (from draft 407 item 7)

GOpt lets each backend register its operators' costs: ExpandInto (Neo4j) costs the sum of the
flattened intermediate patterns, and ExpandIntersect (GraphScope) costs `|Pv|·F(Ps)` because it does
not flatten. Planning GraphScope with Neo4j's ExpandInto cost lost 14.4x on average (QC1–QC4), and
IC5 gained 3.6x from ExpandIntersect. Ladybug4j's intersection cost is native's (probe cardinality
plus build costs; `NativeCostModel`), and parts A and B are two cases where it ranks wrongly.

## What Changes (candidate)

1. Audit first, on the cyclic shapes (LSQB q2, q3, q6-like closures; LDBC q30; IC5; BI cycles;
   `custom/cycles` c1-c4): compare the plan the cost model picks between an intersection,
   extend-then-filter and hash-join closures with the measured times of each forced alternative.
2. Credit masked intersection builds as hash-join closing builds are credited, so both closings are
   priced alike; find why c1-c3 still pick the closing hash joins (estimates of `P`, the share and
   the accumulation against measured rows) and correct the credit, or restrict it to the shapes
   where it was measured to pay (bi17, bi18), with the rule's scope recorded. If no fair version
   keeps bi17/bi18 and the cycles, turn `MaskedClosingBuilds` off by default (opt-in), as the 428
   decision allows.
3. Both the SIP decision and the credit count the keys the probe names: its cardinality including
   the unflat group that holds the key, capped by the key's node domain. This departs from native's
   SIP choice, which counts flat tuples; native's choice is a defect to record in
   `fixtures/native-v49/provenance/upstream-defects.md` if native plans sc4 the same way.
4. An intersection candidate whose build extension reaches at most one neighbour per bound node
   (the `ToOneExtensions` test: `ONE` on the neighbour side, or a statistics maximum degree of at
   most one) is not planned as an intersect build; join order keeps the binary alternatives for
   that node (a hash join, or a to-one extension where `ToOneExtensions` is on). An intersection
   over the remaining builds stays a candidate when two or more remain. Check first whether
   `ToOneExtensions` alone already changes q2's plan (change 410 did not run it).
5. Each fix is an opt-in cost rule or a change of the default intersection candidates, decided by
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
