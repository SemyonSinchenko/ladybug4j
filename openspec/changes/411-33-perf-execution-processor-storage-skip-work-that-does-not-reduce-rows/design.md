# Design: Skip work that does not reduce rows

## Context

The proposal of 2026-12-29 named four steps (a full mask is not enabled; an extend releases its weak
predicates; weak filters collect at the narrowest point; a worker stops pre-aggregating) and asked for an
audit before any of them is built. The audit ran on the laptop (direction and attribution only) and on
AWS. It found that none of the four steps reaches the gate, and that the one measured win in the
audit's scope is a different piece of work that does not reduce rows soon enough: a top-k sink that
holds no boundary for the whole of a short input, so the flatten below it and the sink's own pre-filter
reject nothing.

This design records the audit, closes steps 1-4 with their numbers, and designs the one mechanism the
change now builds (step 5).

## Audit

### Corpus (laptop, SF1, 4 workers, profiles)

- LDBC (30 queries): every semi mask below 1 % dense; no owned extend predicate drops rows at a high pass
  rate; warm queries run below a millisecond.
- Fan-out `filter-10` and scenario `edge-*`: owned predicates keep about 10 % (selective, owned is right).
- Dense (density 1.0) hint masks: `lsqb-q3`, `q8`, `bi02`, `bi04`, `bi05`, `sc4`. The masker costs about
  12 ns per marked row (`sc4`: 24 of 84 ms of pipeline CPU); the target-side scan costs little.
- `lsqb-q8`: an extend whose mask holds 0.78 of the nodes drops 152 of 3.1 M edges.
- No aggregate directory reset at maximum capacity in the LDBC, LSQB, scenario and fan-out corpora; only the
  synthetic fan-out grouping cells below reset.
- No corpus query has weak filters at two places of one pipeline (step 3's precondition).
- Top-k: `ic02` marks a flatten with a boundary key, but the boundary is never set: the first reduction
  waits for `max(5 vectors, 2k)` = 10,240 rows per worker, more than the worker's whole input. `ic09`'s
  flatten rejects 1.48 M of 1.53 M rows once a boundary exists.

### AWS cells

AWS `c7i.4xlarge` host C, C1E/C6 disabled, Temurin 25.0.4.1, benchmark runner, adaptive mode, 1 worker
(CPUs 2-3) and 8 workers, **2 forks** per cell, 10 runs after a 10-15 s warm-up, 2027-01-01/02. `base` is
the tree of 2027-01-01 with scratch switches (system properties, removed since), each switch cell the same
jar with one switch on, `twin` a second base cell in the same session. Warm medians, ratio switch / base;
every cell's result checksums equal base. Datasets: `fanout` (synthetic: `F` nodes in degree buckets
1-1,024, `E` edges with `weight` uniform in 0-999, `G` targets with a `payload`), LDBC SNB SF1,
`hf-lsqb-sf1`, `scenario-medium`.

| cells | switch | 1 worker | 8 workers | twin 1 / 8 |
|---|---|---|---|---|
| owned predicates, 16 (`c-<degree>-<pass ‰>`, `s-` with 2 projected properties) | release all (`Filter` above) | 1.454 | 1.451 | 0.994 / 1.008 |
| grouping, 5 (`g-*`) | skip the directory after a reset at `d` < 0.5 | 0.964 | 0.971 | 0.992 / 1.003 |
| masked extends, 4 (`m-*`) | ignore a mask holding ≥ 85 % | - | 0.980 | - / 1.005 |
| masked extends, 4 | no masks, no marking | - | 0.975 | - / 1.005 |
| LDBC shapes with masks, 8 | ≥ 85 % / none | - | 0.988 / 0.982 | - / 1.002 |
| LSQB, 9 | ≥ 85 % / none | - | 1.002 / 1.000 | - / 0.995 |
| IC shapes, 13 | first top-k reduction at `max(1 vector, 2k)` | 0.950 | 0.981 | 1.009 / 1.011 |
| IC shapes, 13 | top-k reduction at `2k` | 0.930 | 0.944 | 1.009 / 1.011 |
| scenario top-k, 2 | `max(1 vector, 2k)` / `2k` | 0.981 / 0.993 | 0.986 / 0.987 | 1.002 / 1.005 |

Per query, where a switch moved a cell beyond its twin:

- Release all: `c-0001-100` 4.69 (owned wins by compaction-free dropping at low pass), `c-0004-*` 1.9-2.8,
  `c-0064-990` 0.93 / 0.96, `c-1024-990` 0.68 / 0.71, `c-1024-1000` 0.97 / 1.10. Released wins only where
  a degree-1,024 window drops about 1 % of its rows.
- No masks: `m-99` 0.88, `m-90` 0.91, `sc4` 0.94; `m-jn` (a mask that holds 1.2 % and drops most edges)
  1.15, `bi06` 1.07. The saving is the masker's marking, which step 1 cannot skip; dropping the mask is
  a per-statement plan choice.
