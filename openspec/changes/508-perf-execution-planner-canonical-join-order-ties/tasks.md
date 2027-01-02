# Tasks

## 1. Tie order
- [x] 1.1 `SubgraphPlanRetention.tieOrder()`; `CostBasedRetention` with an optional tie order replaces an equal-cost plan of the same key the order puts first.
- [x] 1.2 `JoinOrderEnumerator`: the greedy pass and the hash-join maximum-cost gate follow the tie order.
- [x] 1.3 `CanonicalTieOrder` (estimated rows over the operators, then join encoding) and the opt-in rule `CanonicalJoinOrderTies` (`JoinOrderStep.withCanonicalTies()`, final choice by the same order).
- [x] 1.4 Registration: `OptimizerRules`, `OptimizerContracts`, rule-name lists in Java and Python tests, Python `optimizer_rules` docstring, architecture map.

## 2. Tests
- [x] 2.1 `CostBasedRetentionTest.aTieOrderKeepsTheSamePlanWhateverTheOfferOrder`.
- [x] 2.2 `PatternOrderPlanningTest.canonicalTiesJoinOrderEveryBenchmarkQueryAlikeReversed`.

## 3. Gate
- [ ] 3.1 Plan diffs at SF0.1 (LSQB SF1, LDBC regression, shapes, benchmark-project SNB).
- [ ] 3.2 AWS gate `gate-508`: default, noise and the rule on the changed queries; record the outcome and decide default or opt-in.

## 4. Archive
- [ ] 4.1 Spec delta synced, history rows, support matrix and build manifest regenerated, repository gates run.
