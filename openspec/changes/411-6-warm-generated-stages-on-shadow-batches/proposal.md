# Proposal: Warm generated stages on shadow batches

Status: draft stub. Codegen block, part 6 of 11 (the former draft 411, items 2 and 3; the former
413-1, item 4; the shadow-execution design of the maintainer discussion of 2026-12-28). Needs parts 1
(the warm signal) and 5 (per-key records). The switch stays one-way (interpreted to generated);
part 7 makes it two-way.

## Why

A new generated class is slow until C2 compiles it: about 10 times slower for 350-530 batches
(legacy 104), C2 of 50-140 ms, and in bad cases 10-15 s during which C1 code ran 8 times slower than
the interpreter (part 1). Vector API kernels before C2 run at 14 times the scalar time and allocate
72 B per operation (change 010). Today adaptive mode switches a region to its generated stage as soon
as the class exists, so it moves work onto the slower path until C2 catches up; the compare flavour,
`VectorArithmetic` and the vector ID hash are switched on by machine facts alone, so a short or cold
query pays their warm-up.

InkFuse (Wagner, Kohn, Boncz, Leis, ICDE 2024, section V-B) explores both paths on 5 % of morsels.
That does not transfer: running a share `s` of morsels on a path `r` times slower costs `1 + s(r - 1)`
of the region's time, 1.45 at 5 % and 10x, and a share small enough for a cold path warms it too
slowly (350-530 batches at 5 % need 7,000-10,600 batches of input). Warm-up needs a count of calls,
not a share of the data.

## What Changes

1. **Shadow execution.** A background shadow thread takes sampled real input batches of a stateless
   region (filters, projections, expression regions, predicate stages), runs them through the
   candidate path, discards the output and records the time:
   - Real batches carry the real physical types, nullability, selection forms and segment kinds, so
     C2 compiles for the right profile (synthetic warm-up batches risk a deoptimization on the first
     real batch; `KernelJitStabilityTest` counts it).
   - Budgeted by an absolute batch count per key (from part 1, about 500) and by idle capacity: the
     shadow runs on one thread of the compile service, takes a batch only when the thread is free,
     and drops batches when behind. It never blocks or slows a worker beyond the core it uses.
   - The shadow retains its input batch's leases before taking it (ownership rule for cross-thread
     work), only for sampled batches, and releases them when done; or copies small inputs (part 8).
   - The shadow compares its output with the foreground's: a free verification of generated code, a
     mismatch disables the stage for the key and is reported.
   - Stateful operator stages (hash, aggregate, top-k) are not shadowed; they warm on the foreground
     under part 7's exploration bound.
2. **Warm state.** A published stage is `WARMING` until part 1's signal says warm; then the region
   switches at the next morsel boundary. Times measured while `WARMING` never decide a path. The warm
   state is recorded per key (part 5); an eviction resets it.
3. **Vector API kernels only once warm.** The interpreter's and stages' vector flavours run their
   scalar loop until the kernel is warm in the process (per kernel, per process, read once per batch,
   checked again rarely because a deoptimization brings the allocation back). The shadow thread warms
   them on real batches too.
4. **Earlier compile requests.** With warm-up off the workers, the 200 ms trigger can drop. Candidate
   triggers, to be measured: the first morsel boundary when the source's morsel count from the plan
   exceeds a threshold; a lower measured-time budget; the stage-cache hit, as today. Cancel a request
   whose executions all ended, unless another execution waits for the same key.

## Estimated cost (to be confirmed by the gate)

From recorded numbers, at about 60 us per interpreted 2,048-row batch: emit and define 0.2-0.8 ms;
warm a stage, about 500 batches at 10x, about 0.3 CPU-s; warm a vector kernel, about 0.4 CPU-s once
per process; C2 50-140 ms on the JIT thread. So about 0.7-1 CPU-s per key, about 1 s after the first
batch. With spare cores the latency cost is about zero; with every core busy one shadow thread takes
about 1/C of capacity while it runs (about +6 % on 16 cores for about a second). One shadow thread
re-runs at most about 1 / (r x W) of the batches (0.6 % at 10x and 16 workers), so the budget is by
count. Queries under about 100 ms gain nothing within themselves and gain on later executions, since
the warm state is per process and per key.

## Gate

- Mechanism tests: times measured while `WARMING` never decide; a shadow that falls behind drops
  batches and holds no lease after its batch; a shadow mismatch disables the stage; cleanup releases
  each buffer once on success, failure and cancellation.
- AWS, the maintainer's runs: SF0.1 and SF1 LDBC/LSQB, temporal, types, at 1 and 8 workers, warm and
  cold, HEAD-vs-HEAD noise cell, at least four forks: no cell above 1.05 against today's adaptive
  mode, and the time until the generated path runs (first-N executions) shorter beyond noise.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Adaptive compile trigger by measured time", "Morsel-boundary switch",
  "Background compile service", "Code generation disclosure": the warm state)
- `codegen/kernel-emitter` ("Plain Java generated stage classes": a stage's flavour or path may be
  chosen from known facts, values measured on earlier batches, morsels or executions of the same
  stage, as AGENTS.md and the README invariant already say; "Compare-to-bitmask flavour", "Vector
  arithmetic flavour of interpreter dense loops", "Vector DOUBLE arithmetic flavour of interpreter
  dense loops": warm before use)
- `processor/pipeline-runtime` ("Execution profile": shadow batches, warm state, drops)

## Impact

`codegen` (compile service, shadow runner), `processor` (sampling at morsel boundaries, leases),
`function`/`expression` (warm check of vector kernels); allocation-budget tests: no per-batch
allocation on workers for the sampling.
