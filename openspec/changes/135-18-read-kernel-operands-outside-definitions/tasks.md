# Tasks

## 1. Inventory

- [ ] 1.1 List every per-value definition that reads a vector, view, lease or segment, with its callers (interpreted loop, emitter, row reference).

## 2. Rewrite

- [ ] 2.1 Definitions take primitive operands; loops and the emitter hoist operand reads into validated local segments.
- [ ] 2.2 Architecture test against vector and segment accessors in definitions; hot-loop JIT guard extended to the rewritten loops.
- [ ] 2.3 Differential tests unchanged and green over interpreted, eager, adaptive and the row reference; allocation budgets hold.

## 3. Measurement and finish

- [ ] 3.1 JMH smoke (GC profiler) on the kernel loops; perfasm of one fused stage before and after; one AWS typed `medium` core cell against native; record in design.md.
- [ ] 3.2 Spec deltas; `checkFormat`, `check`, `git diff --check`; regenerate kernels, `support-matrix.json` and `build-manifest.json`; archive.
