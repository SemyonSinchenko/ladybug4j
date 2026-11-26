# Design

## Context

- **What 135.22 measured** (its design D2, re-cited in 135.25 D4):
  - Janino compiles one region in 120–170 ms, and the ClassFile prototype in 13–20 ms.
  - C2 then spends 50–140 ms per generated class on either backend.
  - Steady state is equal: ClassFile against eager is 0.976–1.024.
- **What the prototype covered:** 272 of 352 unflat descriptors. Flat runs, `CASE`, 128-bit
  values and vector flavors fell back to Janino.
- **What the current emitter is:** `StageEmitter` renders one Java source class per region. Every
  operation is its definition body inlined in `KernelEmitter.Form.INLINE`, and
  `StageCompiler.compile` compiles the class with Janino and defines it as a hidden class in
  `codegen.generated` after a constant-pool audit.
- **What has changed since the spike:** changes 144 and 145 added `INTERVAL` as a two-word value
  like `INT128`, and the interval and temporal definitions. Otherwise the emitter is unchanged.
- **Order:** on 2026-11-26 the maintainer moved this change before change 150.0, the measurement
  campaign. This adopts it (task 0.1) and replaces its dependency on change 151, so that the
  campaign measures the backend that stays.

## Goals / Non-Goals

Goals:
- one bytecode emitter covering every shape the source emitter covers today;
- Janino removed from the runtime and the build;
- results, errors, selection and profile counters unchanged;
- compile time per region at least 5× shorter, and steady state within the noise rule.

Non-goals: user-defined functions, a native image, the Leyden AOT cache, new regions or
operations, and vector flavors (change 151.3 adds them to this emitter).

## Decisions

### D1. One emitter, the same class shape

`StageBytecodeEmitter` emits, through `java.lang.classfile`, the class shape `StageEmitter`
renders:
- a final class implementing `CompiledStage`, with one `StageConstants` field;
- a constructor;
- `run(StageFrame)`, which calls `run<i>` in run order and returns `false` at the first failing
  run.

Each run method keeps the source emitter's structure: hoisted column locals, the dense counted
loop and the set-bit loop for rows runs, the word-form filter, null flags, step counts, the dropped
step, the deferred first error, the batch pass of flat runs, and guarded and unguarded `CASE`.
Hidden-class definition, the constant-pool allowlist audit, the cache key, the class name and the
borrowing ABI stay as they are. The emitter version in the key increases, so stale keys cannot
mix.

### D2. Operations are calls of the definition methods

Each operation is an `invokestatic` of its definition method: the method `KernelEmitter`'s
`CALL` form names, and the one the build-time interpreter kernels call. Bodies are source text and
cannot be inlined as bytecode. C2 inlines the static calls (`MaxInlineSize` 35 bytes;
`FreqInlineSize` 325 bytes for hot call sites).
- The resolution is by the owner class, the name, and the parameter and return types derived from
  the node's physical types. A method that does not resolve to exactly one public static method
  fails emission with `EMIT_FAILED` (main-spec requirement "Definition methods resolve exactly").
- Because the call form replaces inlining, `KernelEmitter.Form.INLINE` and its tests are removed.
  The extracted bodies stay: they feed the body fingerprint (a cache-key input) and the
  descriptor-version pin.
- **Risk:** a definition body above `FreqInlineSize` is not inlined. That shows as a steady-state
  regression in the gate, and the gate decides.

### D3. Coverage: every descriptor the source emitter compiles

A coverage test compiles every region of `KernelCoverageTest` with flat and unflat inputs. The
regions must emit, define and return the scalar result. Before Janino is removed, a temporary
differential test runs every region on both backends and compares the outputs, the validity and
the first error.

### D4. A bytecode budget replaces the source budget

The source budget (`maxSourceChars`) becomes a code-size budget per method: 8,000 bytes, the
JVM's `HugeMethodLimit`, above which C2 does not compile a method.
1. A rows run over the budget is emitted again with its set-bit loop only, as the source emitter
   does today without dense loops.
2. Still over the budget, the region falls back with `BYTECODE_BUDGET`, which replaces
   `SOURCE_BUDGET`.

The explain report and the profile print the class size in bytes where they printed the source
size.

### D5. Janino removed

The following are removed:
- the `janino` dependency, its version pin and its licence file;
- the Janino spike tests in `spike`, replaced by a ClassFile-emitted stage over Arrow buffers;
- the Janino oracle in `KernelEmitterTest`. Its remaining CALL-form check compiles with
  `javax.tools` at test time.

The smoke driver's wording changes, and the runtime allowlist and `build-manifest.json` are
regenerated.

### D6. Gate (AWS, one c7i.4xlarge, one session)

Two benchmark jars, both pinned by SHA-256:
- the Janino jar, built from the tree before this change
  (`7ab36e50…`);
- the ClassFile jar, built from this change.

