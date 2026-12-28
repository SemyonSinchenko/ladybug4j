# Proposal: Mask recursive sources from probe sides

Status: implemented (2026-12-28), from the SNB Interactive gap analysis of the snb-finbench-custom
run (commit 2dc6e05).

## Why

SNB ic3 took about 440-510 ms at SF0.1 on the laptop; native ladybug takes 51.8 ms on AWS.
`KNOWS*1..2` ran from every person (472K walk rows) instead of the one start person.

The optimizer requirement "Semi-mask targets" and native `tryApplySemiMask` give recursive extends
(input node first, then output node) priority over scans and extensions in both SIP directions.
`HashJoinSipOptimizer.masked` skipped the recursive targets for probe-to-build SIP, and its
probe-to-build call site dropped the marked target side. So the one-row `person` side of ic3's
outer join could mask only plain scans of `person`. `RemoveUnnecessaryJoinOptimizer`
(native-conformant) removes the bare `person` scan below, which was the scan's only way into the
recursive extend. With the rule off, ic3 ran in 119 ms, which first suggested keeping the join.

## What Changes

- Probe-to-build SIP targets recursive extends like build-to-probe SIP: input node, then output
  node, then scans and extensions, and the extend's mask flag is kept in the plan. This brings
  the code in line with the requirement and with native.
- Tests: an optimizer test that a probe-to-build masker targets `RECURSIVE_EXTEND_INPUT_NODE`
  (fails on the old code), and an execution test with rows equal to the plan without SIP in every
  tier for 1 and 4 workers.
- Measure: the corpus plans that change and their times.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (semi-mask targets: a scenario for probe-to-build recursive targets)

## Impact

`optimizer` (`HashJoinSipOptimizer`).
