# Proposal: Form stage loops by their vector form

Status: draft stub from the maintainer's fusion-planning discussion of 2026-12-28. The items come
from reading the code at `73fa78d2`; none is measured yet. Each is an audit first, and an item whose
bound is within noise is closed with its numbers.

Sources:

- [TF] Kennedy, McKinley, "Typed Fusion with Applications to Parallel and Sequential Code
  Generation", Rice University, 1993.
- [SML] Boehm, Reinwald, Hutchison, Sen, Evfimievski, Pansare, "On Optimizing Operator Fusion Plans
  for Large-Scale Machine Learning in SystemML", PVLDB 11(12), 2018.
- [VC] Sompolski, Zukowski, Boncz, "Vectorization vs. Compilation in Query Execution", DaMoN 2011.
- [ROF] Menon, Mowry, Pavlo, "Relaxed Operator Fusion for In-Memory Databases", PVLDB 11(1), 2017.

## What the papers say

- [TF] gives each loop a type and fuses only loops of one type, so a loop that runs in parallel (here:
  vectorizes) is not fused with one that does not. The general problem is NP-hard. A region here has
  a handful of loops in a fixed order, so a greedy pass is enough.
- [VC] shows a fused loop losing where fusion removes a SIMD opportunity, and proposes to split it
  into several loops with a materialized intermediate.
- [ROF] ends a stage at the output of every SIMD predicate.
- [SML] is also a JVM system: operators above HotSpot's 8,000-byte limit ran about two orders of
  magnitude slower. It chooses fusion plans by cost and uses "fuse all" and "fuse without redundancy"
  as its two starting plans.

## Why

### 1. A run ignores the form its loop can take

`Partition` starts a new run at a change of row domain, at a flat node that must follow a refinement,
or at `MAX_NODES_PER_RUN`. It does not look at whether the loop can use the word form.

`StageBytecodeEmitter.wordFilter()` gives a run the word form (every lane of a dense word computed,
the result bits collected in one word, validity applied once) only when the run has exactly one
refinement, at its end, and has no computed output, no scratch value, and no flat or `CASE` node. The
compare-to-bitmask flavour also needs the comparison to be the run's only node.

So these shapes lose the word form that each filter would have alone:

- two adjacent filters over one row domain, such as `a.x > 10` and `a.y < 5`;
- a filter followed by a computed projection over the same domain;
- a comparison that qualifies, next to a node that does not (a string predicate, or a kernel with
  another null rule).

Predicates that a scan or an extend takes are not affected: each of their stages is a region with one
filter. The affected regions are the filters left above scans, extends and joins.

### 2. The bytecode budget drops every dense loop at once

When a method exceeds 8,000 bytes, `StageCompiler` emits the class again with set-bit loops only, for
all runs, and then falls back to the interpreter with `BYTECODE_BUDGET`. One large run thus costs
every other run of the region its dense loop. For aggregate updates the compiler already does better:
it halves the group size until the method fits.

Being below the budget is no guarantee either. One hand-written method of 2,500 bytes with ten loops
ran 2.4 times slower than its split form (`HotMethodSizeArchitectureTest`).

### 3. The compare flavour takes its operator as an argument

`VectorFlavors.compareInt64Word` and `compareInt32Word` get the comparison as an `int` and map it to a
`VectorOperators.Comparison`. The class comment relies on C2 folding that after it inlines the kernel
into the stage, where the operator is a constant. While the stage itself is not yet compiled by C2, it
calls the kernel's standalone version, whose operator is a constant only if a single operator ever
reached it.

**Hypothesis, not measured:** once several operators have run, the standalone version loses the
intrinsic and keeps allocating vectors even after C2 compiled it. The `DOUBLE` arithmetic flavour
showed this pattern: with the operator passed through a shared method it ran at the interpreter's
speed, and with one method per operator it ran at 0.19-0.21 (decisions of 081 and 116).

In every version, Vector API code is slow before C2: 72 B per vector operation and 14 times the scalar
time (`measurements.md`, change 010). No Vector API kernel in the engine checks for this. The compare
flavour, `VectorArithmetic` and the vector ID hash are switched on by machine facts alone, so a short
or cold query pays it.

## What Changes

