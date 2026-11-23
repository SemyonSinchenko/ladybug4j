# Design

A spike. Its prototypes were measured and then removed. One fix found on the way is kept: the
benchmark runner's pattern for generated stage classes never matched JDK 25's hidden-class names
(`Stage_<hex>.0x...` in JFR), so every C2 count of generated stages since change 135.6.2 read 0. The
decisions belong to change 135.25.

## D1. Prototypes measured

- Compile-cost attribution per region: Janino time, C2 time of the generated class (JFR compilation
  events), region shape, per-batch gain against interpreted, break-even batches.
- A ClassFile API backend for the emitter's output (bytecode instead of source; operations call
  their definition methods instead of inlining their text): 272 of 352 unflat descriptors; 128-bit,
  flat, `CASE` and vector-flavor regions fell back to Janino. Results equal Janino's, first error
  included.
- Vector API flavors in compiled stages: compare-to-bitmask on whole 64-row words and nullable
  `INT64`/`DOUBLE` `+` (an overflowing word re-runs on the scalar path).
- Trigger policies over exact runtime facts: `batches` (the current constant), `time` (the region's
  measured interpreted time against a budget, 200 or 50 ms), `cost` (batches times a per-batch cost
  sampled over the first 256 batches).

## D2. Measurement

AWS c7i.4xlarge, 2026-11-22, one worker pinned, C1E/C6 disabled, one runner invocation per
configuration with two forks, one round (session length). Typed `large` ran six of the nine
configurations.

Compile cost (typed `medium`, one region per query, cold): Janino 120-170 ms per region, ClassFile
13-20 ms; C2 time of the generated class 50-140 ms on either backend. Where the per-batch gain is
positive, break-even is 25,000-100,000 batches (`d-expr` 32,600, `ed4-extend` 25,400, `dt-expr`
101,000), as change 104 K4 measured (20,000-48,000); several shapes have a negative gain
(nullable `DOUBLE` `+`, `d-filter-10`, `dec18-expr`).

Steady state, geometric means:

| Cells | Eager / interpreted | ClassFile / eager | Vector / eager | Adaptive (batches, time 200 ms, cost) / interpreted |
|---|---|---|---|---|
| temporal medium (20) | 0.799 | 0.996 | 0.989 | 0.800, 0.800, 0.796 |
| typed medium (25) | 0.965 | 1.013 | 0.957 | 0.982, 0.983, 0.990 |
| typed large (25) | 0.953 | 1.024 | 0.919 | 0.942, 0.939, 0.945 |
| LDBC SF1 (30) | 1.143 | 0.976 | 0.965 | 1.245, 1.088, 1.191 |

On typed `large` the first-execution time against interpreted is 1.102 for the batch constant and
1.034 for measured time. LDBC cells include the two-state fork effect (q03, q13), so their ratios carry about +-10 %.

JMH grid (`CompileCostBenchmark`, 9 shapes x nulls 0/10 x `ALL`/`BITMASK-50`, against the
interpreter): Janino 0.868, ClassFile 0.877, Janino with vector flavors 0.651. Vector flavors win on
compares (0.66 of interpreted) and nullable `INT64` `+` (0.44); the generated scalar `DOUBLE` `+` is
slower than the interpreter (1.55) and the vector flavor brings it back to par (1.02).

## D3. Recommendation (for change 135.25)

- Backend: ClassFile cuts compile time about 9x, but C2's 50-140 ms per stage class then dominates
  and steady state is equal; worth adopting only if compile latency to first generated batch
  matters (short adaptive queries). Not a priority.
- Trigger: replace the 10,000-batch constant by measured interpreted time per region (200 ms):
  equal on temporal and typed, and on LDBC SF1 1.088 of interpreted against 1.245 for the constant.
- Vector API: worth a decision record for compare-to-bitmask and nullable `INT64` `+` in compiled
  stages; the generated scalar `DOUBLE` `+` loses to the interpreter and should use the vector
  flavor or stay interpreted.
- Change 136 can proceed as drafted; its stages pay the same 50-140 ms C2 cost per class, so they
  should be triggered by measured time, not compiled eagerly for short queries.
