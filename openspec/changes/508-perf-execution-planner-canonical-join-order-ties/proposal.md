# Proposal: Canonical join-order ties, gating and retention

Status: draft stub, split from change 503 (2027-01-01); not implemented; unplaced. Needs a
maintainer decision on the tie criterion and an AWS gate.

## Why

Pattern order still changes plans that cost the same: on the seeded test graph q07, q19, q24 and q28
pick different equal-cost plans (`PatternOrderPlanningTest.ORDER_SENSITIVE`), and q18 keeps a
different candidate set because a hash join whose cost equals the subgraph's maximum is never
offered (native's strict `<`), so whichever of two equal candidates arrives first wins. At LDBC
SF0.1, ic12 written from its other end is estimated at 4 against 1 rows (plans 9,180 against
8,533), and ic01 and bi06 chain reversals differ too.

## What 503 measured (laptop, test suite, not AWS)

A prototype that resolved equal costs by the smaller join encoding (retention, greedy pass, final
choice) and offered hash joins at a cost equal to the maximum made all of q07, q18, q19, q24, q28
and q30 plan alike reversed, but changed default plans in 16 Java tests and one Python test,
including properties the first-enumerated (reference-seeded) plan satisfied on ties: a walk masked
at both ends starting at the smaller end (`RecursiveWalkDirectionTest`), a count rewrite finding a
plain scan (`RewritePassesTest`), mask placement (`MaskedSpreadFanOutTest`,
`CorrelatedKeyMasksTest`), one new operator variant in the physical mapping table, and enumeration
budgets (q07 1,506 candidates against 1,419; a four-hop chain 229 against 219). The prototype's
sources are not kept in the tree.

## What Changes (candidate)

- Choose a tie criterion that is independent of text order and prefers what the other mechanisms
  expect, for example fewer estimated rows through the plan's operators, then smaller estimated
  build sizes, then join encoding; re-examine each test above against it rather than re-pinning.
- Offer equal-cost hash-join candidates (or gate on the subgraph's minimum instead), within the
  enumeration budgets.
- Retention past the exact level (`MAX_LEVEL_TO_PLAN_EXACTLY`): keep candidates by cost, then the
  same criterion.
- ic12's reversed estimates (4 against 1 rows): moved to change 517 and returned, since all of
  ic12's nodes are labelled and pricing label-pruned nodes by their tables (517) leaves the
  reversed text planning differently (laptop, SF0.1, 2027-01-01).
- Gate on AWS: LSQB and LDBC plans that change, against the current default.

## Impact

`planner` (`CostBasedRetention`, `JoinOrderEnumerator`), `optimizer` (`JoinOrderStep`,
`CardinalityEstimator`).
