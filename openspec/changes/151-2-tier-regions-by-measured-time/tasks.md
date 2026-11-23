# Tasks

- [ ] 1.1 Replace the batch-count trigger with accumulated measured interpreted time per region (worker-local, merged at morsel boundaries); remove the batch threshold option.
- [ ] 1.2 Explain report and profile counters show the measured time and the budget.
- [ ] 1.3 Trigger scenarios with an injectable test clock; allocation-budget test of the timed loop.
- [ ] 1.4 Spec deltas (`codegen/query-specific-simd`).
- [ ] 2.1 AWS gate against the batch constant in one session (LDBC SF1 with four or more forks, typed medium and large, temporal medium; budgets 50, 200, 500 ms); record numbers and the chosen default in design.md.
- [ ] 3.1 `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive.
