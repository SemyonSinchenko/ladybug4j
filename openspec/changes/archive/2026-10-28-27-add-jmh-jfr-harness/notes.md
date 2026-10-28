# Notes

## 1.1 JMH `jfr` profiler and the settings file (design D5 risk)

JMH 1.37 `JavaFlightRecorderProfiler` (bytecode of `jmh-core-1.37.jar`) passes `configName`
verbatim to `jcmd <fork pid> JFR.start settings=<configName>` at the first measurement
iteration and runs `JFR.stop filename=<dir>/<benchmark id>/profile.jfr` after the last one.

Findings on Temurin 25 (`jcmd <pid> help JFR.start` and probes against a running JVM):

- `settings=/abs/path/ladybug4j.jfc` (a file path) is accepted.
- `settings=default,/abs/path/ladybug4j.jfc` (comma list) is **rejected**:
  `Could not find file 'default,/abs/...'`.
- Several files are given by repeating the `settings` parameter. jcmd joins its arguments
  with spaces and the diagnostic-command parser splits them again, so the single JMH
  argument `settings=default settings=/abs/path/ladybug4j.jfc` starts a recording with the
  JDK `default` settings plus the file's settings.

Choice: `benchmark/perf/ladybug4j.jfc` holds only the `ladybug4j.*` event settings, an
overlay rather than a copy of the JDK's GPL-licensed `default.jfc`. The effective
configuration of every recording is "JDK `default` plus every `ladybug4j.*` event enabled",
as D5 requires. The `-Pjfr=true` profiler option string is exactly:

```
-prof jfr:dir=<run dir>/jfr;configName=default settings=<absolute path of benchmark/perf/ladybug4j.jfc>
```

The build rejects a settings path containing whitespace, because such a path would be split
by jcmd. `profileQuery` merges the same two configurations in process
(`Configuration.getConfiguration("default")` plus `Configuration.create(ladybug4j.jfc)`).

The `jfr configure`/`jcmd` fallback through `-XX:FlightRecorderOptions` from the design was
not needed.

## 1.2 Settings file check

`jfr configure --input default,benchmark/perf/ladybug4j.jfc --output /tmp/merged.jfc`
accepts the file and writes a merged configuration containing all seven `ladybug4j.*`
events with `enabled=true`, `threshold=0 ms`, and `stackTrace=false`.

## Smoke results (exact scope; not benchmark conclusions)

All runs on the agent container: Temurin 25.0.4.1 toolchain, 13th Gen Intel Core i5-1335U,
12 logical CPUs, Linux 7.2.11. Single runs of the `smoke` preset; no repetition, no
statistical claim.

- **1.4** `timeout 900s ./gradlew jmh -Pinclude=VectorIdHashBenchmark --no-daemon`: only
  `:function:jmhRun` ran; `codegen`, `common`, `main`, `storage` were SKIPPED (no JVM started).
  The run directory held `function.json` and `run.json` with every record field (preset,
  include, JFR flag, JMH options, JDK vendor/version, per-module JMH arguments and JVM flags,
  CPU model and count, OS, start time). `hashBatch` reported about 3.9 µs/op (scalar) and
  1.9 µs/op (vector) for `tables=1`, with `gc.alloc.rate.norm` among the secondary metrics.
- **1.6** `timeout 900s ./gradlew jmh -Pinclude=PipelineBenchmark -Pjfr=true --no-daemon`
  (before the events existed): one `profile.jfr` per parameter combination (`threads=1`,
  `threads=4`) under `<run dir>/jfr/`, containing the JDK default events
  (`jdk.GCPhaseParallel`, `jdk.ObjectAllocationSample`, `jdk.ExecutionSample`, ...).
- **4.4** The same command after sections 2–4: both recordings contain `ladybug4j.Query`,
  `PipelineTask`, `TaskWorker`, `Morsel`, and `OperatorMorsel` events (for `threads=1`:
  8749 query events, 43745 operator-morsel events). `PreparePhase` is absent because the
  benchmark prepares in its setup, before JMH starts the recording.
- **5.3** `timeout 300s ./gradlew :benchmark:profileQuery
  -Pdb=fixtures/native-v47/optimizer/benchmark-small-db
  -Pquery='MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID' --no-daemon`: wrote
  `query.jfr`, `summary.json`, and `summary.txt` under `build/perf/<ts>-profile/`; 623 rows,
  all seven prepare phases, one pipeline, GC count 0. The fixture's SHA-256 over all files was
  identical before and after (`c7665236…2ccc3`).

## 6.2 Measurement tasks are not part of check

`./gradlew <task> --dry-run --no-daemon`, counting tasks named `jmh`, `jmhPrepare`, `jmhRun`,
or `profileQuery` and the compiled JMH source sets:

| Root task | tasks in graph | jmh / jmhPrepare / jmhRun / profileQuery | `compileJmhJava` |
|---|---|---|---|
| `check` | 212 | none | 5 (all JMH modules) |
| `build` | 256 | none | 5 |
| `test` | 153 | none | 0 |
| `integrationTest` | 138 | none | 0 |

`check` also runs `:build-logic:test` (`JmhPluginTest`). That TestKit test starts JMH JVMs
for one trivial benchmark in a generated temporary project. It runs no repository benchmark.

## 6.3 Gates

- `./gradlew generateBuildManifest` and `./gradlew :main:writeSupportMatrix`: both files
  unchanged, so no capability claim changed.
- `timeout 600s ./gradlew checkFormat --no-daemon`: passed.
- `timeout 600s ./gradlew check --no-daemon`: passed.
- `git diff --check`: clean.

The container cannot commit (`.git` is read-only), so the committed-tree build check is left
to the maintainer's host.
