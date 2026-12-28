# Proposal: Make hybrid adaptive execution the default

Status: draft stub from the maintainer's request of 2026-12-28 ("make the Incremental Fusion mix of
interpreted and compiled execution the default, and remove the manual flag"). Scope to be
designed; the gate below is binding before the default changes.

Source: Wagner, Kohn, Boncz, Leis, "Incremental Fusion: Unifying Compiled and Vectorized Query
Execution" (InkFuse), ICDE 2024.

## What InkFuse does, and what Ladybug4j already has

InkFuse rests on three ideas:

1. **One IR feeds both backends.** Code generation targets a finite set of suboperators. Wrapping
   each suboperator between a columnar source and sink and compiling it yields a vectorized
   primitive, so the whole interpreter is generated ahead of time from the same definitions that
   operator-fusing code generation uses.
2. **A hybrid backend (section V-B).** Every query starts on the interpreter while background
   threads compile its pipelines, and compilation is interrupted when the query ends. The backend
   chooses per morsel: each worker keeps an exponentially decaying average of tuple throughput per
   backend, runs 5 % of morsels on the interpreter and 5 % on the compiled code to keep both
   averages fresh, and runs the other 90 % on the backend currently faster. Bookkeeping is two
   timestamps per morsel, thread-local. Interpreted and compiled code share all operator state, so
   either can run any morsel.
3. **Mixing within a pipeline.** The pipeline can be cut into steps joined by tuple buffers (as in
   Relaxed Operator Fusion), each compiled or interpreted.

Ladybug4j already has idea 1 and most of the machinery for idea 2:

- From change 105, one kernel definition feeds a build-time generated interpreter and the fused
  stages. The codegen/kernel-emitter spec has "Build-time generated interpreter kernels" and
  "Stages call the definition methods".
- Idea 3 exists at region granularity. Each expression region and each operator stage (hash,
  aggregate, top-k, node-scan predicates) is generated or interpreted on its own, within one
  pipeline (codegen/fused-stages spec).
- Opt-in `ADAPTIVE` mode starts interpreted and requests a background compile once a region's own
  interpreted time reaches 200 ms, summed over executions of the prepared statement. Workers
  switch at the next morsel boundary into the same worker state. Requirements: "Adaptive compile
  trigger by measured time", "Morsel-boundary switch", "Background compile service".

Missing is the policy:

- Ladybug4j switches once, only from interpreted to generated, after a fixed time budget, and
  never checks that the generated stage is faster.
- InkFuse compiles at once and keeps measuring both paths.

Measured on Ladybug4j, the generated stage is not always faster:

- Eager mode on scan and filter cells ran at 1.15-1.75 of interpreted.
- Types-medium filters ran at up to 1.17-1.18 (10 % DOUBLE, TIMESTAMP, DECIMAL(18)).
- Temporal B ran at 1.23 at 1 worker with a late tier-up.
- Expression shapes ran at 0.34-0.84 (`openspec/history/decisions.md`, 134 and 135 D5;
  `measurements.md`).

On the JVM there is a second reason to measure. A newly defined generated class starts in the
bytecode interpreter and C1, and reaches C2 only after 50-140 ms of JIT time (decision of 151.2).
The build-time interpreter kernels are already hot. A one-way switch therefore moves work onto the
slower path until C2 catches up. A measured choice sees this and uses the generated class only once
it wins.

### Why InkFuse's 5 % shares do not transfer

InkFuse's compiled code is at full speed when it is published. Ladybug4j's is not: legacy change 104
measured generated code before C2 at about 10 times slower for 350-530 batches (decision K4; Janino
stages, not repeated for the ClassFile emitter). Running a share `s` of the morsels on a path that is
`r` times slower costs `1 + s * (r - 1)` when the region is the whole query:

| Share of morsels | Slower path at | Region time |
|---|---|---|
| 5 % | 1.5x (a warm loser) | 1.025 |
| 5 % | 10x (before C2) | 1.45 |
| 0.5 % | 10x (before C2) | 1.045 |

