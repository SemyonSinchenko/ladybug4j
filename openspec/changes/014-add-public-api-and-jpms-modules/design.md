# Design

Status: drafted on 2026-12-18 for the maintainer's review, before implementation. The proposal lists several decisions as open ("Decide, once for all SPIs, …"; the cancel contract; the module boundaries handed over by 003). Each has a recommendation below. Nothing is implemented yet. The recommended staging (D9) splits the change, which is the maintainer's call, as with 013.

## Context

Facts collected from the tree on 2026-12-18 (re-verify before implementing):

- 17 Gradle subprojects, none with a `module-info`; everything runs on the class path. `jdk.incubator.vector` is added by the `IncubatorVectorPlugin` (common, function, expression, processor, codegen, main, benchmark); native access is `--enable-native-access=ALL-UNNAMED`.
- Every runtime dependency is a named module: Arrow 19 (`arrow-vector`, `arrow-memory-core`, `arrow-memory-unsafe`, `arrow-c-data`, `arrow-format`: a `module-info.class` at the root); Jackson 2.21 and slf4j-api 2.0.17 (multi-release `module-info`); ANTLR 4.13.2 (`Automatic-Module-Name: org.antlr.antlr4.runtime`). The exception is flatbuffers-java 25.2.10, which has neither, so it would be the filename-derived automatic module `flatbuffers.java`, the name Arrow's `arrow-format` requires.
- The bytecode `DependencyScanner` (383 lines) and its test (503 lines, 13 tests), with `dependency-edges.json` (96 lines) and the `checkDependencyEdges` task, enforce module edges plus five package or member rules: `storage-arrow-reference`, `adapter-internals-reference`, `parser-forbidden-reference`, `forbidden-address-extraction` and `cross-module-package-cycle`.
- 16 `*ContractsTest` classes (633 lines; 14 through `ContractCoverage.checkPackages`, which scans the class path) check the `*Contracts.java` registries (6,544 lines together).
- The public API leaks engine types:
  - `Database`: `optimizerSequence`, `memoryStatus`, `memory`, `pageCacheStatus`, `catalog`, `indexDescriptors`;
  - `PreparedStatement.plan`;
  - `QueryResult`: `columnType`, `columnLogicalType`, `next(ResultBatch)`, `profile`, `plan`;
  - `DatabaseOptions` components: `ExecutionOptions`, `CodegenOptions`, `OptimizerRules`, `SpillOptions`.
  
  `Connection` is clean. Main tests are the heavy callers (`ResultBatch` in 52 files, `memoryStatus` in 24); benchmark uses them in 4–6 files. Python uses only `ClientSession`.
- Reflection: the codegen `StageCompiler` defines hidden classes through `privateLookupIn` in `codegen.generated`; `StageBytecodeEmitter` names `function.kernel.*` classes; `ContractCoverage` scans the class path. There is no `ServiceLoader` and no `setAccessible`.
- `processor` is one package: 139 main files, about 42,800 lines. `transaction` has 6 files and 241 lines, used by processor and main.
- `ClientSession.cancel` leaves a handle whose stream ended as is, so Python keeps its own `_interrupted` set (`connection.py`). The CLI materializes every result (`cli.py`, `get_as_arrow()`); only the TUI reads `read_next_batch`.

## Decisions (recommended)

### D1. One named module per subproject, three tiers

