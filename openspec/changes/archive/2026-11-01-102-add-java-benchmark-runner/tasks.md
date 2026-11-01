# Tasks

## 1. Java-side Arrow export of a query result (`main`)

- [x] 1.1 Track in `QueryResult` whether a batch was taken or the result was exported, and add the public guard that rejects a closed, exported or partly read result with `IllegalStateException` (design D1); verify with unit tests in `main` for each rejected state and for an untouched result.
- [x] 1.2 Add `ArrowExport.exportStream(QueryResult, Database, long)` and make `ClientSession.exportStream` call it after its handle checks (design D1); verify that the existing `main/client` export, release and stress tests pass unchanged.
- [x] 1.3 Add tests for the `main/arrow-export` delta: one prepared statement executed and exported three times with identical rows, no live export and no accounted result bytes after release; same schema, values and copied bytes per reason as the client-session export; already-read and exported-twice results fail without touching the address; verify with `timeout 600s ./gradlew :main:test --no-daemon`.

## 2. Benchmark jar and entry points

- [x] 2.1 Add the `fatJarWithBenchmark` task in `benchmark/build.gradle.kts` producing `ladybug4j-<version>-bench.jar` from the `:main:fatJar` output plus `benchmark` main classes, runner `Main-Class`, the fat jar's manifest attributes, reproducible ordering (design D2); verify the jar's `--help` exits zero, two builds are byte-identical, and `:main:fatJar` contains no `benchmark` class and does not trigger the new task (a build-logic or Gradle test asserting all three).
- [x] 2.2 Add `make bench-jar` and `make bench-run DB=… QUERIES=… [MODES=…] [CPUS=…] [ARGS=…]` with `timeout` and their `make help` lines (design D11); verify `make help` lists them and `make bench-jar JDK_HOME=…` builds the jar.

## 3. Query file, arguments and help

- [x] 3.1 Implement argument parsing with the defaults of design D4 and D10, rejecting a missing or absent database, unknown modes (including `verify`), and malformed values with exit 2 before forking; verify with unit tests per rejected case.
- [x] 3.2 Implement the `ladybug4j.benchmark-queries/1` reader on `MiniJson` with inline `cypher` and relative `path` entries and optional `parameters` (design D9); verify with unit tests for the inline/path case, duplicate and empty names, both or neither text forms, and a missing path, each failing with exit 2 naming the entry.
- [x] 3.3 Write the people-facing `--help`: options with defaults, a query-file example, and the result fields; verify with the help-versus-parser test and the help-versus-document test of the spec.

## 4. Drain and checksums

- [x] 4.1 Implement the checksum of design D6 over imported Arrow vectors with per-batch type dispatch and primitive loops; commit `checksum-vectors.json` covering every exportable logical type and nulls; verify with the test-vector, batch-split and row-order tests.
- [x] 4.2 Implement the drain (allocate stream, `ArrowExport.exportStream`, import, read to the end, release) with row counting and both checksums (design D5); verify with a test that all batches are released and no export stays live, and a `ThreadMXBean` test over 50 and 450 batches of `INT64` and `STRING` columns asserting a bounded per-batch allocation independent of row count.

## 5. Worker

- [x] 5.1 Implement the worker protocol of design D4: JFR recording with only `jdk.Compilation` and `ladybug4j.RegionCompile`, cold open/prepare/first execution, stable-spread warm-up bounded by `warmupMax`, measured runs bounded by `measureMax`, outcome file; verify in-process against `benchmark-small-db` that cold parts sum to the total, warm-up stops stable with a large spread bound and unstable at the maximum with a zero bound, and the run count obeys `runs` and `measureMax`.
- [x] 5.2 Implement the correctness gate within a fork (row count and unordered checksum against the cold execution, `orderStable`) (design D6); verify with a test that injects a differing execution and gets `mismatch` with no statistics.
- [x] 5.3 Collect code generation and C2 facts per phase (design D7); verify that `eager` reports a generated region, nonzero compile time and one cold-phase miss, and that `interpreted` reports none of them and no `Stage_` C2 compilation.
- [x] 5.4 Map unsupported-feature failures to `unsupported` with their diagnostic ID and other failures to `failed` (design D8); verify with `LBJ-processor-intersect` and a forced non-unsupported failure.

## 6. Controller

- [x] 6.1 Implement forking one worker per (query, mode, fork) with required JVM options, sequential execution, rotated mode order, fork timeout with forced stop, and captured worker logs (design D3); verify with a test that records the fork order `a/interpreted, a/eager, a/tiered, b/eager, b/tiered, b/interpreted`, never two live workers, and a `timeout` status for a worker that exceeds a short timeout while later forks still run.
- [x] 6.2 Implement controller-side parameter handling (`LBJ-main-client-parameters` without forking), statistics over pooled forks, cross-mode consistency and exit codes (design D4, D6, D8); verify with tests for 2 forks × 10 runs giving 20 pooled runs, an inconsistent-modes case exiting 1, and an unsupported-then-supported file exiting 0.
- [x] 6.3 Implement `--cpus` via `taskset` with the pre-fork probe, and machine facts from `/proc/cpuinfo` and `cpufreq` with `null` when absent (design D10); verify that a pinned fork reports the list's processor count (skipped with a reason where `taskset` is missing), that a failing probe exits 2, and that absent `cpufreq` files give `null`.
- [x] 6.4 Write the `ladybug4j.benchmark-result/1` document atomically with every field of design D9, including the database storage version from `FormatInspector`, size and SHA-256; verify that a one-query run produces the complete field set with storage version 49 and the file's checksum, that the database files are byte-identical before and after, and that a stopped run leaves no partial document.
- [x] 6.5 Sanction the runner's two process-start call sites per the `project/baseline` delta (design D12): `ProcessWorkerLauncher.launch` refuses a command that is not the running JDK's `java` after an optional `taskset -c <list>`, `NativeProcessGateTest` lists both call sites, and tests start processes only through them; verify with a launcher unit test for the refused command and `NativeProcessGateTest`.

## 7. Integration

- [x] 7.1 Run the benchmark jar end to end on `benchmark-small-db` with a three-query file in all three modes and one fork, and record the exact scope of this smoke run in `.agents-memory/`; verify the document validates against the documented field set and every supported query is `ok` and consistent across modes.
- [x] 7.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`; verify all pass and that `check` started no runner fork.

## Workflow follow-up

- Archive the change after the maintainer's review, syncing the spec deltas into `openspec/specs/benchmark/perf-harness/`, `openspec/specs/main/arrow-export/` and `openspec/specs/project/baseline/`.
- Regenerate `support-matrix.json` and `build-manifest.json` at delivery (no status change is expected).
