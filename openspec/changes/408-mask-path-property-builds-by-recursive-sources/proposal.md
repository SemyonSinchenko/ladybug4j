# Proposal: Mask path-property builds by recursive sources

Status: draft stub from change 405 (2026-12-28); scope to be designed.

## Why

FinBench tcr8 (SF0.1, laptop, 12 workers, warm, official first binding, 0 rows) takes about 11 ms.
Prepare is about 4 ms. The largest execution pipeline is the path-property build of `amts`: it scans
all 3,810 accounts, extends 31,273 `TRANSFER|WITHDRAW` edges, keeps 790 under the time window and
builds them keyed by relationship ID. That is 1.5 ms wall and 10.8 ms CPU over 12 workers. The
recursive extend it serves starts from the accounts of one loan's deposits, and in that binding it
produces no path. Nothing masks the build: `OptimizerContracts` lists "path masks" as the part of
native `HashJoinSIPOptimizer` that is not implemented.

The same query also scans all 3,810 accounts to read `dst.id` (0.2 ms). Probe-to-build SIP declines
there because the recursive side is estimated at 4,924 rows: native scales every recursive rate by
the pattern factor 100. Change 405 tried comparing the sides without the factor. The plan changed
as intended but lost on the bindings that return rows (1.22x and 1.36x): the probe-to-build mask
buffers the whole recursive output before the build.

## What Changes

- Check native's path semi masks at the tag: which operator they mask, and from which nodes.
- Mask the path-property build's node scan by the nodes the recursive extend can reach, or run the
  build after the extend and from its visited nodes. Measure on tcr8 and tcr1/tcr2/tcr5 with
  bindings that return rows.
- Leave the pattern factor alone unless a cost-aware test (rows the mask saves against the rows it
  buffers) wins on the same bindings.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (semi-mask targets), possibly `processor/recursive-join`

## Impact

`optimizer` (`HashJoinSipOptimizer`), possibly `processor` and `graph`.