Each subproject gets a `module-info.java` named `io.github.semyonsinchenko.ladybug4j.<subproject>`. The tiers:
- the user API, exported unqualified;
- `spi` packages, exported unqualified once 016–019 create them (014 creates none, per the proposal's non-goals);
- internals, exported only to the sibling modules that use them (`exports … to …`).

`requires jdk.incubator.vector` replaces the plugin's flag for compilation. The launch flags become `--enable-native-access=io.github.semyonsinchenko.ladybug4j.common` (and whichever modules create segments), plus Arrow's `--add-opens java.base/java.nio=org.apache.arrow.memory.core`.

The class-path fat jar stays the Python and CLI distribution and keeps stripping `module-info`, so every module must also work unnamed.

### D2. JPMS replaces the module-edge half of the scanner; a small package check stays

`requires` lines carry the dependency direction now held in `dependency-edges.json`, and the compiler enforces it. The rules JPMS cannot express stay in a reduced checker (a test, not a Gradle task):
- package rules: storage must not reference Arrow; adapter internals; parser-forbidden references;
- the `forbidden-address-extraction` member rule;
- package cycles inside a module.

Recommended removals: `dependency-edges.json` and the edge half of `DependencyScanner`. The `architecture/code-rules` "Module dependency invariants" requirement is modified to say that `module-info` is the edge table.

### D3. Tests stay on the class path

Gradle's module-path testing needs `--patch-module` for white-box tests, and almost every test is white-box (package-private access in `processor`). Tests keep running on the class path. One new test boots the per-module jars on the module path (D5) and runs a query through the public API plus an Arrow export. That test proves the descriptors, the qualified exports, the hidden-class lookup in `codegen` and the `function.kernel` loading under JPMS.

### D4. The public API stops leaking engine types; tests use an internal accessor

The public types (`Database`, `Connection`, `PreparedStatement`, `QueryResult`, `DatabaseOptions`) keep only user-level methods:
- open, connect, prepare, execute;
- Arrow export of a result;
- column names and logical type names;
- options as plain keys and values (`DatabaseOptions.with(String, String)` plus the named common settings).

The engine-typed methods move to one internal class, `main.internal.Engine` (static accessors such as `Engine.plan(PreparedStatement)` and `Engine.memoryStatus(Database)`), exported only to the benchmark module. Tests reach it from the class path. This rewrites mechanically about 80 test files and 6 benchmark files, with no behavior change.

### D5. Per-module jars and a BOM next to the fat jar

Every module publishes its jar with its `module-info`, plus a BOM (`ladybug4j-bom`) pinning their versions. The fat jar stays the Python and CLI artifact and keeps its size budget. Per-module jars let a host that already ships Arrow and Jackson (Spark executors) avoid the about 4.3 MB of duplicates.

### D6. Plugin registration: explicit first, `ServiceLoader` as a second path to the same registry

AGENTS.md already allows discovery through the platform `ServiceLoader` "with explicit registration still available". Recommendation: every SPI of 016–019 registers through `DatabaseOptions` (explicit, ordered, testable). A database also loads `ServiceLoader` providers into the same registry when, and only when, an option enables discovery (off by default, so a class path never changes a plan silently). The built-ins register explicitly, not through `provides`. 014 records this rule in `architecture/engine-contracts`; the SPIs implement it.

### D7. One export test replaces the 16 contract tests; registries shrink with it

Under JPMS the exported packages are the public surface. One test walks each module descriptor's unqualified exports and checks each exported public type for a support entry, replacing `ContractCoverage`'s class-path scan and the 16 per-module tests. `RuleContextArchitectureTest` becomes the SPI-surface test: an `spi` package may reference only API, `spi` and JDK types, no storage, memory or execution internals. The `*Contracts.java` registries keep the entries the support matrix needs. Entries that only mirrored internal classes for the coverage scan are removed. That compaction is mechanical but large (6,544 lines), so it can be its own stage (D9).

### D8. Small contract fixes

- **Cancel after the stream ended:** cancelling a handle whose production ended marks it cancelled. Every later batch request on it fails with the cancellation diagnostic. Batches already handed out stay valid, as for an exported stream. Python then drops its `_interrupted` set. This changes `main/client-session` "Cancellation from any thread".
- **CLI streaming:** the CLI prints batch by batch through `read_next_batch`, so output starts before the query ends and memory stays one batch deep. Column widths of the box format come from the first batch; a later wider value is shown as wider without re-aligning earlier rows. The exact format stays human-facing text.
- **Stable public error codes:** the `ClientErrorCodes` (13 today) become the public contract. Native message text stays the oracle only for the native provider's own fixtures.

### D9. Recommended staging (maintainer's call)

014 touches every module. Recommended split, each stage gated and archived on its own:

| Stage | Content | Spec deltas |
|---|---|---|
| 014-1 | D8 small contract fixes | main/client-session, python |
| 014-2 | fold `transaction` into `storage`; split `processor` into sub-packages (scan, join, aggregate, recursive, pipeline, sink, codegen bridge) with their package-private internals | architecture/engine-contracts (Module structure) |
| 014-3 | D1/D2/D3 `module-info`s, launch flags, reduced checker, module-path boot test | architecture/code-rules, project/build |
| 014-4 | D4 API without engine types, internal accessor | main/client-session, main/arrow-export |
| 014-5 | D5 per-module jars and BOM; D7 export test and registry compaction; D6 rule | project/build, architecture/engine-contracts |

014-2 comes before the modules so that the processor's package boundaries are drawn once (proposal). Its cost is about 140 files changing package, mostly `package` lines, imports and widened visibility. It would be reviewed as a move-only diff.

## Risks / Trade-offs

- Qualified exports grow with every cross-module internal use; a long `exports … to` list is the measure of how leaky the internal boundaries are, and stays visible in review.
- The fat jar keeps the class-path world alive next to the module world; D3's boot test is what keeps the module world working.
- The processor split widens visibility from package-private to public-in-unexported-package; JPMS (014-3) is what keeps it internal, so 014-2 and 014-3 should land close together.
