# Proposal: Count probe join keys for SIP, keep to-one builds out of intersections, audit intersection costs

Status: draft stub from change 432 (2027-01-02), which credited masked intersection builds like masked closing hash-join builds (part A item 2) and handed these three parts here. Each needs its own gate; scope to be designed.

## Why

### A. The probe's join keys for SIP and the credit (from 432 part A)

- **The probe's join keys, not its flat tuples** (added 2026-12-29 from `custom/scan/sc4`,
  maintainer's decision). `HashJoinSipOptimizer` gives a join probe-to-build masks when the probe's
  planning cardinality is below the build's, and the credit above uses the probe's flat key tuples.
  Planning cardinality counts flat tuples, as native does, so a join key in the probe's unflat group
  is not counted. In sc4 (`(c:Comment)-[:HAS_CREATOR]->(p:Person)` with properties of both ends,
  LDBC-shaped SF1, laptop, 12 workers) the probe `S(p) E(c)` is judged 9,892 rows while it carries
  2,052,169 comment IDs; the mask on the comment scan is fully dense (`maskDensity=1.0`), and the
  plan pays the accumulation of the probe (about 98 ms of CPU in its collector plus a second pass),
  the semi masker (411 ms of CPU marking every comment) and the masked scan, for no row removed.

### B. An intersection over a to-one build is a key lookup (from 432 part B, draft 487)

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

Checked by change 432 on the laptop (hf-lsqb-sf1, 12 workers, warm, 3 runs): `ToOneExtensions`
and `ToOneExtensionCosts` switched on leave q2's `INTERSECT` on `person2` with both builds in place
(default 539 ms, with both rules 458-464 ms, rows equal), so item 2 below is needed.

### C. Does the intersection cost rank the alternatives right? (from 432 part C, draft 407 item 7)

GOpt lets each backend register its operators' costs: ExpandInto (Neo4j) costs the sum of the
flattened intermediate patterns, and ExpandIntersect (GraphScope) costs `|Pv|·F(Ps)` because it does
not flatten. Planning GraphScope with Neo4j's ExpandInto cost lost 14.4x on average (QC1–QC4), and
IC5 gained 3.6x from ExpandIntersect. Ladybug4j's intersection cost is native's (probe cardinality
plus build costs; `NativeCostModel`), and parts A and B are two cases where it ranks wrongly.

## What Changes (candidate)

1. Audit first, on the cyclic shapes (LSQB q2, q3, q6-like closures; LDBC q30; IC5; BI cycles;
   `custom/cycles` c1-c4): compare the plan the cost model picks between an intersection,
   extend-then-filter and hash-join closures with the measured times of each forced alternative.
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

Item 4 is a planner change: `JoinOrderEnumerator.planWorstCaseOptimalJoin` has no statistics, so
the to-one test (`ToOneExtensions.toOne`) has to reach it through `LookupJoinEstimates`, the way
`extendFanoutUncertainty` does, behind a rule that `JoinOrderStep` carries, the way
`MaskedClosingBuilds` is carried.

## Gate

- custom/scan/sc4 without a mask on the comment scan and with no accumulation of its probe.
- LSQB q2, q3, q8 and LDBC q30 at SF1 on AWS at 1 and 8 workers, noise cell, 4 rounds: q2's target
  is the no-intersection time (about 269 ms at 8 workers) or better; q3 and q30 keep their plans.
- The corpus digests; LDBC, LSQB and the rest of SNB/FinBench/custom with each rule on and off.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (a new opt-in rule if item 4 is one)
- `optimizer/cost-model` ("Intersection candidates"; the SIP probe cardinality as join keys)

## Impact

`optimizer` (`NativeCostModel`, `HashJoinSipOptimizer`, the probe cardinality of
`CardinalityEstimator`, `JoinOrderStep`), `planner` (`JoinOrderEnumerator.planWorstCaseOptimalJoin`,
`LookupJoinEstimates`); SIP plan tests, intersection plan tests. Rows are unchanged.
