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

The current evidence is too thin to decide. Stage 21 measured one batch (1.26× for
`CONTAINS`, 5.7× for a date filter, partly interpreter overhead); stage 15 measured Vector
API string kernels losing to scalar code by up to 220 %. There is no cold-path number, and
short queries in an embedded database live in the window before C2 compiles generated code.

Change 103 also left its native baseline unmeasured: on the maintainer's laptop the
performance cores were capped near 1.3 GHz of 4.6 GHz under load, so laptop timings are
not facts. This change therefore takes every number on one dedicated AWS instance, in one
scripted session, and records only numbers whose noise was measured in the same session.

## What Changes

- **Spike (local code, no local timings):** a standalone JMH spike in the `spike`
  subproject. It depends on no engine module, so its variants can be written freely and
  nothing in it becomes production code. It runs over Arrow-layout off-heap buffers
  (`MemorySegment`, validity bitmaps, selection forms ALL, INDEXED and BITMASK, batch size
  2048).
  - **Variants:**
    1. **Tuned vectorized interpreter:** one kernel per operator per batch, intermediate
       vectors reused, selections refined in place, no per-batch allocation. The honest
       baseline, not today's interpreter.
    2. **Fused generated loop:** Janino, plain Java, one loop per region, intermediates in
       locals.
    3. As 2, with Vector API blocks for fixed-width comparisons and arithmetic.
    4. As 2, with the bytecode emitted by the JDK ClassFile API (JEP 484) and defined as a
       hidden class, to compare compile cost and class unloading with Janino.
    5. Variants 1 and 2 under `-XX:-UseSuperWord`, to separate C2 auto-vectorization from
       fusion.
    6. **Adaptive chooser:** variants 2 and 3 in one class, choosing vector blocks or the
       scalar loop per batch from the selected fraction, to measure per-batch switching.
  - **Adaptivity sweeps:** two-axis grids across the boundaries where the best variant is
    expected to change (depth × selection form and density, nulls × depth, working set ×
    depth) and batches whose density changes from batch to batch, so that a decision rule on
    facts known when it is taken can be fitted and its loss against the per-cell best
    measured. The compile-or-interpret decision is evaluated by replaying tiering policies
    offline on the cold-path batch timings.
  - **Expression grid:** depth 1–16 over `INT64`, `DOUBLE`, scaled decimal in `INT64` and
    `INT128` (`DECIMAL(18,2)`, `DECIMAL(38,10)`), and timestamp/interval arithmetic;
    conjunctions with 1–6 terms and `CASE` with 2–5 branches; selectivity 0.1 %–100 %;
    null fraction 0 / 10 / 50 %; working set inside L1/L2 and in main memory. Shapes include
    the change 103 class A and B predicates, not only synthetic trees.
  - **Memory-bound shapes:** a predicate per edge on a CSR-like gather (offset array, then
    edge property column) and a hash-probe-then-predicate shape.
  - **Error-order protocol cost:** first error per subexpression recorded without throwing
    in a fused loop, against column-at-a-time evaluation, with errors rare and frequent.
  - **Cold path:** generation and compile time per backend; time and batch count until the
    generated hot method is C2-compiled (JFR `jdk.Compilation`) and the time per batch
    before that; the batch count after which a compiled region repays its compile cost
    against the tuned interpreter; the same for the Vector API variant.
  - **Kernel definition form:** a per-value static method on primitives, called from a
    monomorphic loop, is inlined by C2 in the interpreter and generated variants with no
    measurable loss, for checked arithmetic, decimal scaling and timestamp arithmetic
    (`-XX:+PrintInlining` in a diagnostic run). Change 105 builds on this form.
  - Correctness gates timing: every variant is checked against a row reference before it
    is measured. Locally the spike runs only its tests and the `smoke` preset as a
    compile-and-run check; no local number is recorded.
- **Remote session kit:** committed, reproducible scripts that prepare a fresh Ubuntu
  instance (pinned JDK, packages), build the project, build every dataset, and run the
  session phases in order under `tmux`, each phase resumable and bounded by `timeout`. The
  session records instance facts and a noise calibration at its start, middle and end.
- **One AWS session** (instance and budget in `design.md`), measuring:
  1. **Noise calibration:** a fixed JMH benchmark and one fixed native query, repeated; the
     run-to-run spread decides which later numbers count as facts.
  2. **Cross-machine determinism:** `tiny` and `small` regenerated and compared with their
     pins; the change 103 captures re-taken at `small` and compared with the manifest.
  3. **Native baseline of change 103:** `small` and `medium` with 1 and 4 native threads,
     `large` for classes A and B; class C time against length bound next to its path
     count; the 30 LDBC regression queries at SF0.1.
  4. **The spike's full grid**, AVX-512 included, with the cold-path recordings.
  5. **Ladybug4j through the change 102 runner:** the LDBC SF0.1 regression queries in
     `interpreted`, `eager` and `tiered` mode with 1 and 4 workers, next to native; the
     change 103 workload at `small`, which records the unsupported diagnostic of every query
     Ladybug4j cannot run yet.
  6. **Repeats** of a fixed subset late in the session, to show the numbers reproduce.
- **Decision record** in `design.md`: the crossover map and the adaptivity verdict, the bytecode backend for change
  105, the Vector API policy, the tiering policy for change 107, the kernel definition form,
  each kill criterion evaluated, and the baseline report of change 103 (its D10).
- **Kill criteria**, fixed in `design.md` and accepted by the maintainer before the session.
  The maintainer accepts the outcome before change 105 starts.

## Non-goals

Production code in any engine module; scaling beyond 1 and 4 workers; ARM; the change 148
parity gate (the LDBC numbers here are a snapshot, not the gate); committing raw result
files.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `benchmark/perf-harness`: the remote measurement session and its noise rule.

The execution-model outcome is recorded in `design.md`; its binding consequences arrive as
spec deltas in changes 105 and 107.

## Impact

`spike` (JMH sources and tests only), `benchmark/harness/remote/` (session kit),
`Makefile` (spike smoke target). No support-matrix entry changes status.