- Top-k at `2k` (1 / 8 workers): `ic02` 0.43 / 0.56, `ic09` 0.73 / 0.87, `ic11` 0.96 / 0.90; losses
  `ic08` 1.13 / 1.00 (twin 1.06 / 1.00, a 0.64 ms query), `ic07` 1.08 / 1.06 (0.42 ms), `ic03` 0.99 / 1.05
  (twin 1.03). At `max(1 vector, 2k)`: `ic02` 0.56 / 0.81, `ic09` 0.82 / 1.00, `ic08` 1.07 / 1.00.

The scratch top-k switch lowered the one constant both thresholds read, so it also registered every
top-k of the IC cells as a spillable consumer; the design below separates the two.

## Decisions

### Step 1 (a full mask is not enabled): closed

Ignoring a mask of 85 % or more at the target wins 2 % on the mask cells and 1 % on the LDBC shapes,
0 % on LSQB, against a gate of 0.95 on new cells. The prototype was the fair form of step 1 (the exact
count at `MaskBindings.resolve`, per target, union rule kept). What a dense mask costs is its marking,
paid before its density is known; not planning it is a per-statement re-plan on the measured density, an open trigger of draft 529 (which replaced 430), and the plan-time
estimate behind it is draft 432. The semi masker's exact density is already a profile counter that 529
can read; no report is added here.

### Step 2 (an extend releases its weak predicates): closed

Releasing every owned predicate to a `Filter` above loses 1.45x overall. An oracle that picks the faster
form per cell would reach 0.959 (1 worker) and 0.968 (8 workers) over the twelve cells at 99 % pass or
more, above the gate, and no corpus query has such an extend. The prototype was a fair upper bound of the
released form (the filter above fused in adaptive mode, no choosing overhead). The one loss of the owned
form, a high-degree window that drops a few rows (`c-1024-990`: owned 9.3 ms, released 6.3 ms), is the
cost of compacting decoded slots to drop them. Narrowing the selection instead inside the extend, without
any plan change, is draft 534.

### Step 3 (weak filters at the narrowest point): closed

Its precondition is not met: no corpus query has weak filters at two places of one pipeline.

### Step 4 (a worker stops pre-aggregating): closed

Skipping the directory after a reset with a duplicate share below 0.5 wins 3.6 % (1 worker) and 2.9 %
(8 workers) on synthetic grouping cells only (best `g-1m` 0.94, `g-edge` 0.94), and no corpus query resets
its directory; the laptop profile shows the merge growing by most of what the worker saves (g-pair
aggregate 149 → 110 ms, merge 80 → 103 ms). The gate (0.95) is missed. The prototype was fair for the
rule as proposed; storing raw rows instead of whole states in the skipped path belongs to draft 435.

### Step 5 (a top-k sets its first boundary early): built

A top-k sink worker reduces its run for the first time once it holds more than
`max(2k, one vector)` rows (`k` is `skip + limit`), and from then on at the native threshold
`max(5 vectors, 2k)`. The first reduction gives the worker its boundary, which the sink's first-key
pre-filter and a marked flatten below it use to reject rows; later reductions only bound the run, and
repeating small sorts every `2k` rows is what made the `2k` switch lose on the sub-millisecond `ic07` and
`ic08`. One vector is the floor: below it a reduction sorts fewer rows than one batch brings.

- The spill rule is unchanged: a top-k registers a spillable consumer exactly when `2k` passes the
  smallest native threshold (processor/order-by "Full sort spills sorted runs"). The threshold constant of the spill rule and
  the first-reduction rule are separate.
- Results do not change: a reduction keeps the first `k` rows of a sorted run, ties kept by the
  boundary's at-or-before rule, whenever it runs.
- The hypothesis of the split (the wins of `2k` without its repeated-sort losses) is the gate's to
  check; if it fails, the fallback form is one threshold at `max(1 vector, 2k)`, the better of the two
  measured switches on the losing queries.
- Native reduces at `max(5 vectors, 2k)` throughout (`TopKBuffer::reduce`, `MIN_SIZE_TO_REDUCE`); that is
  a native performance choice, not a semantic one, and results equal native's.

## Earlier decisions

- "No run-time stage reordering from observed pass rates" (history/decisions.md) stays as it is: steps 2
  and 3, which would have superseded its first half, are closed.

## Risks

- A top-k over a long input reduces once more than today (the first, smaller reduction). Its cost is one
  sort of at most `max(2k, 1 vector)` rows; the gate's scenario top-k cells and the LDBC regression cells
  check it.
- A top-k with a large `k` (`2k` above one vector) keeps its first threshold at `2k` and gains nothing; the
  rule is unchanged for it.
