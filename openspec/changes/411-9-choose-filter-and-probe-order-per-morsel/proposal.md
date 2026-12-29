# Proposal: Choose filter and probe order per morsel by measured time

Status: draft stub, approved by the maintainer (2026-12-29): the per-morsel choice is the plan. Codegen block, part 9 of 11 (the former draft 413, items 1-4; its item 5 is part 4
and its row-order delta part 3). Needs parts 2, 3 and 7.

Source: Schmidt, Neumann (TUM), "Efficiently Compiling Dynamic Code for Adaptive Query Processing"
(Dynamic Blocks), ADMS 2022 (Umbra).

## What the paper does

- **Dynamic Blocks.** Umbra compiles every variant of a pipeline fragment into one program (alternative,
  optional and reorder blocks), switching variants without recompiling; compiling each variant
  separately cost over an order of magnitude more compile time and gave no better code.
- **Strategy.** The first morsels explore the variants, five morsels each; the variant with the lowest
  average runs on the rest, and only it is recompiled with LLVM. One exploration phase, no
  re-exploration (suggested: watch the chosen variant and re-explore on drift). An optimizer pass
  adapts only operators likely to gain that have enough morsels to pay for exploration.
- **Optimizations.** Dynamic predicates (one branch over all conjuncts or one per conjunct, and their
  order); dynamic join order of hash-join probes, Bloom-filter early probes and selections of one
  pipeline, for inner and right-semi probes whose keys come from the pipeline input; predicates may
  move between the probes.
- **Results.** On JOB, 25 % faster on average in 90 of 114 queries, some over 2x; half gained under
  5 %, and 29 of 163 lost slightly to exploration.

## What Ladybug4j already has

- `AdaptiveConjunctOrder` (opt-in; processor `AdaptiveFilter`) orders a run of up to six error-free
  filters at run time by an exact subset program over sampled joint pass patterns and measured time
  per row per conjunct. Limits: interpreter only and ends an expression region (its filters never
  fuse); each conjunct timed alone over the full input (no form comparison, no sparse-selection cost);
  no probe, semi-mask check or in-scan predicate.
- Filter forms by exact batch facts (word form, compare-to-bitmask flavour), and part 7's selector.

## What Changes

1. **Variants on part 7's selector.** k morsels per variant (the paper uses 5), normalized by input
   rows, inside part 7's exploration bound. At most four candidates per run: the planned order, the
   order `AdaptiveFilter`'s subset program computes, the word or per-conjunct form where the codegen
   specs allow it, and the static rank of part 4. Equal candidates collapse. Exploitation: the winner,
   with a drift check. The planned form keeps the last winner.
2. **Explore interpreted, compile the winner.** Reordering kernel and operator calls in the
   interpreter is cheap; the generated stage is requested for the chosen order only, with the order in
   its cache key, through the compile service, warmed on shadow batches (part 6) and compared with the
   interpreted winner by part 7 (the two paths have different cost ratios; the paper's TPC-H Q8 lost
   about 10 % for that reason). A drift changes the interpreted order freely and requests a new class
   only when the expected gain exceeds its JIT cost, at most a fixed number per run (candidate 2).
   Rejected for now: one class holding every variant behind a per-batch index (C2 prunes untaken
   branches behind uncommon traps, so a later switch deoptimizes).
3. **Dynamic filter order.** Orders of an error-free filter run (a filter that may raise stays in place)
   and, where allowed, its per-conjunct or word form. The audit decides whether `AdaptiveFilter`
   remains a separate operator or its sampling moves into the selector so the filters can fuse.
4. **Dynamic probe order.** Orders of consecutive probe-side steps in one pipeline: inner and semi
   hash-join probes with flat keys, semi-mask checks, error-free filters. A step is reorderable only if
   its keys come from the pipeline input, it neither flattens a group another step reads nor changes
   multiplicity another step depends on, and it raises no error. The physical mapper marks the runs.
5. **Projections after a later filter** (candidate, from [SML] §2.2, whose outer-product template
   computes an expensive expression only where a sparse input is non-zero). In a region where a
   projection step precedes a filter that does not read it, evaluate the projection only over the
   rows the filter keeps. Only for projections that raise no error (error order stays as written).
   Audit: count such regions in the corpora and their projection cost; close the item if none pays.

## Audit first

- Count the reorderable filter runs and probe chains with enough morsels in the LDBC, LSQB, FinBench,
  SNB and scenario/types corpora; for the largest, time every order with forced orders (planned, best,
  `AdaptiveConjunctOrder`'s). Close an item whose best order beats the planned one by less than noise.
- Time the orders in both paths and count the runs whose best order differs between them.

## Gate

Geomean at most 0.98 on the queries with adapted runs, no query above 1.05, identical results
including error outcomes; compared with `AdaptiveConjunctOrder` on its own workloads.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` (variants, the order in the cache key)
- `processor/pipeline-runtime` (reorderable runs, profile)
- `optimizer/rules` (`AdaptiveConjunctOrder`'s fate, marking of reorderable runs)

## Impact

`processor`, `codegen`, `optimizer`; allocation-budget tests for the selector (per morsel only),
differential tests of every order against the planned one.