1. **Loop forms by class.** Classify each node and refinement as `WORD` (what `wordFilter()` accepts)
   or `ROW`. Two candidates, compared by JMH before either is chosen:
   - **Several refinements in one word loop.** Extend the word form to a run of adjacent `WORD`
     filters over one domain: each word computes every comparison, ANDs the results, and keeps the
     per-step row counts. There is no second pass and no scratch value. It evaluates every conjunct on
     every row, so it suits cheap comparisons and high pass fractions.
   - **A split at the class change.** `Partition` starts a new run when a refinement ends a `WORD`
     sequence and a `ROW` node follows, or the reverse. The filter keeps its word loop, and the rest
     runs over the refined selection. This costs a second pass, a second load of shared columns, and a
     scratch vector for a value that crosses the split.
   - The choice between them is static, by shape. If the measurements show that it depends on the pass
     fraction, it becomes a variant of draft 413's selector, never an estimate.
2. **Split before dropping the dense loops.** Over budget, `StageCompiler` partitions again with half
   the nodes per run (64, 32, 16), and only then emits set-bit loops, and only for the runs that are
   still too large. A single `CASE` that is too large on its own cannot be split and keeps today's
   fallback.
3. **One compare method per operator and width** (12 methods), if the measurement in the audit
   confirms the hypothesis.
4. **No Vector API kernel before it is warm.** The scalar loop runs until the kernel no longer
   allocates, seen by a probe around a small number of calls (`getCurrentThreadAllocatedBytes`, which
   `Task` already uses). The flag is per kernel and per process, read once per batch, and checked again
   rarely, because a deoptimization brings the allocation back. The kernel may be warmed in the compile
   service's thread. Draft 411 uses the same signal for whole stages.

Kept in every item: the rows, the deferred first-error order, the stage's per-step row counts, and no
Vector API type in generated classes. The partition is a function of the IR and the emitter version,
so it adds nothing to the cache key, but the emitter version increases.

## Audit first

- **Reach.** Across the LDBC, LSQB, FinBench, SNB and scenario/types corpora, list the regions whose
  run has a filter that would qualify for the word form alone but does not in its run, with the shape
  that prevents it and the region's share of the query's time. Decision 054 closed stage-formation
  candidates without a bound in the suites; the same rule applies here.
- **Bound for item 1.** JMH on two adjacent `INT64` filters, a filter with an `INT64` projection, and
  a numeric filter next to a string filter, at pass fractions 1, 10, 50, 90 and 99 %, with and without
  nulls: today's single run, the multi-filter word loop, the split, and the interpreter.
- **Item 2.** Count the regions that exceed the budget or fall back with `BYTECODE_BUDGET`. If there
  are none, the change is a small robustness fix, justified by a test and not by a benchmark.
- **Items 3 and 4.** JMH `SingleShotTime` in a fresh fork per sample, for the scalar loop, the shared
  method, and one method per operator, each once after a single operator and once after all six
  comparisons have run through it. Record the time and the allocation per call for the first calls
  and in the steady state.
- For loops expected to auto-vectorize, run the steady state with `-XX:-UseSuperWord` as well. No
  difference means that auto-vectorization does not help there.

## Gate

- Item 1: at most 0.95 on the affected regions' queries, and no query above 1.03, eager, at 1 and 8
  workers, against the same tree with a HEAD-vs-HEAD noise cell.
- Item 2: a region that is over budget today at 64 nodes per run and fits at 32 runs generated with
  its dense loops, and equals the scalar evaluators.
- Items 3 and 4: the first execution of a dense `INT64` filter query is no slower than in the
  `SCALAR_FLAVORS` mode beyond noise, and the steady state keeps today's gain.
- `KernelJitStabilityTest` keeps its deoptimization bound.

## Order

Before draft 411, which compares generated stages with the interpreter and should compare the best
form of each. The items are independent and may be split.

## Non-goals

- A cost-based fusion planner as in [SML]. Its two extreme plans are still useful as bounds: every new
  partition is compared with "one run per domain" (today) and "one run per filter".
- Fusing decode into predicates (decision 135.21 and its follow-up 151.5).

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Eligibility, bytecode budget and scalar fallback", "Word-form filters over
  throw-free fallible nodes")
- `codegen/kernel-emitter` ("Compare-to-bitmask flavour", "Vector arithmetic flavour of interpreter
  dense loops", "Vector DOUBLE arithmetic flavour of interpreter dense loops", "Plain Java generated
  stage classes": the warm state is a known fact, not a batch fact)

## Impact

`codegen` (`Partition`, `StageCompiler`, `StageBytecodeEmitter`, `VectorFlavors`), `function` and
`expression` (the warm check of the interpreter's vector kernels), `benchmark` or JMH source sets, and
decision records in `docs/not-for-humans/kernel-decisions.md`.