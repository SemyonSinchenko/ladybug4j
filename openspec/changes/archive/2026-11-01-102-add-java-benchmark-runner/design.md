# Design

## Context

See `proposal.md` for motivation; the behavior contract is in the two spec deltas
(`specs/benchmark/perf-harness/spec.md`, `specs/main/arrow-export/spec.md`).

Facts of the tree that shape the approach:
- `benchmark` already holds two hand-parsed command-line tools, `QueryProfiler` and
  `LdbcCompatibility`, which run as Gradle `JavaExec` tasks, write hand-built JSON
  (`ProfileSummary.toJson`) and read JSON with `MiniJson`; no JSON library is pinned.
  Their tests call `parse`/`run` in-process against
  `fixtures/native-v49/optimizer/benchmark-small-db`.
- The only public Arrow export is `ClientSession.exportStream`. A client handle runs and
  exports at most once (`main/client-session` spec), so it cannot carry “prepare once,
  execute many”. `ArrowExport.resultStream(QueryResult, MemoryManager)` already builds a
  stream from any `QueryResult`, but is package-private.
- `QueryProfile` carries per-region `codegenStatus` and `codegenCompileNanos`; the cache
  outcome exists only in the JFR `ladybug4j.RegionCompile` event (`cacheStatus`).
- Generated classes are named `Stage_` plus 16 hex digits (`StageCacheKey.className`).
- `:main:fatJar` bundles `:main`'s runtime classpath; `pythonVendorJar` copies it into the
  wheel. `benchmark` depends on `:main`, `:codegen`, `:processor`, `:common`, which are all
  inside the fat jar already, so the benchmark jar adds only the `benchmark` classes.
- The storage version is read by `storage.FormatInspector.inspect(Path)`.
- `CodegenOptions.Mode` is `INTERPRETED`, `EAGER`, `TIERED`; `VERIFY` exists only as a
  client-session mode name (eager plus scalar verification) and is not a timing mode.

## Goals / Non-Goals

**Goals:**
- One result document per run that change 103's native runner can write too, and that
  the gates of changes 104, 116, 130 and 148 read.
- Engine timings at the Arrow C Data boundary, with the JIT warmed, preparation excluded
  from warm timings, and cold behavior measured separately.
- Correctness checked on every timed execution, so a wrong result never yields a number.

**Non-Goals:**
- Statistical comparison tooling, plots, or regression thresholds; the document is the
  interface.
- Re-executable handles in `ClientSession` (change 109 decides how parameters reach the
  session; this change adds only a Java-side export).
- Any memory-pressure or concurrency workload: one query runs at a time in each fork.

## Decisions

### D1. Java-side export of a `QueryResult`
Add one public static method in `main.client.ArrowExport`:
`exportStream(QueryResult result, Database database, long arrowArrayStreamAddress)`.
It does what `ClientSession.exportStream` does after its handle checks: build the
`ResultStreamReader` from `resultStream(result, database.memory())`, call
`Data.exportArrayStream`, then `result.markLiveExport()` and `export.commit()`, and abandon
the reader on failure. `ClientSession.exportStream` calls it, so there is one export path.
`QueryResult` records whether a batch was taken or the result was exported, and the new
method rejects such a result, or a closed one, with `IllegalStateException` before touching
the address. `QueryResult` and `ArrowExport` are in different packages, so that check is a
public method on `QueryResult`. The client session keeps its own handle-state checks first,
so its client error codes do not change.

Alternatives: re-prepare through `ClientSession` per execution (puts prepare and lowering
into every warm sample); drain through `ResultBatch` accessors (skips the export the thesis
needs to measure and creates `String`s per value). Both rejected by the maintainer in
favor of this option.

