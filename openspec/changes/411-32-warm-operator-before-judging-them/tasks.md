# Tasks: Warm operator stages before judging them

## 1. Audit

- [x] 1.1 Log the timed batches of every operator stage on the 411-10 suites (AWS, adaptive, 1 worker) and summarize cold and warm time over interpreted and the first preferred batch (design, Audit).

## 2. Implementation

- [x] 2.1 `OperatorStageBinding`: `warm`, `claimCold`, `releaseCold`, `addCold`, with defaults for bindings without a warm-up.
- [x] 2.2 `OperatorStageTap`: claim at the morsel boundary while the binding is cold; time every cold batch; report cold windows through `addCold` only; release the claim at the next boundary and in `close`; report interpreted time after publication too.
- [x] 2.3 `AdaptiveOperator`: one claim, the share against the interpreted time, a `StageDemand.Record` per part key, a new class on a fresh compile, warm when every part is, forced generated skips.
- [x] 2.4 `QueryProfile`: cold batches and their extra time per operator stage.

## 3. Tests

- [x] 3.1 A stage 3x slower until warm and faster after is preferred, with 1 and 4 workers.
- [x] 3.2 A stage that stays 3x slower spends at most the share plus one morsel and never enters the choice.
- [x] 3.3 A failure in a cold morsel releases the claim, leaks nothing, and a later execution continues.
- [x] 3.4 Focused tests: `OperatorStageTest`, `PathChoiceTest`, `StageDemandTest`, `AdaptiveRegionStateTest`, `CodegenModesTest`; processor and codegen module tests.

## 4. Gate

- [x] 4.1 `checkFormat`, `check`, `slowCheck` on a snapshot (2026-12-29): green except the known flaky `JfrEventsTest.consecutiveQueriesCarryTheirOwnExecutionIds`, `DatabasePageCacheTest.concurrentQueriesReturnTheirSequentialResultsUnderASmallPageCache` and `NodeDegreeMomentsTest.aPassAllocatesNothingPerNode`, each green when rerun alone.
- [ ] 4.2 AWS gate against 411-31 (design, Gate): regression suites LDBC and LSQB; decision suites temporal, fan-out, compute and types, with cold forks; record the result here and in the history.
