# Proposal: Measure C2 compile latency and the warm signal

Status: draft stub. Codegen block, part 1 of 11 (maintainer's restructuring of 2026-12-28; replaces
draft 421 and the measurement parts of the former drafts 411 and 413-1). Measurement only: no
behaviour changes; its outputs are numbers that parts 2, 6 and 7 bind.

Codegen block, in order: 411-1 C2 latency and warm signal, 411-2 loop forms, 411-3 row order,
411-4 in-scan predicate rank, 411-5 stage identity and memory by key, 411-6 shadow warm-up,
411-7 measured selector, 411-8 extend variants, 411-9 filter and probe order, 411-10 default flip,
411-11 persisted profile.

## Why

Every later part assumes something about when a generated stage is fast:

- After change 420 let custom/boolean b7 fuse its filter region, its `run0` method came to 4,551
  bytecode bytes. On the laptop (SNB SF0.1, eager, one JVM that also ran an interpreted connection)
  C2 took about 10-15 s to compile it in some processes (from 7.9 s to 19.8 s after start in one).
  Until then the stage ran as profiled C1 code at about 165-175 ms per query, against 18-20 ms after
  C2 and 27 ms interpreted. In other processes C2 finished within the first rounds. The hot frames
  in the slow phase were `AbstractMemorySegmentImpl.checkEnclosingLayout` / `isAlignedForElement`,
  which C2 force-inlines and C1 does not.
- Legacy change 104 measured generated code before C2 at about 10 times slower for 350-530 batches
  (Janino stages; not repeated for the ClassFile emitter). C2 of a generated class costs 50-140 ms
  of JIT time (decision of 151.2).
- Vector API code before C2 allocates 72 B per vector operation and runs at 14 times the scalar
  time (`measurements.md`, change 010).
- The bytecode budget (8,000 B, `HugeMethodLimit`, decision of 151.1) was set without a measurement;
  a 4,551-byte method already showed the pathology, so the budget is no safe bound.

The former draft 411 claimed the JVM has no public query for "compiled by C2". JFR event streaming
(`jdk.jfr.consumer.RecordingStream`, event `jdk.Compilation` with `compileLevel` 4 for the stage's
method) is public and may be that query; it has not been tried.

## What Changes (measurements)

1. **C2 time against method shape.** For generated stage methods of 1-8 KB and 1-16 columns, record
   C2 compile time (`-XX:+PrintCompilation`, JFR `jdk.Compilation`) and the time until the stage's
   per-row time settles. Separate the method's own size from compile-queue contention (one JVM,
   one stage; then with the interpreted engine running beside it). Laptop for attribution, AWS
   c7i for the numbers.
2. **Warm signals compared.** For a stage and for a Vector API kernel, compare when each signal says
   "warm" with when the per-row time actually reaches its steady state:
   - JFR `jdk.Compilation` level 4 for the stage method (and its overhead with a recording always on);
   - settled time per row (a decaying average within a tolerance);
   - allocation per call falling to zero (`getCurrentThreadAllocatedBytes`, already read by `Task`)
     for Vector API kernels.
3. **Cold Vector API kernels.** JMH `SingleShotTime` in a fresh fork per sample for the compare
   flavour: the scalar loop, the shared method that takes the operator as an `int`, and one method
   per operator, each after a single operator and after all six comparisons ran through it. Time
   and allocation per call in the first calls and in the steady state. This tests the hypothesis of
   the former 413-1 that the shared method keeps allocating after several operators reached it (the
   `DOUBLE` arithmetic flavour showed the pattern: shared method at interpreter speed, one method
   per operator at 0.19-0.21, decisions of 081 and 116).

## Outputs (recorded in this change's design and bound by later parts)

- A method-size cap for generated stages, below the size where C2 time explodes (part 2 splits to it).
- The warm signal parts 6 and 7 use, with its cost.
- Whether one compare method per operator is needed (part 2, item 3).
- The measured scope of each number (host, JDK, workers, forks, warm or cold).

## Capabilities

None changed (measurement only); parts 2, 6 and 7 carry the spec deltas.

## Impact

JMH or test-only harness code; no engine change.