### D2. Separate benchmark jar
A `fatJarWithBenchmark` task in `benchmark/build.gradle.kts` builds
`benchmark/build/libs/ladybug4j-<version>-bench.jar` from the `:main:fatJar` output plus
`benchmark`'s main classes and resources, with `Main-Class` set to the runner and the
manifest attributes copied from the fat jar's. Living in `benchmark` keeps `:main` free of
any reference to `benchmark`; `:main:fatJar`, its smoke test, its size check and the Python
wheel are unchanged. Reproducibility uses the same `isPreserveFileTimestamps = false` /
`isReproducibleFileOrder = true` settings as the fat jar. The JMH source set is not
included.

Alternative: put the task into `:main` as the maintainer suggested by name. That needs a
`:main` → `:benchmark` project dependency while `:benchmark` depends on `:main`; the task
graph has no cycle, but configuration becomes order-dependent and the main project would
reference a build-support project. The task keeps the requested name, in `benchmark`.

### D3. Process model: controller plus one fresh worker JVM per (query, mode, fork)
The runner's `main` is the controller. It validates arguments and the query file, inspects
the database header (`FormatInspector`), hashes the database file, collects machine facts,
then starts workers one at a time and waits for each with the fork timeout
(`Process.waitFor(timeout)`, then `destroyForcibly` and a bounded second wait).

A worker is the same class started with an internal `worker` subcommand:
`<java.home>/bin/java <required JVM options> <user --jvm-arg values> -cp <java.class.path>
<runner class> worker --spec <file> --out <file>`. The required options come from
`RequiredJvmOptions` (so `-cp` launches get what the jar manifest gives `-jar` launches),
plus `--add-modules jdk.incubator.vector`. This works the same from the jar and from the
test classpath. The worker writes its outcome as one JSON file; the controller merges the
outcomes. A worker that dies without an outcome file is `failed` with its exit code and
the tail of its captured stderr.

Fresh JVM per (query, mode, fork) makes cold runs real and keeps one query's JIT profile
out of another's. Mode order rotates by query index (D3 scenario in the spec) so no mode
always runs first after an idle machine.

Alternative: one long-lived worker per mode, driven over stdin. It saves JVM starts but
lets earlier queries shape the JIT state of later ones, needs a line protocol, and cannot
measure cold runs; rejected.

### D4. Worker protocol and timing
Inside a worker, in order:
1. Start a JFR `Recording` with only `jdk.Compilation` (threshold 0) and
   `ladybug4j.RegionCompile` enabled; Morsel, pipeline and operator events stay off, so the
   hot path keeps its zero-cost disabled-event contract.
2. Cold: `Database.open` (timed), `Connection.prepare` (timed), first execution and drain
   (timed). Open options: `DatabaseOptions.defaults()` with threads, memory budget and
   `CodegenOptions.withMode(mode)`.
3. Warm-up: repeat execution and drain; after `warmupMin` check the last `window` times;
   stop when `(max − min) / median ≤ spread` or at `warmupMax`.
4. Measure `runs` executions or until `measureMax` elapsed (at least one).
5. Stop and dump the recording; read it with `RecordingFile`, classify events by the
   phase boundaries (recorded as `System.nanoTime` and `Instant` pairs), close everything.

One execution is timed with `System.nanoTime` from `connection.execute(statement)` until
the stream is released; the checksum runs inside that window (D6). Defaults: `--warmup-min
1s`, `--warmup-max 20s`, `--window 5`, `--spread 0.05`, `--runs 10`, `--measure-max 60s`,
`--forks 1`, `--fork-timeout 600s`, `--modes interpreted`, `--threads 0` (engine default),
memory budget the engine default. Statistics are computed by the controller over the pooled
measured times of all forks: the median is the middle value, or the mean of the two middle
values for an even count; p95 is the nearest-rank percentile.

### D5. Drain without per-row objects
The worker allocates one `ArrowArrayStream` per execution from a per-worker
`RootAllocator`, calls `ArrowExport.exportStream`, imports with `Data.importArrayStream`,
and loops `loadNextBatch()`. Per column it switches once per batch on the vector class and
runs a primitive loop over the vector's buffers (`get(i)` on fixed-width vectors, offsets and
`ArrowBuf.getByte` for `large_utf8`), with no boxing and no `String`. A drain allocation test
(spec “Drain allocation”) pins this.

