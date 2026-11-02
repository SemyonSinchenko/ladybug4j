# Tasks

Design D3 fixes the order. Step 1 (native scratch sized to need, groups 1–2) is built and measured
first. The database buffer pool (group 4) was to be built only if the gate in group 3 said it was
still needed; the gate dropped it.

## 1. Attribution and scratch leases (step 1)

- [x] 1.1 Confirm the design's reading of the 12.9 % `ArrowBuf.close` self time in q08. Add a focused JMH case in `common/src/jmh` (next to `LeaseLifetimeBenchmark`) that runs `ScratchBuffers.allocate` plus close at 1 MiB and at 16 KiB. Split three ways: allocate and free only, allocate plus zero fill plus free, and zero fill of an already touched buffer. Run it with `make jmh-smoke INCLUDE='<case>' JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` and the GC profiler. Keep the raw output in `.agents-memory/104-3/` only, and record the per-operation times with their exact local scope in design.md under a new "Session report". Verify that the report states which of page faults, zero fill, `free`, or Arrow bookkeeping dominates at 1 MiB. If none of the three explains the self time, stop and report to the maintainer before 1.3.
- [x] 1.2 Make `ScratchBuffers.allocate` return the owner together with the lease it zeroed through (design D2), and update every caller in `common`, `storage`, `processor`, `codegen`, and `main` to use that lease instead of taking a second one. Callers that keep no lease close it at once. Verify that `:common:test`, `:storage:test`, `:processor:test`, `:codegen:test`, and `:main:test` pass unchanged, including the storage leak checks and the governor and scope baselines of the cleanup tests.
- [x] 1.3 Grow the aggregate worker directory (design D1). `WorkerPartitions.openDirectory` opens `min(INITIAL_DIRECTORY_SLOTS, configured slots)` slots. At the existing half-full point in `findOrAppend`, below the configured maximum, allocate a directory of twice the slots, rehash every handle inserted since the last reset from its stored hash, and close the old directory, without counting a reset. At the maximum, keep today's reset. Document `INITIAL_DIRECTORY_SLOTS` next to the code, and update the `ExecutionOptions.aggregateDirectorySlots` Javadoc from "fixed slot count" to "maximum slot count". Verify that `HashTableFindOrAppendTest`, `HashTableTest`, `HashTableMemoryTest`, `AggregateOperatorTest`, `DistinctOperatorTest`, `AggregateMemoryTest`, and `AggregateAllocationTest` pass, including "Forced directory resets", "Many distinct groups", and the worker and partition sweep.
- [x] 1.4 Add tests for the two new "Bounded worker pre-aggregation" scenarios in `processor`. "Few groups keep a small directory": full batches into ten groups give directory bytes of at most the rounded initial size and zero resets. "Growth is not a reset": one worker, more groups than the initial directory holds but fewer than half the maximum, gives as many stored entries as groups and zero resets. Add a third test for the growth boundary: a call that crosses the half-full point several times grows and returns the same handles and results as the same input run with a directory opened at the maximum. Verify that the tests pass and that the first fails when 1.3 is reverted locally.

## 2. Step 1 checks

- [x] 2.1 Run `timeout 900s ./gradlew :common:test :storage:test :processor:test :codegen:test :main:test --no-daemon`. Verify that it is green. Rerun known-flaky tests alone before attributing a failure to this change.

## 3. Measurement and decision gate

- [x] 3.1 Local attribution with the change 104.2 method: `make jmh-smoke INCLUDE='LdbcExecutionBenchmark' JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` with the GC profiler, plus bench-jar JFR profiles of q03 and q08 (20 000 runs, as in `.agents-memory/104-2/profile.sh`), bucketed by the same native-buffer rule as design "Evidence after change 104.2". Record the native buffer share and the top sites per query, with the exact local scope, in design.md "Session report". Verify that `openDirectory` is no longer a top q08 site.
- [x] 3.2 Decision gate: stop and report the 3.1 numbers to the maintainer, with a recommendation on whether the buffer pool (group 4) is still worth building. Verify that the maintainer's decision, with its date, is recorded in design.md as a decision.
  - If the pool is dropped: remove the `common/memory-manager` and `common/vector-memory` deltas, update proposal.md "What Changes" and "Capabilities" to match, and skip group 4.
  - If the pool is kept: continue with group 4 as planned.

## 4. Database buffer pool (dropped at 3.2)

Dropped by the maintainer's decision of 2026-11-02 (design, "Decision: no buffer pool"). The
`common/memory-manager` and `common/vector-memory` deltas and the proposal were updated to match,
and no group 4 task applies.

## 5. Integration and gates

The AWS gate of this change moved to change 104.5 task 6.3 by the maintainer's decision of
2026-11-02 (design, "Decision: AWS gate in change 104.5"); no AWS task applies here.

- [x] 5.2 Final gates: `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no support entry changed status. Verify that all are green and that `git status --porcelain` shows nothing belonging to the change left untracked.

## Workflow follow-up

- Archive the change (`/openspec-archive-change`) after the maintainer accepts the session report, syncing the `processor/hash-aggregate` delta.
- The maintainer commits from the host. The committed tree alone must build and pass its tests.
