# Tasks

- [x] 1.1 Emit the compare-to-bitmask flavor in compiled stages; per-batch choice from exact facts.
- [ ] 1.2 Emit the nullable `INT64` `+` flavor with per-word overflow re-run on the scalar path. (Deferred, design D4.)
- [ ] 1.3 `DOUBLE` `+`: vector flavor or the build-time kernel, never the generated scalar loop. (Deferred, design D4.)
- [x] 1.4 Rows-per-flavor profile counters per operator; at most two flavors per call site, counted against the stage bytecode budget.
- [x] 1.5 Differential, forced-flavor and allocation-budget tests; spec deltas.
- [x] 2.1 JMH grid on the gate machine; one decision record per flavor in `docs/not-for-humans/kernel-decisions.md`.
- [x] 2.2 AWS end-to-end gate (typed medium and large, temporal medium, LDBC SF1); record numbers and outcome in design.md; remove any flavor that loses.
- [x] 3.1 `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive.
