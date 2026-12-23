# Proposal

Draft stub from change 071 (2026-12-22); the maintainer places it in the order table.

Depends on: 071-carry-walk-counts-instead-of-repeated-rows (design D1, gate).

## Why

071 carries a plain walk's count as batch multiplicity, and every sink honours it. A hash-join build honours it by
storing the tuple once per walk, so the repetition comes back on the probe side. LDBC-shaped ic09 shows the effect:
with `WeightedRecursiveWalks` the walks build a join table of 12.48 million tuples (friends × their comments, each
copied per walk), and the comment pipeline's probe still emits 10.46 million rows into the top-k, 7.1 s of about
8.5 s per execution against 7.6 s with the rule off (071 gate JFR, AWS c7i host C, 1 worker, warm, 13-14
executions). ic09 ran 1.00 of the rule-off time at 4 workers while ic03 ran 0.65 and ic06 0.46.

Change 079's top-k boundary flatten then took ic09 from 8,985 to 608 ms at 1 worker and from 2,378 to 383 ms at 4
(AWS c7i host A, 4 rounds; native 4,972 and 1,475 ms). The remaining time is in this build. An async-profiler CPU
profile with the boundary rule at 1 worker puts 18 % of the samples in the bounds checks of the per-row
`Validity.setValid` calls in `RowBuffer.appendValidity`, 15 % in zeroed scratch allocations and 9 % in the chained
directory build. A run-wise validity append is a cheaper first step than the weight column. ic09 with its final
boundary written into the query takes 21 ms at 1 worker, which bounds both.

## What Changes

1. A hash-join build fed by batches of multiplicity above one stores each tuple once with an `INT64` weight, and the
   probe emits each match with the weight as batch multiplicity, when every operator between the probe and its sink
   honours multiplicity (the 071 allow list).
2. An upper bound first: ic09 with the weighted build hand-coded, against 071's weighted walks and change 079's
   top-k boundary flatten, which cuts the same pipeline from the other side.
3. Gate: ic03, ic05, ic06, ic09 at 1 and 4 workers against native and the same tree with the rule off, noise cell,
   four forks.

## Impact

`processor` hash-join build and probe (a weight column, multiplicity on emit), `optimizer` (the walk rule's allow
list extends through the build).
