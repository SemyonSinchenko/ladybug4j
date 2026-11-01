# Proposal

Depends on: 103-add-temporal-workload-and-native-baseline.

## Why

The execution model is not decided, and every later change depends on the decision:
- a vectorized interpreter;
- generated fused loops in plain Java;
- generated loops with explicit Vector API SIMD;
- something else.

The type, function and operator tranches (changes 108–151) write the kernels. If the
kernel form does not suit the backend, each kernel is written twice, or rewritten later.

The current evidence is too thin to decide:
- Stage 21 measured one 2048-row batch: 1.26× for a `CONTAINS` filter and 5.7× for a
  date filter. Part of the 5.7× is interpreter overhead, not anything inherent to code
  generation: the scalar path allocated 192 B per batch and does not reuse intermediate
  selections.
- Stage 15 measured Vector API string kernels losing to scalar code by up to 220 %.

There is no cold-path number. Janino emits bytecode quickly, but that bytecode then
starts in the JVM bytecode interpreter. Vector API code that C2 has not yet compiled
allocates and runs far slower than scalar code. Short queries in an embedded database
live in exactly that window.

## What Changes

A standalone JMH spike in the `spike` subproject. It depends on no engine module, so its
variants can be written freely and nothing in it becomes production code. It runs over
Arrow-layout off-heap buffers (`MemorySegment`, validity bitmaps, selection forms ALL,
INDEXED and BITMASK, batch size 2048).

- **Variants:**
  1. **Tuned vectorized interpreter:** one kernel per operator per batch, intermediate
     vectors reused, selections refined in place, no per-batch allocation. This is the
     honest baseline. It is not today's interpreter.
  2. **Fused generated loop:** Janino, plain Java, one loop per region, intermediates in
     locals.
  3. As 2, with Vector API blocks for fixed-width comparisons and arithmetic.
  4. As 2, with the bytecode emitted by the JDK ClassFile API (JEP 484) and defined as a
     hidden class, to compare compile cost and class-unloading behavior with Janino.
  5. Variants 1 and 2 under `-XX:-UseSuperWord`, to separate C2 auto-vectorization from
     fusion.
  6. Where a query shape matches change 103, native Ladybug's time for the same
     expression over the same data, taken from the change 103 runner.
- **Expression grid** (facts the engine can observe at run time):
  - depth 1–16 over `INT64`, `DOUBLE`, scaled decimal in `INT64` and `INT128`
    (`DECIMAL(18,2)`, `DECIMAL(38,10)`), and timestamp/interval arithmetic;
  - conjunctions with 1–6 terms and `CASE` with 2–5 branches;
  - selectivity 0.1 %–100 %, null fraction 0 / 10 / 50 %;
  - working set inside L1/L2, and in main memory.
  - Shapes come from the change 103 query classes A and B, not only synthetic trees.
- **Memory-bound shapes:**
  - a predicate evaluated per edge on a CSR-like gather (offset array, then edge
    property column);
  - a hash-probe-then-predicate shape;
  - these test whether fusion still helps when latency dominates.
- **Error-order protocol cost:** in a fused loop, record the first error per
  subexpression without throwing. Compare that against column-at-a-time evaluation for
  arithmetic that can fail (overflow, division by zero), with errors rare and with
  errors frequent.
- **Cold path:**
  - source generation and compile time per variant (Janino and ClassFile);
  - time and batch count until the generated class's hot method is C2-compiled
    (JFR `jdk.Compilation`), and the time per batch before that;
  - the number of batches after which a compiled region repays its compile cost,
    against the tuned interpreter;
  - the same for the Vector API variant before and after C2.
- **Kernel definition form:** check that a per-value static method on primitives,
  called from a monomorphic loop, is inlined by C2 in both the interpreter and the
  generated variants with no measurable loss. The check covers checked arithmetic,
  decimal scaling and timestamp arithmetic, and reads the inlining output
  (`-XX:+PrintInlining` in a diagnostic run). Change 105 builds on this form.
- **Protocol:** single-threaded, pinned to one performance core, variants interleaved
  per fork, smoke preset first. The full grid is a bounded local run of at most a few
  hours, stated with its exact scope. Correctness gates timing: every variant is checked
  against a row reference before it is measured.
- **Decision record** in `design.md`:
  - the crossover map (where fused code beats the tuned interpreter, by how much, and
    where it does not);
  - the bytecode backend for change 105 (Janino or ClassFile);
  - the Vector API policy, i.e. where explicit SIMD may appear at all;
  - the tiering policy for change 107 (compile threshold, async compilation, morsel
    switching);
  - the kernel definition form.
- **Kill criteria**, fixed in `design.md` before the run: thresholds below which the
  generated backend's scope shrinks. For example, if fused code beats the tuned
  interpreter by less than 1.3× at depth ≥ 4 with in-cache data, codegen is limited to
  aggregation and scan-predicate kernels and changes 105 and 107 are re-scoped. The
  maintainer accepts the outcome before change 105 starts.

## Non-goals

Production code in any engine module; multi-threaded scaling; AVX-512 or ARM results,
which the maintainer runs on AWS with the same spike.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
None. The outcome is recorded in `design.md`. Binding consequences arrive as spec deltas
in changes 105 and 107.

## Impact

`spike` (JMH sources only), `Makefile` (one smoke target).
