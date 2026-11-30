# Design

## Context

Change 135.22 measured Vector API flavors inside compiled stages:
- on its JMH grid, compare-to-bitmask ran at 0.66 of the interpreter, and nullable `INT64` `+` at
  0.44;
- end to end, vector / eager was 0.957 on typed medium and 0.919 on typed large.

Change 135.25 D6 accepted this change. Since change 151.1, stages are ClassFile bytecode that calls
definition methods, and the 135.16 dense word filter already computes a whole 64-row result word
per loop.

## Decisions

### D1. The compare-to-bitmask flavor

- **Kernel:** `codegen.runtime.VectorFlavors`, a hand-written Vector API kernel.
  - `compareInt64Word` and `compareInt32Word` compare 64 rows of a little-endian column with a
    broadcast constant, using the preferred species.
  - They OR each lane mask's `toLong()` into one result word.
  - The operator is a small integer code, which C2 folds after inlining. A
    `VectorOperators.Comparison` constant would put a Vector API class into the stage's constant
    pool.
- **Where:** in the dense (`ALL`) branch of a word-filter rows run (`StageBytecodeEmitter.denseLoop`).
  - When the word's 64 rows all lie inside the batch, the stage calls the kernel and skips the
    counted loop.
  - A partial word falls through to the counted loop.
  - The word is then ANDed with the validity and selection words exactly as before, so null rows
    and dropped rows are never kept.
- **Eligible runs:**
  - the run is exactly one comparison and its refinement;
  - one side is a plain non-flat column and the other a constant, either order (flipped);
  - both are physical `INT64` (also `TIMESTAMP` values) or `INT32` (also `DATE`);
  - signed comparison, as `ComparisonDefinitions` defines it.
- **Not eligible:** `DOUBLE` and `FLOAT`. IEEE lane comparisons treat NaN differently from change
  135.17's total order.
- **Mapping:** `VectorFlavorShapes` maps kernels to comparison codes, so the emitter stays free of
  operation names (`StageBytecodeEmitterTest.theLoopRenderersMentionNoOperation`).

### D2. Per-batch choice and the two-flavor rule

The flavor is chosen per batch from the exact selection form (`allSelected`), the existing dense /
set-bit choice; whole versus partial words is a fixed tail rule. A call site therefore has at most
two flavors, the vector word and the scalar loop.

The flavor's bytecode counts against the stage's budget. The set-bit-only re-emit of an
over-budget stage has no flavor.

### D3. Forced scalar mode, counters, cache

- `CodegenOptions.Fault.SCALAR_FLAVORS` compiles stages without flavors. It is part of the cache key
  through the fault field (`StageCacheTest`).
- The benchmark's `codegen.vectorFlavors=false` selects it.
- `QueryProfile.Metric.VECTOR_FLAVOR_ROWS` counts the rows the flavor evaluated; the other
  generated rows ran scalar loops.
- `StageBytecodeEmitter.VERSION` is 4, so cached stages of the old shape are not reused.

### D4. Deferred: the arithmetic flavors

The nullable `INT64` `+` flavor (overflow re-run per word) and the `DOUBLE` `+` rule were not built
this night. They change projection outputs, not filter words, and need their own write path and
first-error tests. They are recorded for a follow-up; the gate below measures the compare flavor
alone.

### D5. Gate

`benchmark/harness/remote/gate151-3.sh` uses one pinned jar, eager, in rounds vector, scalar,
scalar, vector, with one worker on one CPU.

| Host | Workload | Forks |
|---|---|---|
| A | LDBC SF1, 30 queries | 2 |
| B | types medium core (stride 4), types large core (stride 4) | 2 |
| C | temporal medium class A (30); then the JMH grid `GeneratedFilterBenchmark` | 2 |

Types medium started at stride 2 and was restarted at stride 4 after 9 minutes (the same subset as
change 151.2's gate), to fit the night.

The JMH grid runs filter {`int64-lt`, `date`} × selection {`ALL`, `BITMASK-50`} × nulls {0, 10 %}
× backend {`scalar`, `generated`, `generated-scalar`}, preset `grid`.

## Gate results

AWS, 2026-11-28, c7i.4xlarge, C1E/C6 disabled, one worker on one CPU.

**JMH grid (task 2.1).** The decision record "Compare-to-bitmask flavor of compiled filter stages
(change 151.3)" in `docs/not-for-humans/kernel-decisions.md` holds the full table.
- Flavor over the forced scalar stage on whole `ALL` words: `INT64` 0.49–0.54 and `DATE` 0.65–0.66.
- `BITMASK` cells are 0.98–1.00, because the flavor does not run there.

**End to end, eager, vector / forced scalar.** Each side is the geometric mean of its two rounds per
query; the drift is scalar round 2 over round 1. Every checksum is equal.

| Workload | Vector / scalar | Best, worst query | Scalar drift (geomean, max) |
|---|---|---|---|
| LDBC SF1 (30) | 0.930 | q03 0.51, q19 1.28 | 0.978, 39 % |
| types medium core (24, stride 4) | 1.015 | ed1-extend 0.89, dn-scan 1.08 | 1.009, 23 % |
| types large core (24, stride 4) | 1.008 | ew-extend 0.94, i32-expr 1.06 | 0.995, 6 % |
| temporal medium A (30) | 0.973 | a12 0.86, a12 control 1.02 | 0.999, 3 % |

**Reading.**
- End to end the flavor is neutral within the noise rule. LDBC's 0.93 sits inside its two-state
  fork drift.
- Temporal's 0.973 is a small gain beyond its 3 % drift but within the 5 % rule.
- Most single comparisons of the typed and temporal workloads are owned by scan or extend predicates
  (changes 126, 135.16), which the build-time kernels evaluate. They never reach a compiled filter
  stage, so the flavor runs on few end-to-end rows.

**Outcome:** kept, by the gate rule. The decision record shows a 1.5–2.0× win on the gate machine,
and no end-to-end cell regresses beyond the noise rule. The arithmetic flavors stay deferred (D4).
