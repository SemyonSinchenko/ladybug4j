# Proposal

Depends on: 001-reset-roadmap-and-compact-specs, 003-strip-narration-and-restructure-packages.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

The reset's thesis is a pluggable engine with storage, function, rule and type SPIs (013, 014, 012, 016, 023).
Today there is no line between the user API, an SPI and internals:

- `QueryResult` and `Database` expose `ResultBatch`, `PhysicalPlan`, `MemoryManager` and
  `PassSequence`; the Java `Connection` parameter API (`main/client-session` "Java connection
  parameters") predates the Arrow-out session facade.
- Module boundaries are enforced by a bytecode scanner over a default-deny edge table
  (`DependencyScanner` and its test, 383 + 506 LOC, `dependency-edges.json`, `checkDependencyEdges`)
  that "mirrors the native dependency direction" (change 02 D5), not by the compiler.
- 16 `*ContractsTest` classes (636 LOC) check that every public type has a support-registry entry;
  under JPMS the exported packages are the public surface. `RuleContextArchitectureTest` (no storage,
  memory or execution types in the rule context) is the most reusable check for every SPI.
- The fat jar strips `module-info` (`main/build.gradle.kts:226-239`). Spark executors already ship
  Arrow and Jackson; the fat jar duplicates about 4.3 MB of them there (jar audit, 2026-12-10).
- JPMS `provides` and `ServiceLoader` are the standard plugin mechanism; the maintainer allowed them on
  2026-12-12 (explicit registration stays available), and `optimizer/rules` no longer forbids discovery.

## What Changes

- A `module-info` per module; three tiers: the user API (`Database`, `Connection`,
  `PreparedStatement`, results as Arrow), `spi` packages, and unexported internals.
- `QueryResult` and `Database` stop leaking engine types; internal callers and tests move to
  internal accessors.
- Per-module jars (and a BOM) next to the fat jar.
- Replace the dependency-edge scanner with JPMS; keep a small check only for package rules JPMS
  cannot express. Replace the 16 contract tests with one test over module exports, and generalize
  the rule-context test into an SPI-surface test.
- Decide, once for all SPIs, whether plugins register explicitly through `DatabaseOptions` or are
  also discovered through `ServiceLoader`.
- Compact the support registry with the contract tests (`StorageContracts` is 914 lines; REF-11 of
  change 25).
- Stable public error codes; native message text stays the native provider's oracle, not the public
  contract (11, 12, 135.15).
- Fix the `ClientSession.cancel` contract: a no-op after production ends, so Python keeps its own
  `interrupted` flag (41).
- The CLI streams output batch by batch through `read_next_batch` instead of materializing a table
  (40 non-goal; the iterator exists since 41).
- Module boundaries handed over by change 003 (2026-12-13), decided together with the JPMS modules
  so they are redrawn once: fold `transaction` (241 main lines, a 4.9 KB jar, storage snapshots only)
  into `storage`; split `processor` (40.5k main lines, one package) into sub-packages whose
  package-private internals JPMS can then keep unexported.

## Non-goals

- The SPIs themselves (013, 014, 012, 016, 023); platform relaxation and optional modules (011).
- Compatibility shims for the old API (the project is 0.0.0.x).

## Capabilities

### Modified Capabilities
- `architecture/engine-contracts`: modules, API and SPI tiers, plugin registration rule.
- `architecture/code-rules`: dependency invariants through JPMS.
- `main/client-session`: the public API surface; the Java connection parameter API.
- `main/arrow-export`: Java callers export through the public API only.
- `project/build`: per-module jars, BOM, `module-info` in published jars.

## Impact

All modules (`module-info`), `main` (API classes, architecture tests), `build-logic`, root
`build.gradle.kts`, `python` bridge (uses only the public facade).
