# Tasks

- [x] 0.1 Maintainer discussion (change 135.25 design D4): adopted on 2026-11-26 and moved before change 150.0.
- [x] 1.1 `StageBytecodeEmitter`: port the change 135.22 prototype (rows runs, dense and set-bit loops, word filter, null rules, scratch and outputs, deferred first error) with definition-method calls resolved exactly (design D1, D2).
- [x] 1.2 Close the coverage gaps: flat runs and preludes, guarded and unguarded `CASE`, two-word values (`INT128`, `UINT128`, `INTERVAL`), and every remaining prototype `Unsupported` shape. A temporary differential test runs every `KernelCoverageTest` region on both backends (design D3).
- [x] 1.3 Switch `StageCompiler` to the emitter with the bytecode budget and `BYTECODE_BUDGET` (design D4); class size in explain and profile. Convert the source-text tests to class-shape or behavioural assertions; differential, first-error, allocation-budget and hot-method tests on the new backend.
- [x] 2.1 Remove Janino, `StageEmitter`, the INLINE form and the temporary differential test; replace the spike's Janino tests; update the smoke driver; regenerate `support-matrix.json` and `build-manifest.json` (design D5).
- [x] 2.2 `timeout 120s openspec validate 151-1-switch-stages-to-classfile-backend --strict`, `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 2700s ./gradlew check --no-daemon`.
- [x] 3.1 AWS gate (design D6) against the Janino jar in one session; record numbers and the outcome in design "Gate results"; revert if it fails.
