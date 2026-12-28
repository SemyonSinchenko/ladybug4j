# Proposal: Plan the small sides around recursive paths

Status: draft stub from change 400 (2026-12-28); scope to be designed.

## Why

Change 400 allowed probe-to-build SIP over probe sides that hold a recursive extend, as native
does. On FinBench SF0.1 (laptop, 12 workers, first official binding) no join of tcr1, tcr2 or tcr8
takes it. The plans still scan all 3,810 accounts, for two reasons:

- tcr8: the join that reads `dst` declines probe-to-build SIP because the estimate for the
  recursive side is 4,924 rows, above the 3,810-account build. The recursive extend starts from one
  primary-key `src`, and the side actually produces 0 rows. Native's recursive estimate is the same
  shape.
- tcr1 and tcr2: the joins that scan every account (`(other)<-[:SIGN_IN]-(medium)` in tcr1,
  `(other)<-[:DEPOSIT]-(loan)` in tcr2) take build-to-probe SIP first. Their build side holds the
  filter (`medium.isBlocked`, the loan side), so they mask the recursive extend's output, and the
  build side scans every `other` account and extends from each one. A plan that started the build
  from the few filtered media or loans would read about a hundred accounts, not 3,810. That is a
  join-order or SIP-choice question. Measured in change 398: 8 ms wall of tcr1's 12 ms.

## What Changes

- Estimate a recursive extend from a small, primary-key-bound source with a bound that reflects its
  source count, for example capped by the neighbour table's size per source row for distinct
  endpoints. Check the native formula at the tag first, and keep native's where it is right.
- Let the join order, or the SIP choice, start a filtered build side from its filtered node when
  that node is far smaller than the scanned side.
- Measure tcr1, tcr2 and tcr8 against the after-398/400 numbers, with a HEAD-vs-HEAD noise cell.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model` (recursive estimate)
- `optimizer/rules` (SIP choice or join order)

## Impact

`optimizer` (estimator, `HashJoinSipOptimizer` or join order).
