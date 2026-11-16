# Design

## Decisions

### D1. Same query, both modes, same windows

Every eager-interpreted comparison uses identical windows and two forks per one-worker cell
(change 124.15 H3), with the per-fork JIT facts.

### D2. Default mode decision

The default stays interpreted unless adaptive wins the geomean at 1 and 4 workers on LDBC SF0.1
and SF1 and on typed `small` core by at least 5 % with no query beyond the noise rule; the numbers
and the decision are recorded here.

### D3. Gate (at most 60 minutes)

Accept the fixes when eager / interpreted improves on typed `medium` core and LDBC SF0.1 at 4
workers, and no interpreted query slows.

## Measurement (2026-11-16)

All cells on AWS c7i, the 133 tree, interpreted, eager and adaptive in one runner invocation per
cell (identical windows, D1), rows equal across modes. Geomean of mode / interpreted:

| Cell | Eager medians / minimums / best fork | Adaptive medians / minimums / best fork |
|---|---|---|
| Typed `small` core, 1 worker, 2 forks (92 queries) | 0.927 / 0.924 / 0.930 | 1.023 / 0.926 / 0.942 |
| LDBC SF0.1, 1 worker, 2 forks | 1.038 / 1.066 / 1.102 | 1.013 / 1.016 / 1.070 |
| LDBC SF0.1, 4 workers | 1.049 / 1.001 / 1.049 | 0.993 / 0.999 / 0.993 |

Typed `medium` did not run: the database was not at the expected path on the host. LDBC SF1 was
not run.

Typed `small` splits by shape: eager wins every expression query (0.34-0.84: `dec18-expr` 0.34,
`u64-expr` 0.47, `i32-expr` 0.52) and loses on scan and single-filter shapes (1.15-1.75).

## Attribution (task 1.1)

async-profiler cpu, whole runs (async-profiler 4.6 ignores the `delay` option, so these profiles,
like those of changes 131 and 132, include warm-up), two JVMs per mode:

- **Scan shape** (`count(n.i32)`): the same samples in both modes (1.00, 0.99). Its 1.75 in the
  benchmark is a per-JVM slow mode (change 132.2), not code generation.
- **Single-filter shape** (`n.i64 < constant`, `count(*)`): eager 1.13 in both JVMs. The generated
  region calls the same kernel as the interpreter (`LessThanInt64Kernel.denseUF`), but inside the
  region that kernel's samples are about twice the interpreter's (about 4,900 against 1,450 for the
  same rows); storage and selection work are equal. The same method compiled for a different call
  site; why needs the compiled code (no hsdis on the hosts) and is left open.
- **LDBC q12** looked 1.41 in one profiled JVM per mode, but its plans and per-execution scan
  metrics are identical in both modes; the difference is the per-JVM slow mode again.

## Decision

- **Default mode (D2):** stays interpreted. Adaptive does not win by 5 % at 1 and 4 workers
  (LDBC SF0.1 t1 1.013 on medians, t4 0.993) and is worse beyond the noise rule on several queries.
- **Fixes (task 2.1):** none landed. No loop-shape difference between the generated stage and the
  interpreter was found to fix through the emitter; the one measured loss is a compilation outcome
  of a shared kernel. The drafted delta (generated filters share the interpreter's padded word
  loops) is therefore not synced: the generated filter already calls the interpreter's kernel.
- **Open, for the maintainer:** the shared kernel's slower compilation inside generated regions
  (needs `-XX:+PrintInlining` and assembly per call site), and the per-JVM slow modes (change 132.2)
  that confound every one-fork comparison.
