# Proposal: Unroll short ranged walks as unions of chains

Status: draft stub, from change 439 (2026-12-30). Not implemented; unplaced.

## Why

Change 439's `UnrollShortWalks` rewrites only fixed-length walks (`*k..k`, k <= 4). The
`custom/temporal` controls c04–c09 ctl are ranges (`*2..3`, `*2..4`) and stay recursive extends
that run one search per account. A range is the union of one chain per length, but logical `Union`
is planned only at the top of a statement: its arms end in a projection, and `PlanValidator` and
`PhysicalMapper` assume a top-level union. A union under an aggregate (`count(DISTINCT a)` across
lengths, `count(*)` summing them) needs a planner form for a union inside a query part.

## What Changes (candidate)

Either a union inside a query part (arms planned as chains, the aggregate above them), or one chain
with an optional tail per extra length when the consumer is a count. The design compares both on
c04–c09 ctl; draft 440 (source-parallel walks) is the baseline these must beat.

## Gate

AWS temporal-medium, every `custom/temporal` query, 1 and 8 workers; the time-respecting twins must
not change.
