# Proposal: Mask path-property scans by the recursive extend's output

Status: draft stub from the FinBench gap analysis after change 378 (2026-12-27); scope to be
designed. Beyond native: native v0.22.1 plans the same full scans (`append_extend.cpp`,
`createPathNodePropertyScanPlan` / `createPathRelPropertyScanPlan`).

## Why

A path property probe builds its node and relationship hash tables from scans of the whole node
and relationship tables, in pipelines that run before (or beside) the recursive extend. When the
extend is anchored on one node and reaches few or no paths, almost all of that work is wasted. In
FinBench tcr1/2/3/5/8 at SF0.1 (setup and numbers in draft 398) the relationship build reads 13,087
to 31,273 edges and the node build 3,810 accounts for 0 extend rows; it is the largest single cost
of each run phase. The waste grows with scale while the anchored work does not.

## What Changes

- Order the recursive extend's pipeline before the path-property build pipelines, and let the
  extend publish semi masks of the node and relationship IDs on the paths it emitted; the build
  scans take those masks (node scan masks exist; a relationship-ID mask on a relationship scan, or a
  bound-node mask on the extension's source scan, is to be designed).
- Choose between masked builds and the current full builds from the extend's emitted path count
  against the table sizes, decided at run time, since the planner's estimate for an anchored extend
  is poor; or always mask when the extend's input is a primary-key lookup.
- Measure it on SF0.1 and SF1 FinBench with the official bindings and with data-derived wide
  windows (draft 318), and on LDBC queries with named paths, against the current plan.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `processor/relational-operators` (path property probe),
  `optimizer/rules` (if the choice is a rule)

## Impact

`planner`, `optimizer`, `processor` (recursive extend, semi maskers, path property probe).