The gate below allows 1.05 per cell. A fixed 5 % share therefore passes only between two warm paths.
A share small enough for a cold path would warm it too slowly: at 5 % of batches, 350-530 cold
batches need 7,000-10,600 batches of input. So warm-up and exploration are separate problems, and
exploration is budgeted in time.

## What Changes

1. **Hybrid policy, replacing `ADAPTIVE`'s one-way switch.**
   - Per region and operator stage, a decaying average of nanoseconds per input row is kept for each
     path. A worker measures with the existing clock pair per batch or per morsel in worker-local
     primitives, never per row, and adds its deltas to the shared averages at a morsel boundary.
     The averages are shared because the JIT state is a fact of the process, and because a worker
     with few morsels would never measure both paths alone.
   - Dense and sparse batches are averaged apart (an exact batch fact: the selection form and
     count). The two paths differ most by selection form, so one average would compare the paths on
     different inputs.
   - Exploration is bounded by time: over an execution, the path currently slower gets at most a
     fixed fraction of the region's measured time (candidate: 2 %), which bounds the loss by the
     same fraction. A worker takes an exploration morsel only when the time already measured pays for
     its predicted cost.
   - A path is compared only once it is warm (item 2). Before that, its times update no average that
     the choice reads.
   - A switch in either direction happens only at a morsel boundary. A single-morsel pipeline stays
     on one path. A minimum relative gain (hysteresis) is required for a switch, so that two equal
     paths do not alternate.
   - The AGENTS.md rule allows this choice: since 2026-12-28 stages choose per batch or per morsel
     from exact batch facts and from known facts measured on earlier batches, morsels or executions.
   - Both worker states (interpreted and generated) live for the execution and release their
     buffers once each. The "Cleanup after a switch" scenario already covers two states.
2. **Warm-up apart from exploration.** A published stage is `WARMING` until it is warm; candidates,
   to be measured:
   - The compile service runs the new stage off the query's workers until its time per row settles,
     and then marks it warm. The input batches must have the real physical types, nullability,
     selection forms and memory-segment kinds. Otherwise C2 compiles for a wrong profile, and the
     first real batch deoptimizes; `KernelJitStabilityTest` is extended to count that.
   - Without background warm-up, or when it does not settle in its budget, the stage warms on query
     morsels under the time bound of item 1.
   - The JVM has no public query for "compiled by C2". Settled time per row is the general signal.
     For a stage that calls a Vector API kernel, allocation is a sharper one: before C2, every vector
     operation allocates (72 B and 14 times the scalar time, `measurements.md`, change 010), and
     afterwards none does. `Task` already reads `getCurrentThreadAllocatedBytes`.
   - Background warm-up uses a core that the query workers may want. The compile pool's one thread
     bounds it, and the 8-worker short-query cells of the gate show its cost.
3. **Earlier compile requests, bounded by plan facts.**
   - InkFuse compiles every pipeline at once. On the JVM a compile costs class definition plus C2
     time on cores the query workers want.
   - Candidate triggers, to be measured:
     - request at the first morsel boundary when the source's morsel count from the plan exceeds a
       threshold;
     - otherwise keep the measured-time trigger with a lower budget;
     - start on the stage cache hit, as today.
   - Pick the trigger by the gate, not by argument. Cancel a request whose executions all ended,
     unless another execution waits for the same key. Compile-pool limits and failure fallbacks stay
     as specified.
4. **Memory in two places.** Today `AdaptiveRegion` accumulates the interpreted time per prepared
   statement. The plan cache is keyed by exact query text, so `x > 10`, `x > 11` and `x > 12` are
   three plans that share one stage key, and each must reach 200 ms alone. A workload that writes its
   literals into the text may never compile.
   - **By stage cache key, per database:** the accumulated interpreted time (the compile demand), the
     compile state and the warm state. The record exists before any compilation and outlives the
     class's eviction from the stage cache, so it lives in a bounded map of its own, not in
     `StageCache`. The demand survives an eviction. The warm state belongs to one class, so an
     eviction resets it, and a class compiled again warms again.
   - **By planned form:** each path's averages, so that the next execution starts on the path that
     last won. They are not shared by key: one key serves different tables, selectivities and
     selection forms, whose winners can differ. A new planned form whose key is already warm starts
     generated, as a cache hit does today, and measures from there.
   - Averages age, so that a changed selectivity or a deoptimized stage is measured again.