### D6. Checksums
Each value maps to a 64-bit word `v`; `mix` is the SplitMix64 finalizer
(`z ^= z >>> 30; z *= 0xbf58476d1ce4e5b9; z ^= z >>> 27; z *= 0x94d049bb133111eb; z ^= z >>> 31`),
`K = 0x9e3779b97f4a7c15`:
- null: `0x6e756c6c6e756c6c`;
- signed integers, `DATE` (days), `BOOL` (0 or 1): the value sign-extended to 64 bits;
  unsigned integers: zero-extended, `UINT64` as its bit pattern;
- `DOUBLE`: `doubleToRawLongBits`, with every NaN mapped to `0x7ff8000000000000`; `FLOAT`
  widened to `double` first;
- `INT128`: `mix(low ^ mix(high))` of its two's-complement halves;
- `STRING`: 64-bit FNV-1a over the UTF-8 bytes, then `mix(fnv ^ byteLength)`;
- `INTERNAL_ID`: `mix(offset ^ mix(table))`.

Row hash: `r = K; for each column c: r = mix(r ^ v_c) + K`. Ordered checksum over rows:
`s = K; s = mix(s ^ r) + K`. Unordered checksum: `u += r` (wrapping). Both are reported as
16 lowercase hex digits; row count and column types are reported beside them. The
definition uses only logical values, so batch boundaries, slicing and the `large_utf8`
offset width do not matter, and a Python runner over native C API values can reproduce it.
Committed test vectors in `benchmark/src/test/resources/.../checksum-vectors.json` (rows,
types, expected checksums) cover every exportable logical type and nulls.

The checksum runs inside every timed execution, so every sample is verified (README
invariant: a mismatched result invalidates its sample). Its cost is linear in result size
and negligible for the 1–5-row results of the external suites; change 103's runner does the
same work on its side.

Correctness gate: within a fork every execution must match the cold execution's row count
and unordered checksum. The ordered checksum is reported from the cold execution with an
`orderStable` flag, because unordered multi-worker queries legitimately change row order.
Across modes the controller compares row count and unordered checksum.

### D7. Code generation and C2 facts
From the cold execution's `QueryProfile`: regions with status `GENERATED`, regions with a
fallback reason, the sum of `codegenCompileNanos`. From `ladybug4j.RegionCompile` events:
counts of `HIT`, `MISS`, `TIMEOUT` per phase. From `jdk.Compilation` events whose method's
type name matches `Stage_[0-9a-f]{16}` and whose `compileLevel` is 4: count per phase and the
nanoseconds from worker start to the first one.

### D8. Unsupported, parameters, failures
`UnsupportedFeatureException` (or a `ClientException` carrying an unsupported diagnostic)
from prepare or execution yields `unsupported` with `diagnosticId()`; the worker stops after
the cold phase. An entry with a non-empty `parameters` object is reported `unsupported` with
`LBJ-main-client-parameters` by the controller without forking, since there is no binding
path; change 109 replaces this with real binding. Exit codes: 0 when every query is `ok` or
`unsupported`; 1 when any is `failed`, `timeout`, `mismatch` or inconsistent across modes; 2
for invalid arguments.

### D9. Formats
Query file: JSON, schema `ladybug4j.benchmark-queries/1`:
`{"schema": …, "queries": [{"name": "q01", "cypher": "MATCH …"}, {"name": "q02", "path":
"queries/q02.cypher", "parameters": {"id": 42}}]}`, read with `MiniJson`. JSON was chosen
over a directory of `.cypher` files because names, order and parameters need one place;
`path` entries reuse `benchmark/harness/workload/queries/` unchanged.

