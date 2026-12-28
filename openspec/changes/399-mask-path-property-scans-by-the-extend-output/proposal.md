# Proposal: Mask path-property scans by the recursive extend's output

Status: draft stub from the FinBench gap analysis after change 378 (2026-12-27); scope to be
designed. Narrowed on 2026-12-28. Native v0.22.1 does mask these scans: `visitPathPropertyProbe`
puts a node-ID-list semi masker on the recursive extend's output, which masks the build sides'
scans of the recursive node. Change 408 ports that mask. What stays here goes beyond native.

## Why

A path property probe builds its node and relationship hash tables from scans of the whole node
and relationship tables, in pipelines that run before (or beside) the recursive extend. When the
extend is anchored on one node and reaches few or no paths, almost all of that work is wasted. In
FinBench tcr1/2/3/5/8 at SF0.1 (setup and numbers in draft 398) the relationship build reads 13,087
to 31,273 edges and the node build 3,810 accounts for 0 extend rows; it is the largest single cost
of each run phase. The waste grows with scale while the anchored work does not.

## What Changes

After change 408 the build scans read only nodes on emitted paths. The relationship build still
extends every relationship of those nodes, not only the relationships on paths, and the mask pipeline
runs even when the extend emitted every node.

- Mask the relationship build's extension by the relationship IDs on the paths (a relationship-ID
  mask on a relationship scan, to be designed), or probe relationship properties by ID without a
  build.
- Skip the mask, or the build, by run-time facts: the extend's emitted path count and masked-node
  count against the table sizes, decided before the build starts.
- Measure it on SF0.1 and SF1 FinBench with the official bindings and with data-derived wide
  windows (draft 318), and on LDBC queries with named paths, against change 408's plan.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `processor/relational-operators` (path property probe),
  `optimizer/rules` (if the choice is a rule)

## Impact

`planner`, `optimizer`, `processor` (recursive extend, semi maskers, path property probe).