Settings: one worker on one CPU, C1E/C6 disabled, two forks, rounds Janino, ClassFile,
ClassFile, Janino. Cells:
- **Steady state:** eager against interpreted, on temporal medium (classes A and B), types medium
  core, and LDBC SF1.
- **Compile cost:** compile time per region and time to the first generated batch, from the
  `RegionCompile` events and the cold runs.

The change is kept if steady state is within the noise rule on every cell set, and compile time
per region drops by at least 5×. Otherwise the change is reverted and Janino stays.

## Risks / Trade-offs

- **Hand-written bytecode is harder to read than source.** Mitigations:
  - the emitter mirrors the source emitter's methods one to one;
  - `javap`-style dumps of test regions serve the class-shape tests;
  - the class is verified at definition, since hidden classes are always verified.
- **Inlining limits** (D2): measured by the gate.
- **The coverage gap closes inside this change:** flat runs, `CASE` and 128-bit values. If one
  cannot be emitted, that region stays on the build-time kernels with `EMIT_FAILED`, visible in
  `EXPLAIN`, and the gate reports it.

## Gate results

**Setup.** AWS, 2026-11-26, three c7i.4xlarge hosts, one workload each, using
`benchmark/harness/remote/gate151-1.sh`:
- one worker on one CPU, C1E/C6 disabled, eager mode;
- rounds Janino, ClassFile, ClassFile, Janino, with interpreted once as the reference;
- jars pinned by SHA-256: Janino `7ab36e50…`, ClassFile `b66d56d1…`;
- LDBC and temporal ran two forks per round, types medium core one.

Ratios are ClassFile over Janino, from the medians of the warm medians of each backend's two
rounds. Every checksum is equal across backends and modes.

**Compile time per region** (cold `compileNanos` / cache misses):

| Cell set | Janino | ClassFile | Speed-up, median (min) |
|---|---|---|---|
| LDBC SF1 (25 compiled queries) | 66–153 ms | 0.5–4.1 ms | 75× (32×) |
| temporal medium A and B (22) | 42–243 ms | 0.5–4.8 ms | 83× (37×) |
| types medium core (52) | — | — | 76× (29×) |

The first execution's cold time moves by 0.82–1.22 (geometric mean about 0.98). The rest of the
first execution dominates it: open, decode and C2.

**Steady state, eager:**

| Cell set | Geometric mean | Range | Notes |
|---|---|---|---|
| LDBC SF1 (30) | 0.947 | 0.571–2.155 | q05 0.57, q11 0.66, q20 0.73 faster |
| temporal medium A and B (24) | 1.005 | 0.994–1.030 | all within 5 % |
| types medium core (96) | 1.003 | 0.912–1.133 | 52 generated: 1.005; 44 without generated regions: 1.001 |

**Noise.**
- Types medium ran one fork per round. Its drift between the two rounds of the same backend has
  a median of 4 %, a 90th percentile of 12 % and a maximum of 19 %. Its cells beyond 5 %
  (i64-filter-10 1.10, ex-extend 1.10, ed4-extend 1.09, ts-expr 1.05) each have a drift above
  the kit's 5 % spread, and are labelled noisy. The largest stable difference is ets-extend at
  1.038.
- The 44 types queries without a generated region run identical code on both jars, and range
  0.94–1.13. That is the session's floor for single forks.

**q12 (LDBC SF1, 2.16).** Its region is one string `IS NOT NULL` filter. q12 has two fork
states, 6.5–7 ms and 13–17 ms, under both backends and in interpreted mode. Interpreted mode runs
the same code in both jars. A rerun with four forks per backend in two rounds:

| Mode | Janino fork medians (ms) | ClassFile fork medians (ms) |
|---|---|---|
| eager | 11.3, 6.7, 7.0, 15.8 / 6.7, 6.9, 7.0, 13.4 | 16.5, 15.6, 7.2, 15.3 / 15.3, 6.7, 15.6, 16.8 |
| interpreted | 6.8, 13.7, 6.5, 17.7 / 6.6, 6.9, 8.8, 6.6 | 7.2, 7.4, 6.8, 6.6 / 6.5, 6.7, 6.6, 6.5 |

With async-profiler attached, both backends ran slow (Janino 15.3 ms, ClassFile 13.1 ms), with
the same top frames: `ChunkedNodeGroup.intersectMask`, setmemory, visibility. The cell is noisy
by the noise rule, and decides nothing.

Open finding: across the gate and the rerun, eager ClassFile forks landed in the slow state in 10
of 12 forks, and Janino forks in 3 of 12. The slow state lies outside the stage: the stage is
2,199 bytes, and the profile shows no stage frame. Its attribution belongs to the fork-state work
of change 135.6.2, and the measurement campaign (change 150.0) should run q12 with enough forks.

**Decision.** Steady state is within the noise rule on every cell set, and compile time per
region drops 75–83× at the median and at least 29×, against the required 5×. The change is kept,
and Janino is removed.
