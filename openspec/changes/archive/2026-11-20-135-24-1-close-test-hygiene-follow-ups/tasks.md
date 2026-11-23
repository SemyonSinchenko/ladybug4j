# Tasks

## 1. Load-flaky tests

- [x] 1.1 `HashJoinPartitionTest.exceedingTheReferenceSpaceFailsWithTheRowLimitAtBaselineBytes`: find the cause; force the partition placement the test asserts on, or fix the production cause; record it in design.md.
- [x] 1.2 `KernelJitStabilityTest.steadyStateKernelLoopsDoNotDeoptimizeRepeatedly`: attribute the `AndBoolKernel::denseUU` deoptimizations from the JIT log; fix the loop, or isolate the measurement without raising the bound; record it in design.md. (The failure did not reproduce in 154 runs, so it is not attributed; the measurement is isolated with `-Xbatch`, design D2.)

## 2. Coverage

- [x] 2.1 Restore `benchmark/perf-harness` "Typed data without native divergences" with its generator and typed-query tests.
- [x] 2.2 Restore `benchmark/perf-harness` "Per-fork medians in the result" with a runner result test.
- [x] 2.3 Exported-batch half of `storage/native-node-scan` "Batch outlives the pages": export a string batch, evict and refill the cache, read every value from the Arrow buffers.

## 3. Evidence and finish

- [x] 3.1 Repeat every rewritten and new test 50 times under a full parallel `check` load on AWS; record the results in design.md.
- [x] 3.2 Spec deltas; `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive.
