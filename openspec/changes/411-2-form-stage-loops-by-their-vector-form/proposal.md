# Proposal: Form stage loops by their vector form

Status: draft stub, postponed by the maintainer (2026-12-29) until after draft 411-13, which measures the method-size cap this part splits to. Codegen block, part 2 of 11 (replaces the former draft 413-1, items 1-3; its
item 4, Vector API kernels only once warm, moved to part 6). The items come from reading the code
at `73fa78d2`; none is measured yet. Each is an audit first, and an item whose bound is within
noise is closed with its numbers. Needs part 1 (the method-size cap, and whether per-operator
compare methods are needed).

Sources:

- [TF] Kennedy, McKinley, "Typed Fusion with Applications to Parallel and Sequential Code
  Generation", Rice University, 1993.
- [SML] Boehm, Reinwald, Hutchison, Sen, Evfimievski, Pansare, "On Optimizing Operator Fusion Plans
  for Large-Scale Machine Learning in SystemML", PVLDB 11(12), 2018.
- [VC] Sompolski, Zukowski, Boncz, "Vectorization vs. Compilation in Query Execution", DaMoN 2011.
- [ROF] Menon, Mowry, Pavlo, "Relaxed Operator Fusion for In-Memory Databases", PVLDB 11(1), 2017.

## What the papers say

- [TF] gives each loop a type and fuses only loops of one type, so a loop that vectorizes is not
  fused with one that does not. The general problem is NP-hard; a region here has a handful of
  loops in a fixed order, so a greedy pass is enough.
- [VC] shows a fused loop losing where fusion removes a SIMD opportunity, and splits it into several
  loops with a materialized intermediate.
- [ROF] ends a stage at the output of every SIMD predicate.
- [SML] is also a JVM system: operators above HotSpot's 8,000-byte limit ran about two orders of
  magnitude slower. It uses "fuse all" and "fuse without redundancy" as its two starting plans.

## Why

### 1. A run ignores the form its loop can take

`Partition` starts a new run at a change of row domain, at a flat node that must follow a refinement,
or at `MAX_NODES_PER_RUN`. It does not look at whether the loop can use the word form.

`StageBytecodeEmitter.wordFilter()` gives a run the word form (every lane of a dense word computed,
the result bits collected in one word, validity applied once) only when the run has exactly one
refinement, at its end, and no computed output, scratch value, flat or `CASE` node. The
compare-to-bitmask flavour also needs the comparison to be the run's only node. So these shapes lose
the word form each filter would have alone:

- two adjacent filters over one row domain, such as `a.x > 10` and `a.y < 5`;
- a filter followed by a computed projection over the same domain;
- a qualifying comparison next to a node that does not (a string predicate, or a kernel with another
  null rule).

Predicates a scan or an extend takes are not affected (each of their stages is a region with one
filter); the affected regions are the filters left above scans, extends and joins.

### 2. The bytecode budget drops every dense loop at once

Over 8,000 bytes, `StageCompiler` emits the class again with set-bit loops only, for all runs, and
then falls back to the interpreter with `BYTECODE_BUDGET`. One large run costs every other run its
dense loop. Aggregate updates already do better: the compiler halves the group size until the method
fits. Being below the budget is no guarantee either: a 4,551-byte stage method took C2 10-15 s in
some processes (part 1), and a hand-written 2,500-byte method with ten loops ran 2.4 times slower
than its split form (`HotMethodSizeArchitectureTest`).

### 3. The compare flavour takes its operator as an argument

`VectorFlavors.compareInt64Word` and `compareInt32Word` get the comparison as an `int`. C2 folds it
after inlining the kernel into a C2-compiled stage; the standalone version keeps the operator as a
constant only if a single operator ever reached it. Part 1 measures whether this costs.

## What Changes

