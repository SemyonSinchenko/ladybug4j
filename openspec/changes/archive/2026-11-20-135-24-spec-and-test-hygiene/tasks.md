# Tasks

## 1. Specs

- [x] 1.1 C1 and C4 deltas; remove the two `data/contract-facts.tsv` scenarios.
- [x] 1.2 Rewrite the change-narration lines as absolute statements; move measurement logs and the non-`check` performance requirements out; move the perf-harness tunable constants to one committed harness configuration.
- [x] 1.3 Allocation, wall-clock, GC and race wording per the proposal; list every rewritten requirement in design.md.

## 2. Build and tests

- [x] 2.1 A dedicated serial allocation-test task (with its `make` target) after the module tests; bounded timeouts on every Gradle `Test` task.
- [x] 2.2 Allocation helper on growth per extra unit with a fixed round count; migrate the budget tests.
- [x] 2.3 Injected clocks for timeout scenarios; structural stage-cache reference check; hook-driven race tests for the known flaky tests (cancellation, client export, result stream, prepare race, page cache, scheduler close, generated-region cancel, codegen compile threads).
- [x] 2.4 Tests for the four enforcement gaps (stage cache key inputs, forbidden dependency edges, string batch after eviction, client-results governor not in region mode).

## 3. Evidence and finish

- [x] 3.1 Repeat each rewritten flaky test 50 times under a full parallel `check` load (project/baseline "Stable concurrency and allocation tests"); record the `check` time before and after.
- [x] 3.2 Propose the AGENTS.md "Evidence" wording in design.md for the maintainer.
- [x] 3.3 Spec deltas; `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive.
