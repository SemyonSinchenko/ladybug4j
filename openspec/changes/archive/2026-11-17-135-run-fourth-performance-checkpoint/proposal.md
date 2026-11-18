# Proposal

Depends on: 134-analyze-generated-stage-gains and every change of the batch from 125 on;
125-harden-checkpoint-kit (the kit); 124-15-run-third-performance-checkpoint (its fetched
results are the offline context, and its lessons). The generated hash, aggregate and top-k stages
follow this round (maintainer, 2026-11-16).

## Why

The maintainer's question for this round (2026-11-16) is where Ladybug4j stands against native
Ladybug, not which change moved which number. Two parts of the research thesis are open:

- **Same class on small and medium data.** Ladybug4j is meant to be about as fast as native on
  small and medium data: a bounded constant overhead is allowed, a different growth with data size
  is not. It is not yet shown that the Java execution model can reach compiled C++ there.
- **Wins on medium and larger data.** On complex transformations, arithmetic and temporal work,
  generated code is meant to beat native from medium data on.

The round must also leave data that can be analysed offline after the instances stop: where the
wall time goes per query and operator, where C2 fails to compile, inline or vectorize, where
allocation and GC cost, and how native spends the same query. A ratio without that data cannot
say what to fix.

Change 124.15 left cells unmeasured (memory budgets at typed `large`, the micro-benchmarks, the
typed `large` repeat, the per-query recordings of the typed and SF1 runs, idle-state sensitivity on
per-row work), and its instance A drifted 9-18 % against the previous session. Comparing Ladybug4j
with native in the same session removes that drift from every ratio.

## What Changes

- **Profiles `checkpoint4-a`, `checkpoint4-b` and `checkpoint4-c`** on three instances, each
  session within 12 hours (15 at most), with the 125 kit (process-group steps, datasets per
  profile, equal windows). Every timing cell pairs Ladybug4j with native on the same dataset and
  host, interleaved; no earlier Ladybug4j tree is measured (design D2).
- **Thesis tables** by data scale and query class (design D3).
- **Diagnostic recordings** in profiled forks that are never timing cells: flight recordings with
  the JIT events, async-profiler CPU, wall, allocation and lock profiles, compilation logs, JMH
  with the GC profiler and, for the kernels, disassembly-annotated profiles; for native, its
  per-operator profile and a `perf` CPU profile of the same queries (design D4).
- **Absorbed checks (maintainer, 2026-11-16):** the measurement questions of four former drafts
  are answered in this round, and their implementation scope becomes a new change only where the
  round shows a win (design D5):
  - former 146 (scan-predicate gate): interpreted, eager and adaptive per query, cold and warm, at
    1 and 4 workers, on the LDBC regression set and the change 103 class A queries that run; the
    per-operator attribution and the Amdahl ceiling outside expression regions; the change 104
    kill criteria; the default-mode rule of change 107 D9; the continue, re-aim or narrow decision;
  - former 148 (SIMD kernels): every Vector API kernel and SIMD block against a plain scalar loop
    under C2, by JMH at the smoke preset over the observable batch facts, and end to end;
  - former 149 (encoding facts): how many string rows could take the ASCII paths, and the share of
    decode time in the integer, date and timestamp codecs that encoded-domain comparisons could
    skip;
  - former 150 (dictionary predicates): the string-predicate share per workload and the
    dictionary repetition of every filtered string column.
- **Session report** in design.md: where Ladybug4j stands on both thesis parts, the ranked places
  where time goes, and the answers of the absorbed checks.

## Non-goals

- Engine changes; SF3 and SF10 unless the maintainer adds them.
- Attributing performance to individual changes or comparing earlier Ladybug4j trees in the
  session; the comparison with change 124.15 is made offline from fetched results, as context.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`: checkpoint ratios against native from one session; diagnostic
  recordings per checkpoint.

## Impact

- `benchmark/harness/remote` (profiles), the native runner (per-operator profile), benchmark-only
  JMH code for the scalar twins of the Vector API kernels; no engine code.
