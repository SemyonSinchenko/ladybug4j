# Proposal: Skip work that does not reduce rows

Status: draft stub, postponed by the maintainer (2026-12-29): hypothesis checks rather than a clean change; last in the codegen block. Codegen block, from the maintainer's ideas of 2026-12-29. Some operators do extra
work early only to hand on fewer rows: masks, owned predicates, worker pre-aggregation. Adaptive
execution can see when the rows do not get fewer and take the work back: drop it, or do it once, late,
in one fused stage. Four steps, each audited and closed on its own.

Depends on: 411-30 (the shared choice), 411-31 (the warm rule). Step 3 shares its reorderable-run
analysis with 411-9. Independent of 411-32. Step 4 needs none of them, and does not wait for 435.

## Why

The engine applies a filter as early as it can. That is right when the filter drops rows. When it
keeps nearly all of them, its early place costs more than its comparison:

- **An extend's owned predicate** runs in stages before the extend's output is final. If a stage drops
  even one row of a window, `DecodedSlotCompaction` moves every fixed-width slot decoded so far, and
  variable-width slots are decoded again at the survivors. At a 95 % pass rate nearly the whole window
  is copied to remove one row in twenty. An owned predicate never declines.
- **A neighbour semi mask** takes `RelTableScanState.expandRun` off its dense path, where decoded
  offsets already sit where they are published. Any enabled mask, however full, makes the scan test
  and rewrite every neighbour.
- **A node scan** already solves this for sampled predicates (`ScanPredicateFilter.applies`: decline
  above a kept share of 0.5, sample one batch in 16), because the filters above apply them again.
- **Worker pre-aggregation** looks every row up in a directory that no longer fits the cache when there
  are many groups. On a2 (figures in draft 435) 12.0 M rows become 9.85 M entries for 4.1 M groups: 82 %
  of the lookups find nothing, and the merge has to combine the groups again anyway.

So the mechanism exists for one operator. This change extends it to the others and adds a place where
weak filters are cheap.

## What may be dropped and what only moved

| Kind | Example | Allowed |
|---|---|---|
| Hint: another operator enforces it | mask of a hash join's key; sampled scan predicate | drop |
| Repeated later anyway | worker pre-aggregation: the merge combines groups again | skip |
| Enforcing: nothing else applies it | extend's owned predicate, plain `WHERE` filter | move later in the pipeline, never drop |

A mask that is itself the predicate is enforcing and is out of scope: index-scan masks, masks that
bound or end a recursive search, path-property build masks.

## When a late filter is cheaper

Per row at the early place, with joint pass rate `p` of the weak filters, early cost `c_e` (stages,
compaction, second decode), late cost `c_l` per evaluated row in one fused stage, `D` the cost of the
steps in between, and `m` the rows that reach the late place per row that enters them:

    late wins when  (1 - p) * D  +  m * c_l  <  c_e

Two consequences shape the design:

- **"The end of the plan" is often the wrong place.** In a graph query the steps in between often
  multiply rows (`m > 1`), and a filter moved past an extend is evaluated once per expanded row. With
  illustrative costs `c_e = 3`, `c_l = 1`, `D = 20` ns, late wins at `p = 0.95` only for `m < 2`, and at
  `p = 0.90` only for `m < 1`. The late place is therefore the *narrowest legal point*, by default
  directly above the operator that owned the filter.
- **Weak filters are weak only one by one.** Three independent filters at 0.95 keep 0.86 together,
  five at 0.90 keep 0.59. The set is judged by its joint pass rate, never by each filter's own.

## What Changes

### Step 1: a full mask is not enabled

`SemiMasker.finalizeState` knows the exact masked count and domain before any target runs. If the
share is at or above a limit (0.9 proposed) and the mask is a hint, the target runs unmasked. This is
an exact fact: no sampling, no exploration.

