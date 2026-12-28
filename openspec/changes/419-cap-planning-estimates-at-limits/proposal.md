# Proposal: Cap planning estimates at limits

Status: implemented (2026-12-28), from the SNB Interactive gap analysis of the snb-finbench-custom
run (commit 2dc6e05).

## Why

SNB is2 took about 500 ms at SF0.1 on the laptop; native takes 12.8 ms on AWS. `REPLY_OF*0..30`
ran from all 324,221 messages instead of the ten the top-k side keeps. Probe-to-build SIP
declined ("probe 367342 is not below build 262479"): in planning mode a `LIMIT`, plain or top-k,
kept its child's cardinality, so the ten-row probe side was estimated at every message.

## What Changes

- Planning estimates cap a constant `LIMIT k` (plain or top-k) at `k`: the estimate is the
  smaller of the child's estimate and `k`, and at least one. Final-plan estimates keep native's
  literal `k`. Native planning keeps the child's cardinality (`appendLimit` sets none; only
  `CardinalityUpdater`, run for `EXPLAIN LOGICAL` after SIP, sets `k`); this is a departure.
- Probe qualification for probe-to-build SIP also accepts a probe side under a constant limit
  (native's `isProbeSideQualified` accepts filters, index scans, extensions and node-scan roots).
  The size test (probe below build) still decides.
- With change 416's recursive targets, is2's top-k probe side masks the recursive extend's input.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model`: "Cardinality estimation" (the planning limit cap)
- `optimizer/rules`: "Semi-mask SIP selection" (probe qualification)

## Impact

`optimizer` (`CardinalityEstimator`, `HashJoinSipOptimizer`). Of the SF0.1 corpus only is2's plan
changes.
