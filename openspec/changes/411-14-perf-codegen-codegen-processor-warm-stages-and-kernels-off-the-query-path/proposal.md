# Proposal: Warm stages and kernels off the query path

Status: draft stub. Codegen block. Consolidated on 2027-01-01 (maintainer request to merge and
deduplicate the drafts) from three drafts:

- 411-14 (from 411-6, 2026-12-29): a shadow thread that warms and verifies generated stages;
- 411-15 (from 411-6 item 3 and 411-1 item 3, 2026-12-29): Vector API kernels only once warm; its
  end-to-end audit (2027-01-01) is this change's `design.md`;
- 510 (from 411-13, 2027-01-01): a warm signal from the stage's level-four compile.

All three ask the same question: when is JIT-compiled code ready, and who pays for getting it there.
Today the query pays: 411-6 warms a new region class on the worker at interpreted morsel
boundaries, and the interpreter's Vector API flavours run from their first batch.

## Why

- **Vector API kernels cold (411-15).** Before C2, Vector API code allocates 72 B per vector
  operation and runs at about 14 times the scalar time (change 010). JMH
  (`VectorFlavorColdBenchmark`, AWS c7i host C, CPUs 2-3, 2026-12-30): the first vector call about
  14 ms; cold single shot 490-567 us against scalar 166-175 us, 94-118 KB allocated per call against
  29 KB. Steady: a vector kernel per operator 173-176 ns against scalar 506 ns (1 operator) and
  1,270 ns (6 operators). End to end (`design.md`, AWS c7i host C, adaptive, 1 worker, cold forks,
  88 queries of scenario-medium, LSQB SF1 and LDBC SF1): the flavours cost 2.0-2.4 % of a first
  execution at the geomean and about 10 % (80-300 ms) on first executions of single-table numeric
  scans (`node-double` +11 %, `hub-sparse-1e-2-d16` +10 %, `node-int128-div` +8 %); after five runs
  they are even, settled 2-3 % faster.
- **The run-count warm rule is off in both directions (510).** 411-6 declares a stage warm after
  1,500 generated runs (provisional). 411-13 (AWS c7i host C, 1 worker, cold forks, one fused
  aggregate-update stage of 524-7,511 bytecode bytes): the first level-four compile ends within
  about 300-600 generated batches for methods up to 6.2 KB, so the count waits 2.5-5x longer than
  C2 needs; for 6.8-7.5 KB methods C2 takes 2-4 s and arrives after about 1,500-2,400 batches, so
  the count calls the stage warm while it runs C1 code. Since 411-2 splits methods to 5,000 bytes,
  only the first case remains in generated stages.
- **Warming on the query path cannot remove a JIT cost.** Code becomes warm only by running; a
  foreground warm-up spends the same interpreted time on the query (`design.md`). Only a thread off
  the query path removes it.
- **Generated code is never checked in production (411-14).** A shadow run of sampled real batches
  compared with the foreground result is a free differential check; 411-6 did not build it because
  it needs input leases retained across threads, and the foreground warm-up needs none.

## What Changes (candidate, audit first)

1. **Warm signal.** Re-measure the run count against the level-four compile after 411-2's split
   (methods at most 5,000 bytes). If the count stays more than 2x late, take the signal from the
   `jdk.Compilation` level-4 event of the stage's hot methods (`run0`, `reduce0`, ...) through one
   process-wide `jdk.jfr.consumer.RecordingStream` mapping hidden stage classes to their demand
   state; the run count stays the fallback where `jdk.jfr` is absent. Measure the stream's own cost
   with nothing else recording (events per second, CPU, allocation).
2. **Shadow thread on the compile service.** Takes a sampled batch only when idle and drops batches
   when behind; retains the sampled batch's leases before taking it and releases them when done.
   It (a) warms a newly compiled stage until its warm signal, so the foreground switches to a warm
   stage, and (b) compares the stage's output with the foreground result: a mismatch disables the
   stage for its key and is reported in the profile.
3. **Vector kernels warmed off the query path.** The same thread warms each interpreter Vector API
   flavour on synthetic words; the interpreter runs the scalar loop until the flavour is warm in the
   process (read once per batch; checked again rarely, since a deoptimization brings allocation
   back).
4. **One compare method per operator** (from 411-2 item 3, moved to 411-15): replace
   `VectorFlavors.compareInt64Word`/`compareInt32Word`, which take the operator as an `int` (one
   shared kernel reached by six operators: 6,510 ns and 44 KB per call in JMH, the run-time
   `VectorOperators` choice is not intrinsified), by one method per operator and width, where the
   kernel is not inlined into a stage with a constant operator. Gate: a dense `INT64` filter's first
   execution no slower than with `SCALAR_FLAVORS`.

Mechanism tests: a shadow that falls behind holds no lease; a mismatch disables the stage; buffers
are released once on success, failure and cancellation; a deoptimized flavour goes back to scalar.

## Alternatives recorded for the maintainer (from 411-15's open decision)

- Close item 3 on its bound (2 % geomean; the 10 % cases are first executions of single-table
  numeric scans), keeping the flavours from the first batch.
- A process-level pre-warm of the Vector API kernels at database open on a spare core, without a
  shadow thread (related: 406's AOT cache, which trains class loading and profiles but not C2 code).

## Gate

AWS, against the tree before: SF1 LDBC/LSQB, scenario-medium, temporal, types and the compute
workload (442), at 1 and 8 workers, cold forks (at least four) and warm, HEAD-vs-HEAD noise cell.
First-N execution time shorter beyond noise, no cell above 1.05 warm; the 88 first executions of
the 411-15 audit at most 1.00 against `novec`.

## Capabilities

`codegen/fused-stages` ("Warm-up of a published stage"), `expression/scalar-engine` (flavour
choice), `processor/pipeline-runtime` (shadow batches and their leases).

## Impact

`codegen` (compile service, `StageDemand`), `expression` (`VectorFlavors`), `processor`
(`HandOffTap`, lease retention for sampled batches), `main` (profile).
