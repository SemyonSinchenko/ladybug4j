# Tasks

## 1. Completion cell and observation points

- [x] 1.1 Add the per-pipeline completion cell of design D1: a volatile `completedThrough`, initially `-1`, raised by a compare-and-set max loop that reports whether it raised the value. Create one cell per pipeline in `ExecutionContext.start`, and expose the worker's cell through `WorkerContext`. Verify with a processor unit test that concurrent raises from several threads end at the maximum index, and that exactly one raise per new maximum reports success.
- [x] 1.2 Append `EARLY_COMPLETIONS` and `EARLY_COMPLETION_STOPS` to `QueryProfile.Metric`, with Javadoc (design D6). Verify that `ProcessorContractsTest` and the existing profile tests pass.
- [x] 1.3 Give each `StreamingState` its pipeline index at creation. In `getNextTuple`, after `checkCancelled`, return `false` without calling `next()` and count one `EARLY_COMPLETION_STOPS` when the index is at or below `completedThrough` (design D2). Add the same check before each morsel claim in `ScanNodeTable`, `FactorizedTableScan`, `HashAggregateScan`, `OrderByScan`, and `PrimaryKeyScanNodeTable`. Verify that `timeout 600s ./gradlew :processor:test --no-daemon` passes unchanged, since nothing completes yet.

## 2. Limit completes its pipeline

- [x] 2.1 Make `Limit` complete the pipeline at its own index when `before + available >= limit`, and count `EARLY_COMPLETIONS` only when its raise succeeded (design D3). Update its Javadoc, which still says only the stopping worker stops. Verify these `PipelineRuntimeTest` cases with a test source of many morsels and a filter that rejects all rows but one, each with 1 and 4 workers:
  - "Other workers stop early": fewer morsels claimed than the table has;
  - "Limit larger than the input": every early-completion counter is 0;
  - "Counters match the stop": 1 early completion and at most one stop per worker.

  `skipAndLimitTotalsAreExactAcrossWorkers` must still pass.
- [x] 2.2 Add "Operators above the limit drain": a limit whose last batch feeds an operator that emits several output batches per input batch, such as a multiplicity reducer or an extend over a high-degree node. The total must equal the plan without the limit cut. Add "Lower limit leaves the upper one running": two limits where only the lower one is reached. Verify that both pass with 1 and 4 workers.
- [x] 2.3 Add "Single-worker determinism": a limited plan run twice with one worker lists identical rows, which are the prefix of the unlimited plan. Add "Cancellation after completion": a test sink that cancels the execution after the limit completed, before production ended, fails with `LBJ-processor-execution-cancelled`. Verify that both pass.
- [x] 2.4 Extend the skip/limit allocation-budget test, `PipelineRuntimeTest` around the `skip/limit` budget, to measure per-thread bytes per batch before the limit is reached, with the completion check in place ("Steady-state limit allocation"). Verify that it stays within the existing budget and that native allocations are unchanged.

## 3. Distinct cap completes its pipeline

- [x] 3.1 Make the capped `HashAggregate` worker complete the pipeline at the sink's index when it hits the cap. It keeps `AGGREGATE_LIMIT_STOPS` and adds `EARLY_COMPLETIONS` (design D3). Update `HashAggregate`'s and `Distinct`'s Javadoc. Verify "Cap stops every worker" in `DistinctOperatorTest` with 4 workers over many morsels. The existing "Capped result is a valid limit", "Early stop reads less input", "Fewer distinct values than the cap", and "Limit 0 records no cap" tests must still pass.
- [x] 3.2 Extend `PipelineExecutionTest.anEarlyStoppedDistinctReleasesItsInputsResources` to assert one `EARLY_COMPLETIONS` under the sink with 4 workers. Keep its balance assertions, and keep the cancelled-while-one-worker-stopped case of "Early stop releases its resources". Verify that `timeout 600s ./gradlew :main:test --tests '*PipelineExecution*' --no-daemon` passes.

## 4. Existence checks end to end

- [x] 4.1 In `main`, add physical-runtime existence tests on the benchmark fixture database through `PipelineFixture`. Use `MATCH (p:Person) WHERE <predicate> RETURN COUNT(*) > 0` with a predicate that matches and one that matches nothing, each with 1 and 4 workers and repeated several times. Assert:
  - the mapped plan reads `LIMIT 1` below the simple aggregate;
  - the results are `true` and `false`;
  - the aggregate finalizes once ("Existence aggregate finalizes");
  - the empty case counts no early completion and reports no error ("Empty input").

  If the empty case does not return `false`, fix the cause in the aggregate or projection path in this task. Verify that the tests pass.
- [x] 4.2 Add "Balances after early completion": `LIMIT 1` with 4 workers over a multi-group scan, with governor bytes, owners, leases, and page pins back at their baselines and no query-scope leak. Add "Streamed limit ends its stream": `LIMIT 10` read through `ResultStream` with 4 workers delivers 10 rows and then ends normally. Verify that both pass.
- [x] 4.3 Run the generated-stage differential tests that cover filters below a limit (`RegionStage`/codegen differential suites). Verify that the generated and scalar paths return equal results and equal early-completion counts on the limited plans of 2.1. If no existing suite covers a filter below a limit, add one case.

## 5. Support metadata and gates

- [x] 5.1 Update the `ProcessorContracts` scope texts of `Limit`, `Distinct`, `Task`, and `QueryProfile` (proposal Impact and design D6). Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix` and `make build-manifest`, passing `JDK_HOME` in the container. Verify that the support-matrix and registry tests pass and that `contract.sha256` is unchanged.
- [x] 5.2 Run a smoke JMH case (`smoke` preset, GC profiler) of a skip/limit plan over a large scan, so the per-batch cost of the completion read is visible. Keep the numbers in `.agents-memory/` and report them with their exact scope. Verify that allocation per operation is unchanged against the run without the change.
- [x] 5.3 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Run known flaky tests alone before blaming the change.

## Workflow follow-up

- The maintainer commits from the host. Confirm with `git status --porcelain` that nothing of the change is left untracked, and that the committed tree builds on its own.
- Archive the change and sync `processor/pipeline-runtime` and `processor/hash-aggregate`.
