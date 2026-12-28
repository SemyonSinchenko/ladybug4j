# Proposal: Walk recursive extends from the smaller masked end

Status: draft stub from the SNB BI gap analysis against DuckPGQ (2026-12-28); scope to be designed.

## Why

bi12 (SNB SF0.1): `REPLY_OF*0..30` runs `FWD` from the 64,548 messages that pass the message
predicates, with an output mask of the 2,861 posts in the requested languages. DuckPGQ's SQL walks
the reply trees downward from those posts (`thread` CTE), reading about 9K messages. The extend's
direction follows the pattern and native's plan; when both ends are masked, starting from the
smaller masked end and reversing the walk reads less (8,768 walk rows here either way, but the
sources and frontier differ by 20x).

## What Changes

- When a recursive extend has an input and an output mask (or a filter on either end), choose the
  direction from the estimated sizes of the two masked ends, with walk semantics and multiplicity
  unchanged (paths reversed when tracked).
- Measure bi12, bi4, bi17, is2, ic3 and every corpus query whose plan changes.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (recursive extend direction), `optimizer/cost-model`

## Impact

`planner` / `optimizer` (recursive extend direction), `processor` (reversed path output).