Result: schema `ladybug4j.benchmark-result/1`, written by a small hand-written writer in the
style of `ProfileSummary` to a temporary file in the output directory and moved atomically.
Top level: `schema`, `engine`, `engineVersion`, `startedAt`, `settings`, `engineOptions`,
`jvm` (`version`, `vendor`, `flags`), `os`, `machine` (`cpuModel`, `logicalCpus`, `cpus`,
`frequenciesKHz`, `governors`), `database` (`path`, `storageVersion`, `sizeBytes`,
`sha256`), `queries`. Per query and mode: `name`, `mode`, `status`, `diagnosticId`,
`message`, `rows`, `columnTypes`, `checksum`, `unorderedChecksum`, `orderStable`,
`consistentAcrossModes`, `cold` (list per fork), `warmup` (list per fork), `warm` (`runs`,
`medianNanos`, `p95Nanos`, `meanNanos`, `minNanos`), `codegen`, `c2`. Absent facts are
`null`, never omitted, so the field set is fixed and testable. Default output:
`build/perf/<yyyyMMdd-HHmmss>-bench/result.json` under the working directory, with worker
logs next to it.

### D10. CPU pinning and machine facts
`--cpus <list>` (Linux list syntax, e.g. `0-3,8`) prefixes each worker command with
`taskset -c <list>`. The controller checks once, before forking, that `taskset` exists and
that a trivial `taskset -c <list> true` succeeds (with a timeout); otherwise exit 2. The JVM
honors the affinity mask for `availableProcessors()`, which the worker reports and the
pinning test asserts. Machine facts: first `model name` of `/proc/cpuinfo`;
`/sys/devices/system/cpu/cpu<N>/cpufreq/scaling_cur_freq` and `scaling_governor` for each CPU
in the list (or all online CPUs); unreadable files give `null`.

### D11. Entry points
- `make bench-run DB=<path> QUERIES=<file> [MODES=…] [CPUS=…] [ARGS="…"]`: builds the benchmark
  jar and runs `java -jar` on it under `timeout` (default 7200 s, overridable); the runner's
  own fork timeouts bound each query.
- `make bench-jar`: builds the benchmark jar only.
No Gradle `JavaExec` task is added for the runner: the jar is the one launch path, the same
the external suites use.

### D12. Sanctioned process starts of the runner
The baseline requirement “No native process or foreign library from check tests” allowed only
the client tests' `ForkedJvm.run` to start a process, which D3 (worker JVMs) and D10 (`taskset`)
cannot meet. The `project/baseline` delta adds exactly two call sites: `ProcessWorkerLauncher.launch`,
which refuses any command whose program, after an optional `taskset -c <list>` prefix, is not
the running JDK's `java`, and `ProcessWorkerLauncher.probePinning`, which runs only `taskset -c
<list> true`. `NativeProcessGateTest` lists both; tests start processes only through them (the
timeout test forks a sleeping test-class JVM, the pinning test a probe JVM under `taskset`).

Alternatives: leave `benchmark` out of the scan (hides later violations); start workers without
compiled Java (the jar is the one launch path). Both rejected by the maintainer in favor of this.

## Risks / Trade-offs

- [JFR recording perturbs timings] → only compilation and region-compile events are on;
  both fire per compilation, not per row, batch or morsel.
- [Checksum cost inflates timings on large results] → reported beside the numbers as part of
  the boundary; change 103 pays the same; results of the target suites are tiny.
- [Unordered multi-worker results change order] → gating uses the unordered checksum; the
  ordered one is informative with `orderStable`.
- [Warm-up never stabilizes on noisy laptops] → bounded by `warmupMax` and reported; pinning
  to performance cores (D10) is the remedy.
- [`taskset` missing on some systems] → explicit exit 2 instead of a silent unpinned run.
- [Database hash of a multi-GB file takes seconds] → done once in the controller, outside
  every timed window.
- [Fork-per-query costs JVM startups] → bounded by queries × modes × forks; a few hundred
  milliseconds each, outside timed windows.

## Open Questions

None.
