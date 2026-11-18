# Tasks

## 1. Decisions

- [x] 1.1 Record the maintainer's answers (instances, hours, extra cells) in design.md.

## 2. Kit

- [x] 2.1 Add `checkpoint4-a`, `checkpoint4-b` and `checkpoint4-c` (design D1 split; native and Ladybug4j interleaved per cell, no earlier trees); `remote.sh` runs them; dry-run all three.
- [x] 2.2 Add the diagnostic phases of design D4: JIT events in the flight recordings, async-profiler cut to the measured window, compilation logs, native per-operator profiles and `perf` profiles, `perf stat`, the diagnostic index.
- [x] 2.3 Run the existing scalar-and-vector kernel benchmarks with `perfasm` (former 148; a `-Pprof` option of the `jmh` task) and add the string facts (former 149, 150).

## 3. Sessions

- [x] 3.1 Put the datasets each profile reads on its instance; start the three profiles; fetch the results into `.agents-memory/135/`; confirm the idle states were restored.
- [x] 3.2 Run the report; write design.md "Session report" with the thesis tables (D3).
- [x] 3.3 Answer the absorbed checks of D5 (former 146, 148, 149, 150) in the report, each with its evidence and whether a follow-up change is warranted.

## 4. Decision and archive

- [x] 4.1 Present the report and record the maintainer's decision.
- [x] 4.2 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
