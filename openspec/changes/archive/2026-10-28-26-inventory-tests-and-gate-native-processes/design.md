# Design

## Context

See proposal.md (Why) and `specs/project/baseline/spec.md` for the requirements.

The current state that shapes the approach:

- About 270 JUnit test classes across 16 subprojects. Architecture tests are
  module-local and source-text based (`FormatReadOnlyArchitectureTest`,
  `WalReadOnlyArchitectureTest`, `SchemaDerivationArchitectureTest`, `ArchitectureMapTest`).
  None of them sees other modules' code.
- No main or test class uses `ProcessBuilder`, `Runtime.exec`, `System.load*`, or
  `SymbolLookup.libraryLookup` today. The only `Runtime.getRuntime()` use is
  `availableProcessors()` in `processor/ExecutionOptions.java`.
- Third-party runtime dependencies are Arrow memory-core, memory-unsafe, and vector,
  plus Janino and the ANTLR runtime. None of them loads a JNI library on the paths we
  use. `arrow-c-data` (JNI) is not a dependency.
- Root `check` depends on 13 Python `Exec` verifiers: 12 in `build.gradle.kts` (the
  `tasks.named("check")` block) plus `:benchmark:compatibilityFixtures`, which runs from
  the `benchmark/` directory. The catalog and node-scan stage `--check` paths run
  `<cache>/lbug --version` when `.build-cache` holds the oracle
  (`tools/generate-catalog-fixtures.py:1791`, `tools/generate-node-scan-fixtures.py:2363`);
  `checkMidScaleFixture` runs `mid_scale_fixture.check()`, which starts no process. The
  other `--check`/`--check-offline` paths start no process, but the parser, binder,
  optimizer, expression, and pipeline generators import `ctypes` at module level, as does
  their shared `tools/lbug_oracle.py`. On CPython, `import ctypes` itself raises the
  `ctypes.dlopen` audit event: the stdlib opens the process handle for `ctypes.pythonapi`.
- Native oracle tasks live in `benchmark/build.gradle.kts` (`fetchLadybug`,
  `buildNative`, `generateFixtures`, `differentialTest`). The `tools/generate-*.py`
  generators are run by hand and have no Gradle task.

## Goals / Non-Goals

**Goals:**
- Enforce the gate mechanically for both halves of `check`: compiled JVM code and the
  Python verifiers.
- Produce an inventory that change 53 can work through row by row.

**Non-Goals:**
- Adding Gradle tasks for the `tools/generate-*.py` generators. They stay explicit,
  hand-run scripts. Only their `--check` modes are in scope.
- Scanning third-party jars. Their native behavior is covered by the dependency review
  recorded in the inventory, not by the scan.
- Moving or rewriting any test. Migration is change 53. The inventory only marks it.
- A runtime (JFR `jdk.ProcessStart`/`jdk.NativeLibraryLoad`) monitor for test JVMs. See D2.

## Decisions

### D1. Static bytecode scan with the JDK ClassFile API, run as a JUnit test in `main`

The gate is one JUnit class, `NativeProcessGateTest`, in `main`'s `architecture`
package, next to `ArchitectureMapTest`. It parses every `.class` file under each
subproject's `build/classes/java/main`, `build/classes/java/test`, and, where present,
`build/classes/java/testFixtures` with `java.lang.classfile` (final in JDK 24, so it adds
no dependency). Test fixtures are test code on the `check` test classpath. It reports
every `invoke*` instruction, and every method-handle bootstrap argument of an
`invokedynamic` (method references such as `ProcessBuilder::start`), whose owner and
name match the forbidden set:

| Owner | Methods |
|---|---|
| `java/lang/ProcessBuilder` | `start`, `startPipeline` |
| `java/lang/Runtime` | `exec`, `load`, `loadLibrary` |
| `java/lang/System` | `load`, `loadLibrary` |
| `java/lang/foreign/SymbolLookup` | `libraryLookup` |

`main`'s `test` task gets an explicit `dependsOn` on every other subproject's
`testClasses` (and `testFixturesClasses`). The list of class directories reaches the
test through a system property set in `main/build.gradle.kts`, so the test never guesses
paths. The same directories are declared as task inputs, so a change in any scanned
module reruns the gate instead of leaving `:main:test` up to date. The test
fails if any expected directory is missing, so a skipped module cannot pass silently.
It asserts a minimum scanned-class count so that an empty scan fails.

Alternatives:
- Source-text grep, as in the existing architecture tests. Rejected: it misses
  static imports and aliases, and it produces false hits in comments and manifest
  strings, for example the `lbug_cli-linux-x86_64.tar.gz` asset URLs in storage tests.
- ArchUnit. Rejected: it adds a dependency where the JDK already covers the need.
- A Gradle task in `build-logic`. Rejected: the proposal asks for an architecture
  test, and a JUnit test reports through the same channel as the other architecture
  checks.

`Linker.downcallHandle` over `Linker.nativeLinker().defaultLookup()` is not
forbidden. It loads no library beyond what the JDK process already maps, and change
35's C Data export may need FFM upcalls and downcalls. Only loading a library by name
or path is gated.

### D2. No runtime monitor in test JVMs

A JFR stream in every test JVM would also catch reflection and third-party calls. It
would also add an agent-like listener to every test run, need a report-and-verify
Gradle step, and require an allowlist of JDK-internal libraries. Rejected for now: the
static scan plus a dependency review covers the real risk. If change 35 adds a
dependency with native code, its own review decides.

