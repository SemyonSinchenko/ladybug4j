# Proposal: Unroll short ranged walks as unions of chains

Status: draft stub, from change 439 (2026-12-30). Not implemented; unplaced. Updated on 2027-01-01
(consolidation): the baseline draft 440 was archived (source-parallel walks, on by default).

## Why

Change 439's `UnrollShortWalks` rewrites only fixed-length walks (`*k..k`, k <= 4; decision of 439:
"ranges need a union inside a query part"). The `custom/temporal` controls c04–c09 ctl are ranges
(`*2..3`, `*2..4`) and stay recursive extends that run one search per account. Change 440 made those
searches run on every worker slot (`RecursiveExtend.walkSourcesInParallel`; AWS c7i.4xlarge,
adaptive, 8 workers, 4 forks: c05_ctl 14,281 to 4,482 ms, c08_ctl 24,226 to 7,377), but each source
still runs a search (about 11 us each, 1,000,000 sources), where 439's chains ran c01/c02 ctl
98-172x faster than the serial search. A range is the union of one chain per length, but logical
`Union` is planned only at the top of a statement: its arms end in a projection, and
`PlanValidator` and `PhysicalMapper` assume a top-level union. A union under an aggregate
(`count(DISTINCT a)` across lengths, `count(*)` summing them) needs a planner form for a union
inside a query part.

## What Changes (candidate)

Either a union inside a query part (arms planned as chains, the aggregate above them), or one chain
with an optional tail per extra length when the consumer is a count. The design compares both on
c04–c09 ctl against the current default (440's parallel walks).

## Gate

AWS temporal-medium, every `custom/temporal` query, 1 and 8 workers, 4 forks, noise twin; the
time-respecting twins must not change.
