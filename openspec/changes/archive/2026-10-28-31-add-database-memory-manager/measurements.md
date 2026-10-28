# Measurements

## GovernorAdmissionBenchmark (task 4.3)

Scope: **smoke only**. This is not a benchmark conclusion. The full preset was not run.

- Command: `timeout 600s ./gradlew jmh -Ppreset=smoke -Pinclude=GovernorAdmission --no-daemon`
- Preset `smoke`: 1 fork, 2 warmup iterations of 1 s, 3 measurement iterations of 1 s, `-prof gc`.
- Benchmark shape: a 4 KiB reserve followed by its release, `@Threads(4)`, average time.
- `managedCredit`: per-worker credit under a governor that is an `EXECUTION` child of a
  `MemoryManager` (budget 1 TiB) with a floor of 4 × `WORKER_CREDIT_CHUNK_BYTES`. The release of
  each operation returns bytes through the governor to the floor, so it touches the governor's
  floor atomics on every operation; the budget itself is reached only at chunk refills.
- Machine: 13th Gen Intel Core i5-1335U, 12 logical CPUs, 38 GiB RAM, Linux 7.2.11 (dev container).
- JVM: Temurin 25.0.4.1, OpenJDK 64-Bit Server VM, `--add-modules=jdk.incubator.vector
  --enable-native-access=ALL-UNNAMED`.

| Case | Time (ns/op) | Error (99.9 %) | Allocation (B/op) |
| --- | ---: | ---: | ---: |
| `compareAndSet` | 1207.276 | ± 280.460 | 0.003 |
| `credit` | 827.311 | ± 49.418 | 0.002 |
| `managedCredit` | 823.225 | ± 38.077 | 0.002 |
| `monitor` (pre-change baseline) | 634.810 | ± 1103.180 | 0.001 |

In this smoke run, `managedCredit` cost the same as `credit` within error, and neither case
allocates per operation. The release on every operation contends on shared atomics with four
threads; the scores mostly reflect that contention.

## Integration gates (task 5.1)

Run in the dev container on 2026-10-28, with the same JVM as above.

| Command | Result |
| --- | --- |
| `timeout 600s ./gradlew checkFormat --no-daemon` | pass |
| `timeout 600s ./gradlew check --no-daemon` | pass on the second run (first run: see below) |
| `git diff --check` | pass |
| `timeout 30s openspec validate 31-add-database-memory-manager --strict` | pass |

On the first `check` run, `ReadOnlyApiTest.closingTheDatabaseCancelsARunningExecutionWithinTheJoinTimeout`
failed: it got `LBJ-processor-execution-failed` instead of the cancellation diagnostic. The cause is
a race that predates this change. `Database.close()` cancels the execution, but before the
cancellation is recorded as the first error, a worker may fail with `ClosedByInterruptException`
from the interrupted page read, or the coordinator may fail with `RejectedExecutionException`
from the closed scheduler. A 40-iteration probe of the same close-while-running scenario showed
both modes, and it failed 13 of 40 times on a clean export of the pre-change `HEAD`. This change
does not address it.
