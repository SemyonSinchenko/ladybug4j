# Proposal: Price label-pruned nodes by their tables, and narrow recursive endpoints

Status: draft stub, split from change 407 (GOpt type inference, 2027-01-01), with draft 508's
ic12 question; not implemented; unplaced.

## Why

A node that native label pruning narrows (from its relationships' tables) scans only the narrowed
tables, but planning prices it over every node table: change 498 narrowed a node's ID and property
infos by its labels only, and left label pruning out because the multi-table count rewrite needs
the unlabelled side's full domain to start from the labelled side (decision of 498). Removing one
node's label from the LDBC texts (change 407, `openspec/history/measurements.md` "407 — GOpt audit screens"; laptop, SF0.1, 12 runs, variant against a twin of
the original, rows equal) changes 78 of 135 plans and costs q16 12x, q18 5.5x, q28 4.5x, q12 2.5x,
bi06 2.2-2.5x, ic01 1.9x and q09 1.8x. ic12 written from its other end is estimated at 4 against
1 rows (draft 508), likely the same cause.

Native pruning also skips recursive relationships, so the endpoint of `knows*1..3` stays at all
eight node tables (ic01's `f` unlabelled); GOpt's fixpoint, and the first audit of change 407, narrow an
endpoint of a recursive relationship with lower bound at least 1 to its relationship's endpoint
tables.

## What Changes (candidate)

- Price (domains, degrees, cardinalities) a pruned node by its pruned tables, keeping what the
  multi-table count rewrite needs (it can read the unpruned tables explicitly).
- Narrow endpoints of recursive relationships with lower bound at least 1, in `MATCH` only (an
  `OPTIONAL MATCH` keeps its tables, as pruning does), keeping native's rows and `label()` names.
- Re-run the single-label removal screen and the ic12 reversal; gate changed plans on AWS.

## Impact

`binder` (pruning of recursive endpoints), `optimizer` (`CardinalityEstimator`), `planner` (node
snapshot); plan goldens.
