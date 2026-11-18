# Design

## Context

Change 135 recordings for the typed `group` shape (per-shape async-profiler and `perf stat`,
per-query JIT recordings and compilation logs, native `PROFILE` and `perf record`); the analysis in
change 135.1's design D1 and `.agents-memory/135/analysis/extend-group.md` (scratch).

## Decisions

### D1. Steps and gate

G1, G2 and G3 as separate steps. Each is measured on AWS against HEAD in the same session: typed
`small`, `medium` and `large` `group` at 1 and 7 workers with a long warm-up, LDBC SF0.1 and SF1
for regressions; results unchanged; per-row instructions where the host exposes the counter. A
step is kept when it lowers the `group` median beyond the noise rule; otherwise it is reverted and
recorded. Kernel variants chosen per batch need a `kernel-decisions.md` record (AGENTS.md).

### D2. Target

Set by the maintainer; the analysis suggests typed `group` at most 1.7x native.