- The decision is per target, not per mask. `MaskBindings.resolve` unions the masks of several
  maskers, so leaving out a full one would *narrow* the union and lose rows. If any contributing mask
  of a table is full, that table's target is unmasked.
- The share counts nodes, not edges. A mask that holds 95 % of the nodes but misses the hubs still
  drops many edges, so step 1 leaves masks of extensions to the audit: if degrees matter, extensions
  sample dropped edges as node scans sample rows.
- Optional: set bits only accumulate, so a worker whose own mask passes the limit can stop marking.
- **Scope: the target side only.** By the time a mask is finalized, its plan has paid for it: the
  probe side was accumulated before the build, and the masker marked every key. In
  `custom/scan/sc4` (LDBC-shaped SF1, laptop, 12 workers) the masker alone costs 411 ms of CPU for a
  fully dense mask; step 1 saves only the masked scan. A worker cannot stop marking early either,
  since its share of the domain reaches the limit only near the end. Two other places own the rest:
  the plan-time estimate that placed the mask (the probe counted by flat tuples, not join keys) is
  fixed in 432, and a statement whose mask measured fully dense in an earlier execution is planned
  again without it by re-planning on observed facts (draft 527, which replaced
  430; its maintainer-chosen form re-plans within the execution, so this next-execution trigger is
  an open item there).

### Step 2: an extend gives its weak predicates back

The mapper prepares two forms of an extend whose owned predicates are error-free: *owned* (today) and
*released*, where the extend emits its rows undisturbed and one `Filter` directly above it applies
the released set by narrowing the selection. The released filters form one conjunction, so they fuse
into one region, together with the filters already there.

- Two forms only: all owned, or all weak ones released. No search over subsets. A strong predicate of
  the same extend stays owned.
- **Gate, then measure.** The released form becomes a candidate only when the sampled joint pass rate
  of the set is at least 0.9. Then 411-30's rule decides by time.
- **What is timed.** Moving work out of the extend makes the extend cheaper and the filter dearer, so
  neither operator's own time decides. The unit is the time of the pipeline segment from the extend to
  the released filter, per relationship *read before any predicate*. That count is the same in both
  forms and evens out hubs.
- **Coming back.** The early joint pass rate is not visible while released, but the late filter counts
  its own; directly above the extend the two are the same. If it falls below the gate, the next
  morsel runs owned.
- Released filters need their columns, and an owned predicate-only column is not materialized today
  (change 426). The released form decodes and carries it; the batch layout reserves the slot in both
  forms. This cost is inside the timed segment.

### Step 3: collect weak filters of a pipeline at its narrowest point

Where a pipeline has weak filters at two or more places, one late fused stage applies all of them.
Its place is chosen at prepare from the legal points, by the least estimated rows, and is not moved at
run time. The choice stays between two forms: planned, or all weak filters late. Orders among strong
filters and probes belong to 411-9.

A filter may move up past an operator only if:

1. the filter is error-free;
2. **no operator it passes can raise an error**, since that operator would now see rows the filter
   used to remove (`WHERE e.w > 0` guarding `10 / e.w`). The same holds for a dropped mask;
3. its columns are still in scope, in a group the operator neither flattens nor reduces;
4. the operator does not keep rows by position (limit, skip, top-k, capped distinct), is not a semi
   masker, and does not end the pipeline. A join build, aggregate or sort is never crossed.

### Step 4: a worker stops pre-aggregating

Skipping needs no new structure. A worker's entries already go to hash partitions, a directory reset
already lets one key have several entries in a partition, and `HashAggregateScan` already merges each
partition. Skipping means: hash the keys, append one entry per tuple to its partition, update it, and
never touch the directory.

- **When to look.** Only at a directory reset at maximum capacity. An aggregate that never fills its
  directory never skips, so small-group queries are untouched by construction.
- **What to look at.** The duplicate share `d` of the rows since the last reset: rows that found their
  entry, over all rows. Both counts are exact and nearly free, so there is no sampling. On a2 `d` is
  0.18 on average.
