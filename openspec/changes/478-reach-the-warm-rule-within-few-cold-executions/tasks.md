# Tasks

- [x] 1. `CodegenOptions.WarmUp` and benchmark option `codegen.warmUp`.
- [x] 2. Work rule in `StageDemand`; share rule in `AdaptiveRegionState.warmUp`.
- [x] 3. Tests: `StageDemandTest` work rule, `AdaptiveRegionStateTest` share rule.
- [x] 4. AWS gate (stacked session B); the default follows the result, losing forms are removed:
  `share` is the default (maintainer, 2026-12-31); `work` and `work-and-share` and the work rule
  (`WARM_WORK`) removed with their tests; `runs` kept as the measurement control.
- [ ] 5. Full gates and archive.