5. **Parameter indexes leave the cache key.** `StageIR.render()` writes `p<n>` for a parameter node
   and distinguishes `PARAMETER` from `LITERAL`. So `x > 10`, `x > $a` as parameter 0, and `x > $b` as
   parameter 1 compile three classes with the same code, because generated code reads a parameter
   slot exactly like a literal slot. The parameter index of a slot is read from the region's own IR
   (`GeneratedRegionStage.slotValues`), not from the cached class. Render both as a constant slot, and
   keep the slot's type and nullability in the key. In the IR, a parameter node is still never merged
   with a literal or another parameter. Before the change, check that the operator-stage and
   fused-argument texts hold no other parameter identity. This revises the key form of decision 120.
6. **Default and setting** (maintainer decision of 2026-12-28).
   - Two user-facing modes remain: `adaptive`, with the hybrid policy above, as the default, and
     `interpreted`, which never compiles. The setting stays in `DatabaseOptions`, the Python
     `Database` options and the CLI `--codegen` option, with these two values only.
   - `eager` and `tiered` are removed from the public API, the Python package and the CLI, with no
     alias.
   - Tests and benchmarks keep internal ways to force the generated path and the verification mode
     (generated batches checked against the scalar evaluators), as execution options that the
     public API does not expose.

## Gate (binding before the default changes)

Decision 107/127 in `openspec/history/decisions.md` already says: hybrid (then `ADAPTIVE`) becomes
the default only if its geomean over interpreted is at most 1.02 and no fact cell is above 1.05.
This change keeps that bar and adds two conditions:

- Long queries: geomean at most 1.0 against eager on the expression, types and temporal shapes
  where eager wins.
- Short queries: SF0.1 LDBC/LSQB at 1 and 8 workers within noise of interpreted, so that the cost
  of compile and warm-up threads competing with the workers is visible.

Mechanism tests, under a deterministic clock, before any AWS run:

- One hundred texts that differ only in a literal, each below the budget but together above it,
  request exactly one compilation. Today they request none.
- The same filter written with a literal, with parameter 0 and with parameter 1 has one stage key.
- A stage whose generated path is made slower by a test hook ends on the interpreter, and the time
  spent on the slower path stays within the exploration bound plus one morsel.
- Times measured while a stage is `WARMING` never decide the path.
- Switching both ways within one execution keeps the interpreted rows, errors and buffer releases.

The AWS matrix, which the maintainer runs, covers SF0.1 and SF1, 1 and 8 workers, warm and cold,
with a HEAD-vs-HEAD noise cell and at least four forks. If the gate fails, `interpreted` stays the default,
`adaptive` stays opt-in, and the losing cells are recorded.

## Order

After draft `416-form-stage-loops-by-their-vector-form`. Otherwise this change measures, and may
reject, stages that lose for a reason 416 removes. Draft 413 reuses the selector, and draft 412
persists the records by key.

## Open questions for the maintainer

- The time budget (200 ms) was tuned in one session at SF1. In that session 500 ms was slightly
  better on LDBC (0.836 against 0.855 of the base) and 50 ms worse (0.940). Whether the gate runs SF10
  to settle it.
- Whether `VERIFY` stays reachable by users for bug reports, or only from tests.
- Whether platforms where class definition at run time is unavailable (draft 336, native image)
  fall back to `interpreted` automatically.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Compilation modes", "Adaptive compile trigger by measured time",
  "One stable stage binding per execution", "Morsel-boundary switch", "Background compile service",
  "Parameters are execution constants", "Canonical cache key", "Code generation disclosure")
- `processor/pipeline-runtime` ("Execution profile": per-path averages, warm state, exploration time
  and switch counts)
- `main/client-session`, `python/embedding`, `python/cli` (the setting's removal)

## Impact

`codegen`, `processor`, `main`, `python`; support-matrix entries for the modes; tests that select
a mode move to the internal execution options. The path choice depends on measured time, so tests that
need one path pin it through those options, and the profile shows which path ran and why.