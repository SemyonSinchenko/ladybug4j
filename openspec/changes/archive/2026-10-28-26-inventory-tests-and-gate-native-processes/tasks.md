# Tasks

## 1. Offline Python verifiers (design D3, D4)

- [x] 1.1 Add `tools/offline_check.py`: install the PEP 578 audit hook (`subprocess.Popen`, `os.system`, `os.exec`, `os.posix_spawn`, `os.spawn`, `os.fork`, `os.forkpty`, `ctypes.dlopen`), run the target script with `runpy.run_path`, and exit non-zero with the verifier name and the attempted command when the hook fires. Verify with a stdlib `unittest` under `tools/` whose fixture scripts call `subprocess.run(["true"])` and `ctypes.CDLL(None)`: both are stopped and the diagnostic names the command. Also verify that a clean script passes through its own exit code and arguments.
- [x] 1.2 Remove the `--version` execution from `check()` in `tools/generate-catalog-fixtures.py` and `tools/generate-node-scan-fixtures.py`, keeping the cached-tarball SHA-256 comparison. Verify that `timeout 120 python3 tools/offline_check.py tools/<script>.py --check` passes for both, with the `.build-cache` oracle present and with it absent. Confirm `git diff --stat fixtures/` is empty.
- [x] 1.3 Route every Python `Exec` that root `check` depends on through `timeout <n> python3 tools/offline_check.py …`, adding a `timeout` where one is missing. Verify that each of the 13 tasks passes individually, e.g. `timeout 300s ./gradlew checkCatalogFixtures checkMidScaleFixture checkProvenance checkBuildManifest --no-daemon`.

## 2. Check task-graph guard (design D5)

- [x] 2.1 Add root task `checkOfflineVerifiers`, wired into `check`. From `gradle.taskGraph.whenReady`, it fails when an `Exec` in the graph is not an `offline_check.py` invocation, or when the graph contains `:benchmark:fetchLadybug`, `:benchmark:buildNative`, `:benchmark:generateFixtures`, or `:benchmark:differentialTest`. The diagnostic names the task. Verify that it passes on the tree. Then temporarily point one verifier's command line at the script directly, or make `check` depend on `:benchmark:differentialTest`, and confirm the build fails naming the task. Revert the probe.

## 3. JVM native-process gate (design D1)

- [x] 3.1 Wire `main/build.gradle.kts`: `:main:test` depends on every other subproject's `testClasses` and receives their `build/classes/java/{main,test}` directories through one system property. Verify with `timeout 300s ./gradlew :main:test --tests '*NativeProcessGateTest' --no-daemon --dry-run` that the task graph lists every subproject's `testClasses`.
- [x] 3.2 Add `main/src/test/java/.../main/architecture/NativeProcessGateTest.java`. It scans with `java.lang.classfile` for the forbidden owner/method set in design D1. It fails on a missing class directory or a scanned count below a fixed floor, and reports class, method, and call for each hit. Add test-only probe classes: they are compiled into the test from a temporary directory or built in memory with the ClassFile API, and never committed into a scanned output. Use them to check that `ProcessBuilder.start`, `Runtime.exec`, `System.loadLibrary`, and `SymbolLookup.libraryLookup` are each detected, and that `Runtime.availableProcessors` and `Linker.nativeLinker().defaultLookup()` are not. Verify with `timeout 300s ./gradlew :main:test --tests '*NativeProcessGateTest' --no-daemon`.

## 4. Test tier inventory (design D6)

- [x] 4.1 Write a throwaway helper in this change directory. It lists every `*Test.java` class (including nested test-only helpers that carry `@Test`) per subproject and the `fixtures/native-v47/…` paths and fixture loaders each one reaches. Verify that the class count it reports matches `find . -path ./ladybug -prune -o -path '*/src/test/*' -name '*Test.java' -print | wc -l`.
- [x] 4.2 Write `inventory.md` in this change directory. It has one table per subproject with these columns: class, tier (`unit`/`golden`/`compatibility`), fixtures read, what the test takes from them, permanent-suite area or `migrate (53)`, and notes. Assign tiers by reading each class against the D6 rules. Verify with the helper that every class appears exactly once and no row names a missing class.
- [x] 4.3 Add the inventory sections "Permanent compatibility suite": format and primitives, WAL inspection, codecs, node columns, CSR, indexes, catalog, the bounded end-to-end query set with its queries listed, and the semantic oracle area whose classes are each marked `review (53)`. Add "Migration targets for change 53", where each target names the fixture it would stop reading. Also add a short dependency review stating that no third-party runtime dependency loads a native library. Verify that every `compatibility` row maps to one named area and every `migrate (53)` row names its fixture.

## 5. Integration gates

- [x] 5.1 Run `timeout 120s openspec validate 26-inventory-tests-and-gate-native-processes --strict`, `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, and `timeout 600s ./gradlew check --no-daemon`. All must pass. Also run `./gradlew check` once with `.build-cache` present, and confirm from the process list or an `strace -f -e trace=execve` smoke that no `lbug` process starts.
- [x] 5.2 Regenerate `build-manifest.json` (`./gradlew generateBuildManifest`) and `support-matrix.json` if their generators pick up the changed tools. Verify that `checkBuildManifest` passes and no capability claim changed. Run `git status --porcelain` and confirm that every file belonging to the change is present for the maintainer to commit.

## Workflow follow-up

- The maintainer commits from the host. The container cannot commit, because `.git` is read-only.
- Archive the change and sync the `project/baseline` delta into the main spec.
- Confirm that the committed tree alone builds and passes `check`.
