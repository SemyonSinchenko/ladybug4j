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

## What Changes

1. **Hybrid policy, replacing `ADAPTIVE`'s one-way switch.**
   - Per region and operator stage, each worker keeps a decaying average of rows per nanosecond
     for each path, measured with the existing clock pair per batch or per morsel in worker-local
     primitives, never per row.
   - Once a generated stage is bound, a worker runs a small fixed share of morsels on each path
     (InkFuse uses 5 % each) and the rest on the faster one. A switch in either direction happens
     only at a morsel boundary. A single-morsel pipeline stays on one path.
   - The AGENTS.md rule allows this choice: since 2026-12-28 stages choose per batch or per morsel
     from exact batch facts and from known facts measured on earlier batches, morsels or executions.
   - Both worker states (interpreted and generated) live for the execution and release their
     buffers once each. The "Cleanup after a switch" scenario already covers two states.
2. **Earlier compile requests, bounded by plan facts.**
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
3. **Statement memory.** The prepared statement keeps each stage's last averages, so its next
   execution starts on the path that last won instead of starting interpreted. A cache hit today
   always starts generated; it would start on the faster recorded path.
4. **Default and setting** (maintainer decision of 2026-12-28).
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
  of compile threads competing with the workers is visible.

The AWS matrix, which the maintainer runs, covers SF0.1 and SF1, 1 and 8 workers, warm and cold,
with a HEAD-vs-HEAD noise cell and at least four forks. If the gate fails, `interpreted` stays the default,
`adaptive` stays opt-in, and the losing cells are recorded.

## Open questions for the maintainer

- Whether `VERIFY` stays reachable by users for bug reports, or only from tests.
- Whether platforms where class definition at run time is unavailable (draft 336, native image)
  fall back to `interpreted` automatically.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Compilation modes", "Adaptive compile trigger by measured time",
  "One stable stage binding per execution", "Morsel-boundary switch", "Code generation disclosure")
- `processor/pipeline-runtime` ("Execution profile": per-path averages and switch counts)
- `main/client-session`, `python/embedding`, `python/cli` (the setting's removal)

## Impact

`codegen`, `processor`, `main`, `python`; support-matrix entries for the modes; tests that select
a mode move to the internal execution options.
