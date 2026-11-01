# Tasks

## 1. Smoke measurement on the current eager default

Run before the default changes, so `CODEGEN=eager` and `CODEGEN=interpreted` are both
explicit and the code under test is the archived baseline.

- [x] 1.1 Confirm the SF0.1 database from `make ldbc-dataset` exists and passes `make ldbc-compatibility DB=… THREADS=1`; record CPU model, the chosen performance core (`lscpu --extended`), and JDK in uncommitted scratch notes. Verify: the compatibility run reports all 30 queries matching.
- [x] 1.2 Write an uncommitted scratch script (design D4) that reads `query.jfr` via `jfr print --json`, takes region operator IDs from the statement's code generation report, and prints region time, query time, and share per query. Verify on one query in both modes by hand-checking the operator times against `summary.txt`, and confirm that operator-time attribution has the same shape in both modes (record the outcome for D4).
- [x] 1.3 For each of the 30 queries, run under `taskset -c <core>` with `JDK_HOME` set: `make profile-query` with `CODEGEN=interpreted`, with `CODEGEN=eager`, and with `CODEGEN=eager WARMUPS=0`. Keep each `build/perf/` result directory as uncommitted scratch. Verify: every kept `summary.json` shows one worker per pipeline, and every `WARMUPS=0` recording has `RegionCompile` miss events; discarded runs are listed.
- [x] 1.4 Fill the D4 table in `design.md` (query, rows, interpreted and eager wall time, region share in each mode, first-compile `CODEGEN` phase time), the scope line, the discarded runs, queries below the 10 ms floor, and the maximum region share as the Amdahl ceiling for change 104. Verify: the table has one row per query, and no number appears without the scope line.

## 2. Interpreted default in Java

- [x] 2.1 Change `CodegenOptions.defaults()` to `Mode.INTERPRETED` and update its Javadoc and the `DatabaseOptions.defaults()` Javadoc (“eager code generation”). Verify: `timeout 600s ./gradlew :codegen:compileJava :main:compileJava --no-daemon` succeeds.
- [x] 2.2 Run `:codegen:test`, `:main:test`, and `:benchmark:test` under `timeout`, and for every failure caused by the default make the test name `Mode.EAGER` (or verification) explicitly (design D2), including `PipelineFixture`, `Differential`, `TestStages`, `StatementStagesTest`, `StageCacheTest`, `CodegenExplainTest`, `JfrEventsTest`, `CodegenModesTest`, `GeneratedRegionStateTest`, and `CodegenTemplatesTest` where they rely on compilation. Verify: the three suites pass, and the differential and `CodegenModesTest` generated-side assertions still report generated batches (no assertion removed or weakened).
- [x] 2.3 Add the `Default mode` and `Explicit eager mode` scenarios to `CodegenModesTest`: a database opened with `DatabaseOptions.defaults()` compiles nothing, reports `NOT_COMPILED` for every region and in `explainCodegen`, and returns the explicit-eager rows; explicit eager compiles and runs generated. Verify: `timeout 600s ./gradlew :main:test --tests '*CodegenModesTest' --no-daemon` passes.
- [x] 2.4 Check `QueryProfiler`'s default (`CodegenOptions.defaults().mode()`) and `make help` text: the profiler now defaults to interpreted; the `make help` line keeps listing the three modes. Verify: `:benchmark:test` covers the parse default, or add a `QueryProfilerTest` assertion that the default mode is `INTERPRETED`.

## 3. Coverage freeze pin

- [x] 3.1 Add `CodegenCoveragePinTest` in the `codegen` test source set (design D3): classify every `ScalarImplementation` × `PhysicalTypeId` × {flat, unflat} one-call stage IR under an all-lanes species policy, and compare the non-`UNSUPPORTED` triples with a literal sorted list; the failure message lists added and removed triples and names the freeze until change 105. Verify: the test passes on the current classifier, and temporarily reclassifying one `UNSUPPORTED` triple makes it fail with that triple listed (revert after checking).
- [x] 3.2 Add the Vector API half of the pin: list production `src/main` `.java` files of every subproject that import `jdk.incubator.vector` and compare with the literal list from design Context, reading sources the way `ExhaustiveSwitchArchitectureTest` does. Verify: the test passes, and temporarily removing one entry from the literal list makes it fail naming that file (revert after checking).
- [x] 3.3 Add the `Operation outside the pinned set` scenario test: an eager-mode statement whose region uses an operation classified `UNSUPPORTED` (for example an aggregate-implementation node or a placeholder family reachable in a filter) runs scalar, its report names the node and fallback reason, its profile records the region as scalar, and its rows equal interpreted mode. If an existing test already asserts all four, reference it in the test name list instead of duplicating it. Verify: `:main:test --tests '*CodegenModesTest'` or the referenced test passes.

## 4. Python default

- [x] 4.1 Change `Database.__init__` to send `(codegen or "interpreted").upper()` and its docstring to say `"interpreted"` is the default; change the CLI option table's displayed `--codegen` default to `interpreted`. Help text stays people-facing (no internals). Verify: `make python-test JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` passes.
- [x] 4.2 Add the `Default codegen mode` scenario test in `python/tests/test_database_options.py`: a database opened without `codegen` runs a filter query with no compiled stage (code generation explain shows `NOT_COMPILED`). Update any CLI help snapshot that shows the default. Verify: the new test passes in `make python-test`.

## 5. Support matrix, spec sync check, and gates

- [x] 5.1 Update `CodegenContracts.CODEGEN_BACKEND` and `CODEGEN_OPTIONS` scope text (design D5) and regenerate `support-matrix.json` and `build-manifest.json` with the project's generator task. Verify: the regenerated files differ only in those entries, and the support-matrix check in `check` passes.
- [x] 5.2 Run `openspec validate 100-default-to-interpreted-execution --strict`. Verify: no errors.
- [x] 5.3 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. A failing test that is not touched by this change is rerun alone and compared with the baseline before it is attributed to this change. Verify: both gates pass; report any rerun.
- [x] 5.4 Run `git status --porcelain` and confirm every file of the change is tracked or staged for the maintainer's host-side commit (no commit from the container). Verify: no untracked implementation, test, spec, or manifest file belongs to the change.

## Workflow follow-up

- The maintainer commits from the host; verify that the committed tree alone builds and passes `check`.
- Archive the change with `/openspec-archive-change`, which syncs both spec deltas into the main specs.
