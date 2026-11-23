# Design

## D1. `HashJoinPartitionTest.exceedingTheReferenceSpaceFailsWithTheRowLimitAtBaselineBytes`

The test built 4,000 rows in two batches of 2,000 with chunk shift 46 (four chunks per partition)
on two workers and expected the row-limit failure. Its comment assumed four chunks hold 3,840 rows
(256 + 512 + 1,024 + 2,048). They hold more: a chunk gets the most rows that fit the allocator's
rounded size of its request (`HashTable.nextChunkCapacity`). Measured with a probe at HEAD:

| Workers | Build batches | Outcome |
|---|---|---|
| 1 | 2 x 2,000 | no failure (4 chunks) |
| 2 | 2 x 2,000, one per worker | row limit, "4000 rows in 6 chunks" |
| 1 | 2 x 2,048 | no failure |
| 1 | 3 x 2,048 | row limit, "6144 rows in 5 chunks" |
| 1 | 4 x 2,048, 5 x 2,048 | row limit, 5 chunks |

Four chunks of one worker hold between 4,096 and 6,143 rows. The test failed only when each worker
built one batch; when one worker took both batches (the other started late, which a loaded machine
makes likely), the 4,000 rows fit in four chunks and nothing was thrown. Production behavior is
right: the reference space limits chunks per merged partition, and the chunk count follows the
worker split. The test now builds 8,000 rows in four batches on one worker, which needs a fifth
chunk whatever the timing, and asserts "8000 rows".

## D2. `KernelJitStabilityTest`

The AWS HEAD run failed with `DEOPT 4 AndBoolKernel::denseUU profile_predicate` against the bound of
2. On the laptop the guard reports no deoptimization after warm-up, idle, with 24 busy threads on
12 CPUs, and with the whole run pinned to one CPU shared with busy loops; every guarded method
gets its C2 version (`denseUU` 3 times) in all of them.

The HEAD failure did not reproduce, so it is not attributed. With the guard as at HEAD
(background compilation), on AWS c7i.4xlarge hosts: 150 of 150 repetitions passed (three rounds of
50, four in parallel) under a full `check` on the same host (D4), and the test passed in all four
full `check` runs on two other hosts, the condition of the original failure. Every
deoptimization after warm-up was below the bound in all of them. The one failure stays one
observation of `profile_predicate` traps in `AndBoolKernel::denseUU` (a loop predicate C2 hoisted
from the profile, then found false); no loop change is justified by it.

The isolation the task allows is kept. The guard's warm-up is a fixed 300 rounds and "after
warm-up" is a time stamp, so with background compilation a compilation that a starved compiler
thread finishes late lands after that time stamp, together with the traps of the version it
replaces. That makes the count depend on machine load, which is the one way the test's inputs
(fixed data, fixed rounds) can vary between runs. The child JVM now runs with `-Xbatch`: a method
that reaches a compilation threshold waits for its compiled code, so compilations and traps happen
at fixed invocation counts. The bound stays 2. The guard also prints one `AT` line per place a
counted deoptimization happened (line, bci, instruction, action), so a future failure names its
trap without a rerun.

## D3. Coverage

- "Typed data without native divergences": `generate.py check`, run by the new `checkTypedData`
  task in `check`, generates scale `tiny`, rejects any negative zero in the floating fields and the
  `DOUBLE` array of both tables, rejects a group-by query that aggregates a floating column with
  anything but `min`, `max` or `count`, and rejects a stale committed query file. Planting a
  negative zero or a `sum(n.d)` group query makes it fail. The removed scenario ran the group query
  at 4 workers twice; that needs a database built by native, which `check` cannot build, so the
  restored scenario checks the cause (the aggregate) instead.
- "Per-fork medians in the result": `BenchmarkRunnerTest.eachForksWarmMedianIsListedBesideThePooledStatistics`.
- "Batch outlives the pages", exported half:
  `StringBatchAfterEvictionTest.exportedStringArraysReadTheirValuesAfterTheirPagesAreEvicted` exports
  the string query through `ClientSession`, keeps the arrays unimported, evicts every page, refills
  the frames with other tables' pages, then imports the arrays and compares every value.

## D4. Evidence

AWS c7i.4xlarge host A, 2026-11-20, `make repeat-test COUNT=50 PARALLEL=4`, three rounds, while a
full `check --rerun-tasks` ran on the same host (920 s): rounds 1 and 2 ran entirely during it,
round 3 started during it.

| Test | Passed |
|---|---|
| `KernelJitStabilityTest` (`-Xbatch`) | 150 of 150 |
| `KernelJitStabilityTest` as at HEAD (background compilation) | 150 of 150 |
| `HashJoinPartitionTest.exceedingTheReferenceSpaceFailsWithTheRowLimitAtBaselineBytes` | 150 of 150 |
| `StringBatchAfterEvictionTest` (both tests) | 150 of 150 |
| `BenchmarkRunnerTest.eachForksWarmMedianIsListedBesideThePooledStatistics` | 150 of 150 |

`checkTypedData` is deterministic (no threads, a fixed seed) and runs once per `check`. Hosts B and C
ran two full `check`s each with the HEAD-shaped guard (D2). Locally, `checkFormat` passes and
`check` fails only on `checkDatasetManifest` (the LSQB `LICENSE.txt`/`NOTICE.txt` pins), as at HEAD.