### D3. Python verifiers run under an explicit audit-hook runner

New `tools/offline_check.py` takes a script path and its arguments. It installs a
`sys.addaudithook` hook (PEP 578) and runs the script with `runpy.run_path`. The hook
raises on the events `subprocess.Popen`, `os.system`, `os.exec`, `os.posix_spawn`,
`os.spawn`, `os.fork`, `os.forkpty`, and `ctypes.dlopen`. It prints the
verifier name and the attempted command, then exits non-zero. Every Python verifier
that `check` depends on is invoked as
`timeout <n> python3 tools/offline_check.py tools/<script>.py --check…`. That includes
the provenance and build-manifest checks, which already start no process; guarding
them keeps the rule uniform.

The hook ends the interpreter with `os._exit` instead of raising, so no `except` clause
in a verifier can swallow the violation.

Because `import ctypes` raises `ctypes.dlopen` (see Context), the guard has no `ctypes`
exemption. Instead, verifiers never import `ctypes` on a `--check` path. The C API
layouts and helpers move from `tools/lbug_oracle.py` into `tools/lbug_capi.py`, and the
generators import `ctypes` and `lbug_capi` only inside the oracle worker functions. The
worker runs in its own subprocess on the opt-in generation path. `lbug_oracle.py` keeps the
offline constants, cache handling, and corpus reader. Maintainer decision during apply;
the alternatives were to exempt the stdlib's own handle at import (rejected: the gate then
depends on a frame inspection of CPython internals) or to allow any `dlopen(None)`
(rejected: `ctypes.CDLL(None).system(...)` would start a process without an audit event).

Alternatives:
- `sitecustomize.py` through `PYTHONPATH`. Rejected: hidden behavior, and it silently
  does nothing under `python -I`.
- Patching each script. Rejected: it is easy to forget in a new verifier, and the
  build check in D5 could not see it.

### D4. Catalog and node-scan `--check` drop the `--version` call

In both scripts, `check()` keeps the release-tarball SHA-256 comparison when the
tarball is cached, and removes the binary execution. The `--version` identity
assertion already runs at generation time, which records it in the manifest. No
fixture bytes or manifests change. The node-scan `check()` also stops requiring the
`.build-cache` identity record, as the catalog `check()` already does, so it passes on a
fresh clone.

### D5. Build consistency check for `check` dependencies

A root task `checkOfflineVerifiers` is added to `check`. It iterates the `Exec` tasks
reachable in the task graph from any `check`, `build`, `test`, or `integrationTest`
task, and fails when an `Exec`'s command line, after an optional leading `timeout <n>`,
is not `python3 <tools/offline_check.py> …`. The guard path is resolved against the
task's working directory, so `:benchmark:compatibilityFixtures` uses
`../tools/offline_check.py`. It also fails when one of those roots reaches
`:benchmark:fetchLadybug`, `buildNative`, `generateFixtures`, or `differentialTest`,
which covers the opt-in requirement. It inspects `gradle.taskGraph` in `whenReady`, so
it sees the real graph rather than a declared list, and it fails before any task runs.
`JavaExec` (`checkFormat`) runs the JDK's own launcher and is out of scope.

### D6. Inventory format and how it is produced

`inventory.md` in this change directory has one Markdown table per subproject with
the columns: test class, tier, native fixtures read, what it takes from them,
permanent-suite area or `migrate (53)`, and notes.

A throwaway helper under the change directory finds each class's fixture use by
listing the test classes and grepping their sources and helpers for
`fixtures/native-v47/…` paths and the shared fixture loaders. Tier and migration marks
are then assigned by reading each class. The helper is not committed as tooling. The
one-time completeness check (every class listed once, no stale rows) is a task step,
not a permanent test: the inventory is archived with the change and is not a live
artifact.

Tier rules used in the inventory:
- `compatibility`: asserts values captured from native `v0.21.1` (oracle JSON,
  manifest facts, native output), or asserts decode of native bytes against
  native-reported facts.
- `golden`: compares against a Java-produced snapshot (plans, explain output).
- `unit`: everything else, including tests that open a native-built database but
  assert hand-checked values. These are the `migrate (53)` candidates, unless the
  native fixture is needed for a storage reason an in-memory source cannot supply
  (real page or codec layout, negative native files, no-mutation of a real native file);
  those are marked `keep: <area>`.

Areas: the storage and format areas of the permanent suite, the end-to-end query set,
and a semantic oracle area. The semantic oracle area holds compatibility classes that
assert native-captured parser, binder, function, expression, planner, or optimizer facts.
Each is marked `review (53)`: change 53 keeps only the assertions where native behavior
is the open question (error text, null ordering, overflow) and converts the rest to
hand-checked unit tests. Maintainer decision during apply, after the classification found
18 such classes that fit no storage area.

## Risks / Trade-offs

- [Reflection or `MethodHandle` lookup bypasses the bytecode scan] → Review rule only;
  no project code uses reflection for process or library access. D2 records why there
  is no runtime monitor.
- [The `main` test task now depends on every module's test classes, so a `:main:test`
  run compiles everything] → Acceptable. `check` compiles everything anyway, and the
  scan only reads class files.
- [The audit hook blocks a legitimate future need, for example `git` in a verifier] →
  Intended: such a verifier is not offline and belongs to an opt-in path.
- [Inventory goes stale as changes 27–52 add tests] → Accepted. Change 53 re-reads the
  sources and uses the inventory as its starting map, not as the authority.

