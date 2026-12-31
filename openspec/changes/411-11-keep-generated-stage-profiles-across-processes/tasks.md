# Tasks

- [x] 1. Work directory: `work_dir` replaces the spill directory in `DatabaseOptions`, `OpenOptions`,
  `ClientSession.open`, the benchmark option `work.directory`, Python `Database(work_dir=...)` and the
  CLI `--work-dir`; spill files under `<work>/spill/`.
- [x] 2. `StageProfile` binary format with validation; `StageProfileStore` (scope, read at open,
  merge, decay, bound, atomic write, pruning of scopes and stale temporary files).
- [x] 3. `StageDemand` priors (nanos and starting path), wins per morsel, save at close and at most
  once a minute on the compile thread.
- [x] 4. Tests: format, store, database round trip, option rename in Java, Python and CLI.
- [x] 5. D5 seed: `StageSeed`, `stage-seed.txt`, `StageSeedGenerator`, `make stage-seed`,
  `StageSeedTest`, option `codegen.stageSeed` (off until the gate).
- [x] 6. AWS gate (stacked session B) and its result in this design.
- [x] 6a. Maintainer decision: stage profiles opt-in (`WorkDirectory.keepStageProfiles`, benchmark
  `work.stageProfiles`); Python, CLI and client session leave them off; test of the opt-in.
- [ ] 7. Regenerate `support-matrix.json` and `build-manifest.json`; full gates and archive.
