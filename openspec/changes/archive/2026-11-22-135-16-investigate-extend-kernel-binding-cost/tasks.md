# Tasks

## 1. Kernel and attribution

- [x] 1.1 Re-implement change 135.2's step 3 (design D3) with its differential tests over interpreted, eager and adaptive modes and its eager allocation budget.
- [x] 1.2 Record the decoded window sizes per call on the change 135.2 cells (temporal `a01`/`a02`, fan-out `d0016`/`d1024-filter-10`, typed `ets-extend`).
- [x] 1.3 Profile the step 3 path against the interpreted owned predicates (async-profiler CPU over the measured window, `-XX:+PrintInlining`, perfasm at the `CompiledStage.run` call site); split the cost into binding, mask conversion, call and evaluation; record in design.md.

## 2. Cuts and depth ladder

- [x] 2.1 Cut each cost the attribution names, each with a local measurement; keep a cut only with a win.
- [x] 2.2 Add the depth ladder: a JMH case (depth 1, 2, 4, 8 by window size 16-2 048, generated against interpreted) and an end-to-end typed cell over an extend.

## 3. Raising predicates in extends

- [x] 3.1 Extends own conjuncts that may raise under change 135.15's placement rule (D2.3), interpreted and generated, with short-circuit over earlier stages' survivors.
- [x] 3.2 Differential tests against the row reference: false or null earlier conjuncts with failing later ones, overflow at kept and dropped rows, `CASE` scores; allocation budgets.

## 4. Gate and finish

- [x] 4.1 AWS gate per the proposal (at least two forks per cell, native in the same session); record in design.md.
- [x] 4.2 Apply the gate rule: keep (cuts, predicate classes) or revert; record the findings, the recommendation and the open change 145.1 non-goal question in change 135.25.
- [x] 4.3 Spec delta for raising predicates in extends, plus generated evaluation if kept; run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive.
