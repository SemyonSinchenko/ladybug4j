# Proposal

Depends on: 135-24-spec-and-test-hygiene (its predecessor in the order; it states the test rules this
change applies, set up the serial allocation-test task and the repeat-under-load evidence, and removed the two
perf-harness requirements this change restores). Added by the maintainer on 2026-11-20, from the follow-ups
change 135.24 left open, to run right after it and before change 135.17.

## Why

- **Two tests failed on a clean HEAD `check`** on AWS c7i.4xlarge instance A (change 135.24 design D8.1,
  HEAD run of 16 m 37 s). Change 135.24 did not touch either one:
  - `processor` `HashJoinPartitionTest.exceedingTheReferenceSpaceFailsWithTheRowLimitAtBaselineBytes`:
    "Expected QueryExecutionException to be thrown, but nothing was thrown". The test builds 4,000 rows
    with chunk shift 46 (3,840 rows per partition) and two workers, and expects
    `LBJ-processor-join-row-limit`. A local agent note records the same assertion failing under full `check`
    load since change 135.2.1. Whether the rows reach one partition seems to depend on how the build
    morsels are spread over the workers; nothing forces it.
  - `expression` `KernelJitStabilityTest.steadyStateKernelLoopsDoNotDeoptimizeRepeatedly`: "repeated
    deoptimizations after warm-up", reporting `DEOPT 4 AndBoolKernel::denseUU profile_predicate`
    against a bound of 2. Change 135.15 added the short-circuit `AND`/`OR` path, which feeds
    `denseUU` different selections. Whether that is a recompilation storm or a test artifact (warm-up
    length, profile pollution from other kernels in the same JVM) is open.
  - By `project/baseline` "Forced interleavings in concurrency and allocation tests", each must pass 50
    repetitions under a full parallel `check` load. Today neither does on a clean tree.
- **Two removed perf-harness requirements are testable.** Change 135.24 removed them only because no test
  checked them (design D8, class c):
  - "Typed data without native divergences": the typed experiment generator writes no negative zero, and its
    floating-point group-by queries use only order-independent aggregates.
  - "Per-fork medians in the result": the runner result lists each fork's warm median beside the pooled
    statistics (`forkMedianNanos`, asserted nowhere).
- **One scenario is half covered.** `storage/native-node-scan` "Measured string decode strategy",
  scenario "Batch outlives the pages", promises that every value of a scanned string batch still reads its
  bytes after the pages are evicted, and that "the exported client batch owns its bytes". Change 135.24's
  `StringBatchAfterEvictionTest` covers the first half only.

## What Changes

- **`HashJoinPartitionTest`:** find the cause, then make the test reach the row limit on every run by forcing
  the partition placement it needs (one worker, or a hook or fixed morsel order). If the cause is in
  production code (the limit check, partition sizing, or the baseline-bytes accounting), fix it there.
- **`KernelJitStabilityTest`:** attribute the `AndBoolKernel::denseUU` deoptimizations with the JIT log
  (`-XX:+LogCompilation`, `-XX:+TraceDeoptimization` where available).
  - If it is a real recompilation storm, keep the rare path out of the loop as change 124.11 design D6
    requires.
  - If it is a test artifact, isolate the measured kernel (its own JVM, a warm-up that reaches the C2
    steady state) without raising the bound.
- **Restore "Typed data without native divergences"** with tests: a generator test over scale `small`
  asserts no FLOAT or DOUBLE field is a negative zero, and a typed-query test asserts the floating group-by
  queries use only order-independent aggregates and return the same rows at 1 and 4 workers.
- **Restore "Per-fork medians in the result"** with a runner result test: several forks with different
  warm medians list each fork's median, and the pooled statistics are unchanged.
- **Cover the exported-batch half:** a test that exports a scanned string batch through the client path,
  evicts its pages and refills the cache, then reads every value from the exported Arrow buffers and checks
  that the export holds its own bytes.
- **Evidence:** each rewritten or new test passes 50 repetitions under a full parallel `check` load on an AWS
  instance, as in change 135.24 design D8.1.

## Non-goals

- New flaky-test hunts beyond these two.
- Changing what any requirement promises: the two restored requirements keep their archived text unless a
  test shows a correction is needed, and that correction goes into this change's design.

## Capabilities

### Modified Capabilities
- `benchmark/perf-harness`: the two requirements are added back.
- `storage/native-node-scan`: only if the exported-batch test needs a scenario correction.
- `processor/hash-join` or `processor/pipeline-runtime`, and `expression/scalar-engine`: only if a
  production cause is found and fixed.

## Impact

Tests in `processor`, `expression`, `benchmark`, `storage` or `main`; possibly the hash-join build or
partition code and `AndBoolKernel`. No user-visible behavior changes unless a production defect is found.
