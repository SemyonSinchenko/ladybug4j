# Proposal: Mask and skip path-property builds beyond the node mask

Status: draft stub from the FinBench gap analysis after change 378 (2026-12-27); scope to be
designed. Narrowed on 2026-12-28: native v0.22.1 masks the build sides' node scans of the recursive
node (`visitPathPropertyProbe`, a node-ID-list semi masker on the recursive extend's output), and
change 408 ported that mask (`PathPropertyProbe.pathMaskTables`, `SemiMasker.nodeIdList`). What
stays here goes beyond native. Renamed on 2027-01-01 (consolidation); text unchanged in substance.

## Why

A path property probe builds its node and relationship hash tables from scans that run before (or
beside) the recursive extend. Before change 408, in FinBench tcr1/2/3/5/8 at SF0.1 (setup and
numbers of change 398) the relationship build read 13,087 to 31,273 edges and the node build 3,810
accounts for 0 extend rows, the largest single cost of each run phase. Those numbers predate 408
and are not current: with 408's mask tcr8's relationship build reads nothing (laptop SF0.1, tcr8
0.73-0.78, tcr8b 0.80-0.88; tcr8w and ic14 within noise; history row 408). Not re-measured since.

What 408 leaves:

- the relationship build still extends every relationship of the masked path nodes, not only the
  relationships on paths;
- the mask pipeline (a second `FactorizedTableScan` of the extend's result and the semi masker)
  runs even when the extend emitted paths through most of the table (decision of 408: "re-open if
  the AWS gate shows a wide-path loss, and see draft 399 for skipping the mask by run-time facts").

## What Changes

- Mask the relationship build's extension by the relationship IDs on the paths (a relationship-ID
  mask on a relationship scan, to be designed), or probe relationship properties by ID without a
  build.
- Skip the mask, or the build, by run-time facts: the extend's emitted path count and masked-node
  count against the table sizes, decided before the build starts.
- First re-measure on the current tree what the relationship build and the mask pipeline still
  cost: SF0.1 and SF1 FinBench with the official bindings and with data-derived wide windows
  (draft 318), and LDBC queries with named paths, against change 408's plan. Close the change if
  neither costs more than noise.

## Capabilities

### Modified Capabilities
- `optimizer/rules` ("Path-property build masks"), `processor/relational-operators` (path property
  probe), `planner/logical-query` if the plan shape changes.

## Impact

`optimizer` (`HashJoinSipOptimizer`), `processor` (recursive extend, semi maskers, path property
probe, relationship scans).
