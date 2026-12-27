# Proposal: Probe-to-build semi masks from probe sides with a recursive extend

Status: draft stub from the FinBench gap analysis after change 378 (2026-12-27); scope to be
designed. A native-parity gap: `HashJoinSipOptimizer`'s class comment records that probe-to-build
SIP is never applied to a join whose probe side contains a recursive extend, a divergence from
native.

## Why

FinBench tcr8 (SF0.1, setup in draft 398) joins the recursive extend's `src` and `dst` with every
`Account` property through two hash joins whose build sides scan all 3,810 accounts (1.4-2.8 ms
wall each), while the probe side has 0 rows. tcr2 builds `(other)<-[d:DEPOSIT]-(loan)` from a scan
of every account (13 ms summed worker time) for the few `other` nodes its recursive part reaches.
With probe-to-build masks the build scans would read only the reached nodes.

## What Changes

- Apply probe-to-build SIP to joins whose probe side holds a recursive extend, masking the build
  side's node scans by the extend's emitted node IDs, as native does; establish the pipeline order
  (probe side accumulated first) the mask needs.
- Check the native rule and thresholds at the tag before porting, and pin the plans with goldens.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (hash-join SIP)

## Impact

`optimizer` (`HashJoinSipOptimizer`), `planner` (semi-mask targets), `processor` (pipeline order).
