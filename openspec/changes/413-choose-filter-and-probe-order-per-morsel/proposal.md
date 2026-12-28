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

- **`AdaptiveConjunctOrder`** (opt-in, optimizer/rules spec; processor `AdaptiveFilter`): it orders a
  run of up to six error-free filters at run time by an exact subset program over sampled joint pass
  patterns and the measured time per row of each conjunct (capped at 16 times the batch's fastest).
  So it already sees that a string predicate costs more than an integer one. Its limits are:
  - it runs on the interpreter only and ends an expression region, so its filters are never fused;
  - it times each conjunct alone over the full input, so it cannot compare forms (one branch per
    conjunct against the word form), nor the cost of a conjunct over a sparse selection;
  - it covers no probe, no semi-mask check and no predicate that a scan or an extend took.
- **Scan and extend predicate stages** (`ScanPredicates`; storage/provider-contract "Scan predicate
  pass estimates"): fixed-width predicates first, then ascending estimated pass fraction. The order
  ignores each stage's cost, although the first stage to read a column also pays for its decode.
- **Filter forms chosen by exact batch facts**: the word form and the compare-to-bitmask flavour
  (codegen specs). The rule now also allows known (measured) facts; see "Maintainer decisions".
- **Per-morsel switching between interpreted and generated stages**: adaptive mode, and the
  measured selector draft 411 adds.

Missing:

- choosing among whole orders and forms by measured time, in generated code too;
- the decode cost in the order of in-scan predicates;
- reordering hash-join probes and semi-mask checks within a pipeline at run time.

## What Changes

1. **One variant selector.** Draft 411's per-morsel measured selector gets a second use: choosing
   among a stage's variants as well as between interpreted and generated. One component, one
   profile format.
   - Exploration: k morsels per variant (the paper uses 5), measured with the existing clock pair
     per morsel and normalized by input rows, inside draft 411's exploration time bound.
   - **At most four candidates per run.** Four conjuncts have 24 orders, which at 5 morsels each is
     120 morsels of exploration. The candidates are the planned order, the order that
     `AdaptiveFilter`'s subset program computes from its samples, the word or branch-free form where
     the codegen specs allow it, and one order by the static rank of item 5. Equal candidates
     collapse into one.
   - Exploitation: the winner, with a small re-exploration share or a drift check.
   - Memory: the planned form keeps the last winner, and the next execution starts on it.
2. **Explore interpreted, compile the winner.** This is the JVM's counterpart of Umbra's
   recompile-the-winner step. In the interpreter, reordering a filter run or a probe chain means
   reordering kernel and operator calls, which is the Micro Adaptivity case and cheap. The
   generated stage is requested for the chosen variant only, with the order in its canonical cache
   key, through draft 411's background compile service.
   - **The interpreter's winner is a hypothesis for the generated stage.** The two paths have
     different cost ratios. The paper reports this effect between its two compilers: TPC-H Q8 lost
     about 10 % because the explored and the final program differ. After warm-up, the generated
     winner is compared with the interpreted winner by 411's selector, and a loss keeps the
     interpreter. The audit measures how often the two paths disagree on the best order.
   - **Hysteresis on compiled orders.** Every new order is a new key, and so a new class and another
     50-140 ms of JIT time. A drift changes the interpreted order freely. It requests a new class only
     when the expected gain over the remaining and recorded work exceeds that cost, and never more
     than a fixed number of classes per run (candidate: 2).
   - Rejected for now: one generated class holding every variant, selected by a per-batch index.
     C2 prunes branches not taken during warm-up behind uncommon traps, so switching variants after
     exploration would deoptimize. `KernelJitStabilityTest` counts exactly those deoptimizations.
   - If a measurement later wants in-class variants, each variant's loop gets its own method (the
     one-hot-loop-per-method rule) behind a dispatch per batch.
3. **Dynamic filter order.** Variants are the orders of an error-free filter run (a filter that may
   raise stays in place, as `AdaptiveConjunctOrder` already requires) and, where the codegen specs
   allow both, its per-conjunct or word form. `AdaptiveConjunctOrder`'s sampled order seeds the
   exploration as one candidate. Its subset program finds a good order without running every order, so
   it is kept rather than replaced. The audit decides whether the separate `AdaptiveFilter` operator
   remains, or whether its sampling moves into the selector so that the filters can fuse.
4. **Dynamic probe order.** Variants are the orders of consecutive probe-side steps in one pipeline:
   - inner and semi hash-join probes with flat keys;
   - semi-mask checks;
   - error-free filters.

   A step is reorderable only if its keys come from the pipeline input, not from another step's
   payload; it neither flattens a group another step reads nor changes multiplicity in a way
   another step depends on; and it raises no error. The physical mapper marks the reorderable runs,
   as the optimizer marks adaptive filters today.
5. **Order of in-scan predicate stages.** Rank by `c / (1 - p)` instead of `p` alone, where `p` is the
   estimated pass fraction and `c` the stage's cost per input row, including the decode of the columns
   no earlier stage decoded. This is the classic rank for conjuncts, except that a shared column
   makes the costs depend on the order, so a greedy pass recomputes `c` after every pick.
   - Start with fixed per-encoding decode costs from `measurements.md`, as a deterministic plan-time
     order. A measured cost per stage is a second step.
   - Kept: the range-group adjacency, and the rule that a conjunct that may raise runs after all
     candidates before it.
   - "Fixed-width first" becomes a consequence of the cost instead of a class of its own, unless the
     audit shows it is needed.

## Audit first (laptop for attribution, AWS for numbers)

- Count the reorderable filter runs and probe chains in the LDBC, LSQB, FinBench, SNB and
  scenario/types corpora. Only runs with enough morsels count.
- For the largest ones, time every order with forced orders and compare: the planned order, the
  best order, and `AdaptiveConjunctOrder`'s order. Close an item whose best order beats the planned
  one by less than noise on every query.
- Time the same orders in both the interpreted and the generated path, and count the runs whose best
  order differs between them.
- For scans and extends with two or more predicate stages, count those where the rank of item 5
  changes today's order, and time both.
- Search the main specs, fixtures and tests for results that depend on row order beyond the row list
  itself (see the ordering decision below).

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
  - Proposed addition, to be confirmed: row order also reaches some result *values*, so for these
    even the multiset may differ between runs. They are a `LIMIT` or `SKIP` without a total order
    below it (which rows are kept), `COLLECT` (the element order), and `SUM` and `AVG` over floating
    values (the last digits). With several workers this is already so. The delta names them, so that
    the promise is not wider than what the engine can keep.
- **Choices come from exact batch facts and from known facts.** AGENTS.md and the README invariant
  now read: kernels with several flavours, and stages with several variants (an order, a form, or
  the interpreted and generated paths), choose per batch or per morsel from exact batch facts and
  from values measured on earlier batches, morsels or executions of the same stage. Never per row,
  never from an estimate without a decision record. So this change may also choose a filter's
  form by measured time. Its delta must then modify the codegen/kernel-emitter requirement "Plain
  Java generated stage classes", whose sentence "A stage's loop flavour SHALL be chosen once per
  batch from exact batch facts (...), never per row or from an estimate" allows only batch facts.
  Draft 411 relies on the same rule for its interpreted-or-generated choice.

## Order

After draft 411 (selector, warm state, exploration bound) and draft
`416-form-stage-loops-by-their-vector-form` (the word form for runs of several filters). Item 5 needs
neither, and may be split off and done first.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime` ("Result ordering" relaxed: delta in `specs/`)
- `storage/provider-contract` ("Scan predicate pass estimates": the order's rank includes cost)
- `codegen/kernel-emitter` ("Plain Java generated stage classes": flavour choice from known facts)
- `codegen/fused-stages` (variant selector, cache key holds the order)
- `processor/pipeline-runtime` (reorderable runs, profile)
- `optimizer/rules` (`AdaptiveConjunctOrder`'s fate, marking of reorderable runs)

## Impact

`processor`, `codegen`, `optimizer`; allocation-budget tests for the selector (per morsel only),
differential tests of every order against the planned one.