1. **Loop forms by class.** Classify each node and refinement as `WORD` (what `wordFilter()` accepts)
   or `ROW`. Two candidates, compared by JMH before either is chosen:
   - **Several refinements in one word loop:** each word computes every comparison of a run of
     adjacent `WORD` filters over one domain, ANDs the results and keeps the per-step row counts; no
     second pass, no scratch value; every conjunct runs on every row, so it suits cheap comparisons
     and high pass fractions.
   - **A split at the class change:** `Partition` starts a new run where a `WORD` sequence ends and a
     `ROW` node follows, or the reverse. The filter keeps its word loop; the rest runs over the
     refined selection, at the cost of a second pass, a second load of shared columns and a scratch
     vector for a value that crosses the split.
   - The choice is static, by shape. If the measurements show that it depends on the pass fraction,
     it becomes a variant of part 7's selector, never an estimate.
2. **Split to the cap before dropping dense loops.** Over part 1's cap (not only over 8,000 bytes),
   `StageCompiler` partitions again with half the nodes per run (64, 32, 16), and only then emits
   set-bit loops, and only for the runs still too large. A single `CASE` too large on its own keeps
   today's fallback.
3. **One compare method per operator and width** (12 methods), if part 1 confirms the hypothesis;
   with its decision record in `docs/not-for-humans/kernel-decisions.md`.

Kept in every item: the rows, the deferred first-error order, the stage's per-step row counts, and no
Vector API type in generated classes. The partition is a function of the IR and the emitter version,
so it adds nothing to the cache key, but the emitter version increases.

## Audit first

- **Reach.** Across the LDBC, LSQB, FinBench, SNB and scenario/types corpora, list the regions whose
  run has a filter that would take the word form alone but does not in its run, with the shape that
  prevents it and the region's share of the query's time (decision 054's rule: no stage-formation
  change without a bound in the suites).
- **Bound for item 1.** JMH on two adjacent `INT64` filters, a filter with an `INT64` projection, and a
  numeric filter next to a string filter, at pass fractions 1, 10, 50, 90 and 99 %, with and without
  nulls: today's single run, the multi-filter word loop, the split, and the interpreter. For loops
  expected to auto-vectorize, also run the steady state with `-XX:-UseSuperWord`.
- **Item 2.** Count the regions above part 1's cap or falling back with `BYTECODE_BUDGET`. If none,
  the item is a robustness fix justified by a test, not a benchmark.
  [SML] §5.2 (Fig. 13) gives the shape of the cliff: generated code that inlines its vector work
  grows linearly with the fused operators; above 8 KB it ran two orders of magnitude slower (no
  JIT), and with `-XX:-DontCompileHugeMethods` it still lost 2x once past the 32 KB L1 instruction
  cache, while calling shared primitives kept the code size flat. So the count should also report
  regions that fit the budget but whose stage class exceeds about 32 KB.

## Gate

- Item 1: at most 0.95 on the affected regions' queries and no query above 1.03, eager (internal
  execution option once part 10 lands), at 1 and 8 workers, against the same tree with a
  HEAD-vs-HEAD noise cell.
- Item 2: a region over the cap at 64 nodes per run that fits at 32 runs generated with its dense
  loops and equals the scalar evaluators.
- Item 3: the steady state keeps today's gain, and the first execution of a dense `INT64` filter
  query is no slower than with `SCALAR_FLAVORS` beyond noise.
- `KernelJitStabilityTest` keeps its deoptimization bound.

## Non-goals

- A cost-based fusion planner as in [SML]; its two extreme plans are bounds: every new partition is
  compared with "one run per domain" (today) and "one run per filter".
- Fusing decode into scan predicates (part 8 covers extends).

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Eligibility, bytecode budget and scalar fallback", "Word-form filters over
  throw-free fallible nodes")
- `codegen/kernel-emitter` ("Compare-to-bitmask flavour")

## Impact

`codegen` (`Partition`, `StageCompiler`, `StageBytecodeEmitter`, `VectorFlavors`), JMH source sets,
`docs/not-for-humans/kernel-decisions.md`. Draft 422 (string results of `CASE`/`COALESCE`) comes
after this part: it adds a node class the `WORD`/`ROW` classification must handle.
