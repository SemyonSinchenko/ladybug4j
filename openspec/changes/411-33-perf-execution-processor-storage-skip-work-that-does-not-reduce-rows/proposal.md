# Proposal: Skip work that does not reduce rows

Status: audited 2027-01-02 (design.md). Of the four proposed steps none reaches its gate and all are
closed; the change builds one mechanism the audit found: a top-k sets its first boundary early (step 5).
Last in the codegen block; postponed by the maintainer on 2026-12-29 as hypothesis checks, now narrowed to
one change with a gate.

Depends on: nothing beyond the implemented baseline (steps 1-4, which needed 411-30 and 411-31, are closed).

## Why

Some operators do work early only to hand on fewer rows. The proposal of 2026-12-29 asked when that early
work keeps nearly every row and could be dropped or moved: dense masks, owned extend predicates at high
pass rates, worker pre-aggregation over nearly unique keys, weak filters spread through a pipeline. The
audit (design.md, AWS c7i, 1 and 8 workers) found:

- ignoring masks of 85 % or more: 0.98 on mask cells, 1.00 on LSQB (gate 0.95); what a dense mask costs is
  its marking, a per-statement plan choice, an open trigger of draft 529 (which replaced 430);
- releasing owned extend predicates: 1.45x slower overall, 0.96 with an oracle per cell; the one loss of
  the owned form (a degree-1,024 window dropping 1 % of its rows, 0.68) is draft 534;
- skipping pre-aggregation: 0.96-0.97 on synthetic cells only, no corpus query resets its directory;
- no corpus query has weak filters at two places of one pipeline.

And the converse case: work that does reduce rows but starts too late. A top-k sink first reduces its
run, and so first sets the boundary that its pre-filter and a marked flatten below it use to reject
rows, once it holds `max(5 vectors, 2k)` rows per worker (10,240 at the default vector size for
`k` ≤ 5,120). LDBC `ic02` (k = 20) never reaches it, and its flatten rejects nothing. Reducing at `2k`
made `ic02` 2.3x (1 worker) and 1.8x (8 workers) faster and `ic09` 1.37x / 1.15x, IC geomean 0.93 / 0.94
(twin 1.01), but lost 6-13 % on two sub-millisecond queries, which reduce every `2k` rows.

## What Changes

- A top-k sink worker reduces its run for the first time when it holds more than `max(2k, one vector)`
  rows, and afterwards at the current `max(5 vectors, 2k)`. The first reduction sets the boundary early;
  later ones keep today's cadence.
- The spill rule keeps its threshold (a top-k spills when `2k` passes five vectors of rows), now a separate
  constant from the first-reduction rule.
- No change to results, plans, explain text or profile counters (the profile already reports reductions and
  boundary rejections).

Closed with their numbers in design.md: step 1 (full masks), step 2 (released extend predicates), step 3
(weak filters at the narrowest point), step 4 (skipping pre-aggregation).

## Capabilities

### Modified Capabilities
- `processor/order-by`: "Bounded top-k state" gains the first-reduction rule and the scenario "A short input gets a boundary".

## Impact

`processor` (`OrderBySink`: the reduction trigger; `reduceThreshold` and `minReduceRows` split into the
first-reduction and spill thresholds), its tests, and the stage seed only if the top-k stage's key changes
(it should not). Follow-up draft 534 (narrow the selection instead of compacting in an extend's owned
predicate at a high pass rate).

## Gate

AWS, 1 and 8 workers, four forks per cell, a twin head cell; head against base in one session.

- IC shapes (the 13 queries of the audit on LDBC SNB SF1): geomean at most 0.95 at 1 worker and at most
  0.97 at 8 workers; `ic02` faster at both; no query slower than its twin's deviation from base plus 3 %.
- Scenario top-k cells, LDBC regression (30 queries), LSQB: within noise (twin).
- If `ic07` or `ic08` lose beyond noise, the fallback form (one threshold at `max(1 vector, 2k)`) is
  measured in the same session and the better form is kept.