- **The rule.** Skipping saves the lookup `c_d` on every row and adds one entry per duplicate, which is
  appended (`c_a`) and merged later (`c_m`). It wins when `c_d > d * (c_a + c_m)`.
- **Measured time per morsel cannot decide this one.** The merge runs in a later pipeline, so a worker
  would see only the savings and always skip. The audit fits a limit on `d` from whole-query times and
  the rule uses that limit. This is the one step that does not use 411-30's choice.
- **Coming back.** After a fixed number of rows (eight directory fills proposed) the worker fills one
  directory normally and looks again, since input is often clustered by key.
- **Memory.** Skipping stores more entries: on a2 up to 12.0 M instead of 9.85 M, about 22 % more. A
  worker whose spill grant would not cover that keeps pre-aggregating.
- **Never** for a capped distinct (its cap counts distinct entries in the directory), for an aggregate
  with a `DISTINCT` argument (its table is keyed by the group's entry, so duplicates would stop
  matching), or for states of variable size (`COLLECT`, string `MIN`/`MAX`) until measured.

If 435 lands first, the rows go to its radix partitions and the rule stays. Storing raw input rows
instead of whole aggregate states would shrink the extra entries, and belongs to 435.

### Safety of a switch

For steps 2 and 3, every enforcing filter must run at least once on every row; running twice is
harmless. Forms change at morsel boundaries only. Going late, the late filter is on before the early
one goes off; coming back, the early one is on before the late one goes off. An operator that can hold rows across a morsel
boundary between the two places keeps the late filter on until it is drained; the audit lists them.

## Not included

- **Re-planning the join order.** The estimator gives most relationship predicates a selectivity of
  0.1; a filter seen to keep 95 % means the join order rests on a tenfold error. Feeding observed pass
  rates back to the planner is worth more than this change on such queries, and belongs to draft 527
  (which replaced 430). This change reports the rates so 527 can read them.
- Moving a filter across a pipeline breaker, and moving filters that may raise.

## Earlier decisions

- **Superseded (maintainer, 2026-12-29):** `history/decisions.md`, "No run-time stage reordering from
  observed pass rates; no estimates for arithmetic predicates", its first half only. The entry had no
  measurement of its own and rested on K7: 40 synthetic cells, one thread, one session. 411-7 has since
  made measured per-morsel choices the default. The entry's status is updated when this change is
  archived. The half on arithmetic predicates stays.
- **K7 itself stays.** It forbids choosing a kernel flavour per batch by density or statistics, inside a
  hot loop. Nothing here does that: forms change at morsel boundaries, at a directory reset, or before a
  pipeline starts. In steps 2 and 3 the pass rate only nominates a candidate and measured time decides.
- "Extend owns its predicates" was adopted because a filter above the extend cost more (typed extend
  0.851, a02 0.52 of the tree before). Step 2 must beat that at high pass rates or close.

## Audit first

1. **Is there anything to win?** Over LDBC, LSQB, FinBench, SNB, scenario, temporal, types and fan-out:
   per owned predicate set and per mask, joint pass rate, masked share, edges dropped, compacted bytes,
   and share of query time. No fan-out filter cell passes more than about 10 %, so the corpora may not
   show the case.
2. **New cells.** Fan-out filters at 50, 90, 95, 99 and 100 % pass, degrees 1-1,024, with one and three
   predicates, and with 0, 1 and 4 projected relationship properties. Force both forms in interpreted
   and generated mode. This gives the real gate for step 2 in place of 0.9.
3. **Masks.** The same grid with a masked extension at a share of 0.5-1.0, mask on and off, spread
   evenly and missing the hubs.
4. **Step 3 only if** at least one corpus query has two weak filters at different places in one
   pipeline and a legal point with `m` near or below 1.
