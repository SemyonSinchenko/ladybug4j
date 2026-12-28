# Proposal: Choose filter and probe order per morsel by measured time

Status: draft stub from the maintainer's request of 2026-12-28. It builds on draft
`411-make-hybrid-execution-the-default` and reuses that draft's per-morsel selector. Scope to be
designed.

Source: Schmidt, Neumann (TUM), "Efficiently Compiling Dynamic Code for Adaptive Query
Processing" (Dynamic Blocks), ADMS 2022 (Umbra).

## What the paper does

- **Dynamic Blocks (section 3).** Umbra compiles every variant of a pipeline fragment into one
  program, so it can switch variants without recompiling. Alternative blocks pick one of several
  equivalent implementations, optional blocks switch code on or off, and reorder blocks permute
  commutative fragments such as predicates or probes.
  - With Umbra's own x86 compiler, the variant is assembled by copying fragments and patching
    jumps.
  - With C or LLVM, computed gotos switch the variant, at a higher run-time cost.
  - Compiling each variant separately cost over an order of magnitude more compile time and gave
    no better code.
- **Execution strategy (section 4).** The first morsels explore the variants, five morsels each,
  and record their run times. The variant with the lowest average then runs on the remaining
  morsels. Only that variant is recompiled with LLVM, without the dynamic blocks. There is one
  exploration phase and no re-exploration; the authors suggest watching the chosen variant's time
  and re-exploring when it drifts. An optimizer pass adapts only operators likely to gain that also
  have enough morsels to pay for the exploration.
- **Two optimizations (section 5).**
  - Dynamic predicates choose between one branch over all conjuncts (branch-free) and one branch
    per conjunct, and reorder the conjuncts.
  - Dynamic join order reorders the hash-join probes, Bloom-filter early probes and selections of
    one pipeline. It covers only inner and right-semi probes whose key columns come from the
    pipeline input, not from another probe's payload. Predicates may move between the probes
    (pull-up), since a selective probe into a small hash table can be cheaper than a string
    predicate.
- **Results (section 6).** TPC-H, TPC-DS and SSB at SF10, plus JOB, on 32 threads. 163 of 251
  queries qualified. On JOB, runtime improved by 25 % on average in 90 of 114 queries, and some
  queries ran more than 2x faster. Half the queries gained under 5 %, and 29 of 163 lost slightly
  to the exploration overhead. The authors recompile only the winner because re-exploring would
  mean recompiling with LLVM.

## What Ladybug4j already has

- **`AdaptiveConjunctOrder`** (opt-in, optimizer/rules spec): it orders a run of error-free filters
  at run time from sampled joint pass patterns by an exact subset program. That is selectivity, not
  measured time. It cannot see that a string predicate costs more per row than an integer one, or
  that one form branches less than another.
- **Filter forms chosen by exact batch facts**: the word form and the compare-to-bitmask flavour
  (codegen specs). The rule now also allows known (measured) facts; see "Maintainer decisions".
- **Per-morsel switching between interpreted and generated stages**: adaptive mode, and the
  measured selector draft 411 adds.

Missing:

- choosing an order by measured time;
- reordering hash-join probes and semi-mask checks within a pipeline at run time.

## What Changes

1. **One variant selector.** Draft 411's per-morsel measured selector gets a second use: choosing
   among a stage's variants as well as between interpreted and generated. One component, one
   profile format.
   - Exploration: k morsels per variant (the paper uses 5), measured with the existing clock pair
     per morsel and normalized by input rows.
   - Exploitation: the winner, with a small re-exploration share or a drift check.
   - Statement memory: the next execution starts on the last winner.
2. **Explore interpreted, compile the winner.** This is the JVM's counterpart of Umbra's
   recompile-the-winner step. In the interpreter, reordering a filter run or a probe chain means
   reordering kernel and operator calls, which is the Micro Adaptivity case and cheap. The
   generated stage is requested for the chosen variant only, with the order in its canonical cache
   key, through draft 411's background compile service.
   - Rejected for now: one generated class holding every variant, selected by a per-batch index.
     C2 prunes branches not taken during warm-up behind uncommon traps, so switching variants after
     exploration would deoptimize. `KernelJitStabilityTest` counts exactly those deoptimizations.
   - If a measurement later wants in-class variants, each variant's loop gets its own method (the
     one-hot-loop-per-method rule) behind a dispatch per batch.
3. **Dynamic filter order.** Variants are the orders of an error-free filter run (a filter that may
   raise stays in place, as `AdaptiveConjunctOrder` already requires) and, where the codegen specs
   allow both, its per-conjunct or word form. Decide with the audit whether this replaces
   `AdaptiveConjunctOrder` or seeds its exploration with that rule's sampled order.
4. **Dynamic probe order.** Variants are the orders of consecutive probe-side steps in one pipeline:
   - inner and semi hash-join probes with flat keys;
   - semi-mask checks;
   - error-free filters.

   A step is reorderable only if its keys come from the pipeline input, not from another step's
   payload; it neither flattens a group another step reads nor changes multiplicity in a way
   another step depends on; and it raises no error. The physical mapper marks the reorderable runs,
   as the optimizer marks adaptive filters today.

## Audit first (laptop for attribution, AWS for numbers)

- Count the reorderable filter runs and probe chains in the LDBC, LSQB, FinBench, SNB and
  scenario/types corpora. Only runs with enough morsels count.
- For the largest ones, time every order with forced orders and compare: the planned order, the
  best order, and `AdaptiveConjunctOrder`'s order. Close an item whose best order beats the planned
  one by less than noise on every query.

## Gate

Geomean at most 0.98 on the queries with adapted runs, no query above 1.05 (the exploration
overhead must stay within it), and identical results, including error outcomes. Compare against
`AdaptiveConjunctOrder` on its own workloads.

## Maintainer decisions (2026-12-28)

- **Row order is not guaranteed, even with one worker.** This change's delta relaxes the
  pipeline-runtime requirement "Result ordering": without an ordering operator, only the multiset
  of rows is promised. Probe reordering may therefore change row order. Tests that compare
  unordered results as ordered lists, under one worker, must compare multisets or pin the variant
  through the internal execution options.
- **Choices come from exact batch facts and from known facts.** AGENTS.md and the README invariant
  now read: kernels with several flavours, and stages with several variants (an order, a form, or
  the interpreted and generated paths), choose per batch or per morsel from exact batch facts and
  from values measured on earlier batches, morsels or executions of the same stage. Never per row,
  never from an estimate without a decision record. So this change may also choose a filter's
  form by measured time. Its delta must then modify the codegen/kernel-emitter requirement "Plain
  Java generated stage classes", whose sentence "A stage's loop flavour SHALL be chosen once per
  batch from exact batch facts (...), never per row or from an estimate" allows only batch facts.
  Draft 411 relies on the same rule for its interpreted-or-generated choice.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime` ("Result ordering" relaxed: delta in `specs/`)
- `codegen/kernel-emitter` ("Plain Java generated stage classes": flavour choice from known facts)
- `codegen/fused-stages` (variant selector, cache key holds the order)
- `processor/pipeline-runtime` (reorderable runs, profile)
- `optimizer/rules` (`AdaptiveConjunctOrder`'s fate, marking of reorderable runs)

## Impact

`processor`, `codegen`, `optimizer`; allocation-budget tests for the selector (per morsel only),
differential tests of every order against the planned one.
