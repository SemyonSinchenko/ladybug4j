# Tasks

## 1. Contract constant and published limits (Java)

- [x] 1.1 Add `Limits.MIN_MEMORY_BUDGET_BYTES = 64L << 20` with Javadoc (maintainer-approved 2026-10-30), regenerate `contract.sha256` with the existing command, and verify the contract-surface architecture and hash tests pass
- [x] 1.2 Add the hand-written `main/client-limits` resource (`min-memory-budget-bytes`, `default-memory-percent-of-physical`), a JUnit `ClientLimitsResourceTest` comparing both with `Limits`, and the fat-jar check asserting the resource is in the jar; verify with `timeout 600s ./gradlew :main:test --tests '*ClientLimitsResource*' :main:fatJar --no-daemon`

## 2. ClientSession open with engine options (Java)

- [x] 2.1 Replace `ClientSession.open(String)` with `open(String, long memoryBudgetBytes, int maxThreads, String codegenMode)` per design D5 (validation before `Database.open`, `0` workers = default, `VERIFY` = eager + verify), with Javadoc on arguments and errors; verify it compiles
- [x] 2.2 Update every Java caller (tests, `FatJarSmoke`) to the new signature and verify `rg 'ClientSession.open\(' --type java` shows only four-argument calls
- [x] 2.3 Add `ClientSessionOpenOptionsTest` covering the client-session delta scenarios (budget in memory status, workers, interpreted compiles nothing, verify flag, default workers, minimum, negative workers, unknown and lower-case mode, no file opened on bad arguments); verify `timeout 600s ./gradlew :main:test --tests '*ClientSession*' --no-daemon` passes

## 3. Memory sizing in the Python package

- [x] 3.1 Add `_memory.py`: binary size parser, container-aware physical memory (sysconf, cgroup v2, cgroup v1 under an injectable root), published limits read from the jar, and the split of design D3; verify `test_memory.py` tables (sizes, split at 448 MiB/512 MiB/4 GiB/64 GiB/100 GiB, fake cgroup roots, jar limits) pass
- [x] 3.2 Extend `_jvm.StartConfiguration` with resolved `max_memory`, add `-Xmx`/`-XX:MaxDirectMemorySize` after the required options, extend `MANAGED_OPTION_PREFIXES` with the memory options and their message, keep the data budget in the start state, and add `max_memory` to `ladybug4j.start`; verify `test_jvm_start.py` checks the input arguments of the split, the memory-option rejections, the too-small and above-physical errors before start, and start-twice with a different limit
- [x] 3.3 Rebuild the jar with `vendorPythonJar` and update `_bridge.open_session` to pass budget, threads, and codegen; verify the existing pytest suite passes with `timeout 600s ./gradlew pythonTest --no-daemon`

## 4. Database engine options (Python API)

- [x] 4.1 Add `threads` and `codegen` keyword options to `Database` with validation before start and open (design D6), and update docstrings; verify tests for options reaching the engine (memory status budget, worker count, interpreted) and the invalid-value errors pass

## 5. CLI

- [x] 5.1 Add `cli.py` with the `CliOption` table, argparse built from it, `CliConfig`, and all pre-start validation (sizes, threads, codegen, spill dir/quota, managed `--jvm-arg`, arrow to TTY, `-c`/`-f` exclusivity); add `__main__.py` and the `[project.scripts]` entry; verify `test_cli_options.py` (table-driven mapping, every validation message, `--help` lists every option with its target, no JVM started) passes
- [x] 5.2 Add `_output.py` writers for `table`, `csv`, `json`, `arrow` (design D7); verify unit tests over in-memory pyarrow tables for nulls, CSV quoting, JSON exact integers, non-finite floats, cast-to-string types, empty results, and arrow round-trip pass
- [x] 5.3 Implement the non-interactive run with exit statuses 0/1/2/130/141, `-f FILE` and `-f -`, and the spill no-op log record; verify `test_cli_run.py` child-process cases on the committed fixtures (each output format, query and unsupported-feature errors, SIGINT → 130, spill options leave the directory untouched and are logged) pass
- [x] 5.4 Implement the minimal REPL (design D9); verify child-process tests for two queries then `:quit`, error then query, multi-line query, end of input, and `--output arrow` rejected
- [x] 5.5 Extend the architecture test so `cli.py` and `_output.py` do not import `_bridge`; verify it fails on a planted import and passes on the real tree

## 6. Support matrix and integration

- [x] 6.1 Add `MainContracts.PYTHON_CLI` (`LBJ-python-cli`, PARTIAL) and extend the `python/Embedding` scope text, regenerate `support-matrix.json` and `build-manifest.json`; verify the support-matrix consistency test and the `errors.py` placeholder-table test pass
- [x] 6.2 Build the wheel with `pythonWheel`, install it into a fresh venv, and verify `ladybug4j --help` and `ladybug4j <fixture> -c <query> --output csv` work from the installed console script
- [x] 6.3 Run `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, and `timeout 600s ./gradlew check --no-daemon`, and verify both gates pass (rerun known flaky tests alone before blaming the change)

## Workflow follow-up

- Run `/openspec-verify-change`, then archive the change and sync the `python/cli`, `python/embedding`, and `main/client-session` deltas.
- The maintainer commits from the host; confirm `git status --porcelain` shows nothing of the change left untracked.
