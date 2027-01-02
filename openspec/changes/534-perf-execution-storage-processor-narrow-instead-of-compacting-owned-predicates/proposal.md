# Proposal: Narrow instead of compacting when an owned predicate drops few rows

Status: draft stub, from change 411-33's audit (2027-01-02). Not implemented; unplaced.

## Why

An extend's owned predicate drops rows while the extend builds its output: when a window loses any row,
`DecodedSlotCompaction` moves every fixed-width slot decoded so far and variable-width slots are decoded
again at the survivors. 411-33 released such predicates to a `Filter` above the extend (AWS c7i host C,
fan-out dataset, adaptive, 2 forks, 2027-01-01/02): overall 1.45x slower, but one cell lost with the owned
form. `MATCH (a:F)-[e:E]->(b:G) WHERE a.bucket = 1024 AND e.weight < 990 RETURN count(*)` (degree 1,024,
99 % pass) runs 9.28 ms owned against 6.27 ms released at 1 worker (0.68) and 3.25 against 2.31 ms at
8 workers (0.71); degree 64 at 99 % 0.93 / 0.96; at 100 % pass (nothing dropped) the forms tie. So the
loss is the compaction of wide windows that drop a few rows, not the predicate's place.

## What Changes (candidate)

Inside the extend, with no plan change: when a predicate keeps most of a window, narrow the window's
selection instead of compacting the decoded slots, and let the consumers read the selection as they do
above a `Filter`. The choice is per window from the exact kept count (a batch fact), never per row.

## Audit first

Which consumers of an extend's output accept a narrowed selection today, and what the released form's
fused filter does that the owned form would then repeat. Cells: fan-out degrees 64-1,024 at 90, 99 and
100 % pass, with 0 and 2 projected relationship properties, 1 and 8 workers.

## Gate

Those cells at or above 90 % pass: geomean at most 0.95, `c-1024-990` at most 0.8; fan-out `filter-10`,
LDBC and LSQB within noise.