5. **Pre-aggregation.** A grid of group counts (0.5x to 100x the maximum directory) by duplicate share,
   uniform, skewed and clustered, with 1, 2 and 8 workers: whole-query time, bytes and merge time with
   skipping forced on and off. This fits the limit on `d`. Then a1, a2, j1 and j2: the share per reset,
   and where they fall on the grid. Keep the limit only if one value serves the whole grid.

Close a step whose best form wins less than noise on every cell at or above the gate.

## Requirement deltas

- storage/provider-contract "Sampled and owned scan predicates" and "Extend owns its predicates"
  (modified): owned predicates run on every batch *unless released to the filter directly above*. The
  scenario "Unselective owned predicates" changes for the extend.
- storage/provider-contract "Neighbor masks and projected relationship properties" and
  processor/id-hash-join "Masks consumed by scans and extensions" (modified): a target MAY ignore a
  mask that a join above enforces.
- processor/pipeline-runtime (added): "Weak filters move late".
- processor/hash-aggregate "Bounded worker pre-aggregation" (modified): after a reset at the maximum, a
  worker MAY append entries without the directory. "Aggregate profile counters" (modified): rows
  appended without a lookup.

Scenarios:

- **A weak predicate is released.** WHEN an extend's error-free predicate keeps 99 % and the released
  form measures faster, THEN later morsels run released, the profile shows the form, the pass rate and
  the switch, and the rows equal the owned form's.
- **A filter turns selective.** WHEN the first morsels keep 99 % and later ones 1 %, THEN the owned form
  returns within a bounded number of morsels.
- **A dense mask is not planned again.** WHEN a statement's probe-to-build mask measured fully dense in
  an earlier execution, THEN a later execution of the statement is planned without it (through draft 527's
  re-planning, which replaced 430 and lists this trigger as open; this change only reports the
  measured density where 527 can read it).
- **A full mask among several.** WHEN two maskers target one scan and one mask is full, THEN the scan
  runs unmasked and no row is lost.
- **A guard stays.** WHEN `e.w > 0` keeps 99 % and `10 / e.w > 1` is evaluated above it, THEN `e.w > 0`
  does not move past the division, and no error is raised.
- **Limits.** WHEN a limit lies above the extend, THEN no filter moves past it.
- **Nearly unique keys.** WHEN a worker aggregates twenty times its maximum directory of distinct keys,
  THEN it skips the directory for most rows, and groups and values equal the run that never skips.
- **Clustered input.** WHEN the first rows are unique and the rest fall into 100 groups, THEN the worker
  returns to pre-aggregation within one skip period.
- **Exclusions.** WHEN a capped distinct or a `COUNT(DISTINCT x)` runs over nearly unique keys, THEN no
  row skips the directory.

## Tests

- Differential: a test seam picks the form at random per morsel from a fixed seed, over 1 and 4
  workers; every query of the relational test corpora equals the interpreted result as a multiset,
  errors included.
- Switches in both directions while an extend still has batches of its last bound node to emit.
- Skipping forced on and off per directory fill at random, over every key type, null keys, NaN and
  signed zeros, with and without spilling; equal results and no leak.
- Released columns of every fixed and variable width, with nulls; no per-batch allocation.

## Gate

AWS, 1 and 8 workers, four forks, with a noise cell. New cells at or above the gate: geomean at most
0.95. Every existing cell, fan-out `filter-10` above all: no loss beyond noise. LDBC and LSQB within
noise. Step 4 also a1, a2, j1 and j2 at SF0.1 and SF1, with and without the spill profile: none slower,
and none spills that did not before.

## Capabilities

storage/provider-contract, processor/id-hash-join, processor/pipeline-runtime,
processor/hash-aggregate, codegen/fused-stages.

## Impact

`processor` (mapper, extend, semi masker, segment timing, hash aggregate), `storage`
(extend row filter), `codegen` (region over released filters), `benchmark` (fan-out cells). Steps 1
and 4 touch `processor` only and are the smallest.
