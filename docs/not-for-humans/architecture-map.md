# Architecture map

This map links every Ladybug4j runtime module and public contract to its Ladybug
tag `v0.22.1` counterpart and records every intentional Java difference. It is
checked by the map-coverage test in `main`: every Gradle project must be
classified below, and every support-registry diagnostic identifier must appear
exactly once in the contract inventory.

Native source directories are `ladybug/src/<layer>` (implementation) and
`ladybug/src/include/<layer>` (public headers); the pinned tag is `v0.22.1`.

## 1. Project classification

| Gradle project | Classification | Rationale |
|---|---|---|
| `:common` | runtime layer | native `src/common` |
| `:parser` | runtime layer | native `src/parser` + build-generated `antlr4` |
| `:binder` | runtime layer | native `src/binder` |
| `:catalog` | runtime layer | native `src/catalog` |
| `:function` | runtime layer | native `src/function`; native `extension` maps partly here |
| `:planner` | runtime layer | native `src/planner` |
| `:optimizer` | runtime layer | native `src/optimizer` |
| `:storage` | runtime layer | native `src/storage`; package `storage.transaction` is native `src/transaction` |
| `:expression` | runtime layer | native `src/expression_evaluator` (renamed by the roadmap) |
| `:processor` | runtime layer | native `src/processor` |
| `:graph` | runtime layer | native `src/graph` |
| `:codegen` | runtime layer, JVM-specific | deliberate Java execution backend; no native counterpart |
| `:main` | runtime layer | native `src/main`; native `c_api` maps to these API contracts |
| `:tools` | runtime layer, JVM-specific | counterparts are the native repo-root tools, not `src/` layers |
| `:regex` | third-party library build | SafeRE (module `org.safere`) compiled from the pinned `safere` submodule, a fork with a thin patch (`regex/provenance.yaml`), standing for native's bundled `third_party/re2` with `java.util.regex` syntax instead of RE2's; only `:function` depends on it |
| `:benchmark` | build/support project | Python benchmark harness packaging; outside the runtime graph |
| `:s3` | byte-source plugin | `s3://` byte source (SigV4-signed ranged GETs over the JDK HTTP client, entity-tag pinned reads); depends only on `:storage`; no engine module depends on it and the distributable jar does not carry it |
| `:webhdfs` | byte-source plugin | `webhdfs://` and `swebhdfs://` byte sources (WebHDFS REST over the JDK HTTP client: HDFS name nodes, Apache Ozone HttpFS gateways); depends only on `:storage` and `:common`; only `:main` reads it, statically, for its support catalog; the distributable jar does not carry it |
| `:arrow` | optional adapter | Arrow Java reader over the engine's Arrow C stream export (`ArrowResults.reader`); depends on `:main`; no engine module depends on it and the distributable jar does not carry it |
| `:bolt` | optional plugin | Bolt 5.0-5.4 protocol over host-provided streams (`BoltConnection`) and the `bolt` result format; depends on `:main`; no engine module depends on it and the distributable jar does not carry it |
| `:server` | distribution | Spring Boot application serving one database over Bolt (`BoltServer`), with TLS from SSL bundles, static users, health and metrics; a class-path application without a module descriptor or support entries; its runtime artifacts are listed in `server/server-dependencies.json` |
| `:bom` | build/support project | published `java-platform` BOM pinning the published runtime modules and their locked third-party versions; no code, outside the runtime graph |
| `build-logic` | build/support (included build) | convention plugins; not a runtime module |

## 2. Native-to-Java layer mapping

- `expression_evaluator` -> `expression` (roadmap rename; same responsibilities).
- `c_api` -> `main` API contracts (no separate Java module).
- `extension` -> placeholder contracts under `function` (extension functions) and
  `catalog` (extension types), plus the storage extension surface noted in the
  inventory.
- Build-generated `antlr4` -> stage-01 parser provenance and the generated
  `io.github.semyonsinchenko.ladybug4j.parser.antlr` build artifacts (not public contracts).
- `include` is a source-layout header container, not a runtime layer; its
  `src/include/<layer>` subdirectories map to the same Java module as their
  implementation directory.
- `codegen`, `tools`, and `benchmark` are deliberate JVM/project additions with no
  native `src/` counterpart (tools counterpart: native repo-root `tools/`).
- `regex` builds SafeRE from the `safere` submodule, standing for native's `third_party/re2`,
  the engine of native's regex functions; it is not a `src/` layer and has no runtime contracts.
- The sanctioned native-address boundary lives in `common.memory.internal` (the audited
  `common.memory.internal.NativeMemory` class allocates and frees native memory and is the only
  code allowed to hold a raw address or form a raw-address segment); its address-stability smoke
  tests are in `common.memory.smoke`.

## 3. State ownership vocabulary

`IMMUTABLE_PLAN` (fixed for a plan/configuration/metadata lifetime), `EXECUTION_GLOBAL`
(one execution or session, shared across workers), `WORKER_LOCAL` (one worker for one
task), `BATCH_LOCAL` (one `DataChunk` batch), `DURABLE` (outlives the process; database,
WAL, or shadow files). Every support entry records the classifications its contract
participates in; an empty set records a contract with no state.

## 4. Intentional dependency divergences from native header cycles

Native headers are heavily cyclic; the Java contract graph is acyclic by design
(the `requires` lines of each module's `module-info.java`, enforced by the compiler; the
package rules JPMS cannot express are checked over compiled bytecode by `DependencyScanner`):

1. `common` depends on nothing; every identity, vector, and metadata vocabulary lives there.
2. `codegen` is a leaf beside `processor`: it may depend only on `common`, `function`,
   `expression`, and `processor`, and can represent only evaluator chains inside already-mapped
   pipelines. It reads kernel descriptors, expression descriptions, and the stage-08 string and
   date helpers; `processor` never depends on `codegen` and sees it only through `RegionStage`.
3. `expression` breaks the native evaluator-to-catalog cycle: it sees `common` and
   `function` contracts only.
4. `main` is the composition root (registry assembly, launcher, API surface) and is the
   only module allowed to depend on all runtime modules including `tools` and `codegen`.
5. `tools` deliberately does not depend on `main`: shell/inspector entries stay below the API.
   The inspector may depend on `storage` for the format inspection core and on `catalog` for the
   decoded catalog/metadata snapshot types it renders (stage 06), exactly as the native repo-root
   tools link storage; it still never depends on `main`.
6. `parser` never references `processor` or `codegen`; storage code never references Arrow;
   generated-code packages never reference storage or buffer-adapter internals.
7. `benchmark` sits outside the runtime graph; runtime modules cannot depend on it.
8. `planner` sees `parser` and `function` because the bound model's signatures carry parser enums
   (`ExpressionType`, `MatchClauseType`, `SourceSpan`) and resolved function overloads, as native
   `src/planner` includes `function/` and `parser/` headers. It never sees `storage`: index
   availability is recorded as a candidate and resolved after planning (stage 13).

## 5. Contract inventory

Every contract row resolves both halves of its native mapping. The diagnostic ID's area selects the
implementation and public-header roots below; the row's counterpart column narrows that mapping to
the relevant header, source area, or explicitly JVM-specific contract. A dash means there is no
native counterpart to claim.

| Contract area | Native implementation root | Native public-header root |
|---|---|---|
| `api` | — (JVM-specific; the public Java API, a facade over `main`) | — (JVM-specific; native `src/include/main` and `src/include/c_api` are the closest surface) |
| `binder` | `src/binder` | `src/include/binder` |
| `catalog` | `src/catalog`; extension contracts also use `src/extension` | `src/include/catalog`; extension contracts also use `src/include/storage/storage_extension.h` |
| `codegen` | — (JVM-specific) | — (JVM-specific) |
| `common` | `src/common` | `src/include/common` |
| `expression` | `src/expression_evaluator` | `src/include/expression_evaluator` |
| `function` | `src/function`; extension contracts also use `src/extension` | `src/include/function` |
| `graph` | `src/graph` | `src/include/graph` |
| `main` | `src/main`; API contracts also correspond to `src/c_api` | `src/include/main`; API contracts also correspond to `src/include/c_api` |
| `optimizer` | `src/optimizer` | `src/include/optimizer` |
| `parser` | `src/parser`; generated grammar uses build-generated `antlr4` | `src/include/parser` |
| `planner` | `src/planner` | `src/include/planner` |
| `processor` | `src/processor` | `src/include/processor` |
| `python` | native repository-root `tools/python_api` | — (no native public-header layer) |
| `storage` | `src/storage` | `src/include/storage` |
| `s3` | — (JVM-specific; native reads local files only) | — (JVM-specific) |
| `webhdfs` | — (JVM-specific; native reads local files only) | — (JVM-specific) |
| `arrow` | — (JVM-specific; native links Arrow C++ in `src/common/arrow`) | — (JVM-specific) |
| `bolt` | — (JVM-specific; native has no Bolt server) | — (JVM-specific) |
| `tools` | native repository-root `tools` | — (no native public-header layer) |
| `transaction` | `src/transaction` (Java package `storage.transaction`) | `src/include/transaction` |

| Diagnostic ID | Java contract | Specific native `v0.22.1` counterpart | Notes |
|---|---|---|---|
| `LBJ-binder-binder` | `binder.Binder` | `src/binder/binder.cpp`, `src/binder/bind/bind_query.cpp`, `src/binder/bound_statement_rewriter.cpp` | single-part MATCH/RETURN binding of the benchmark subset |
| `LBJ-binder-binding-dependencies` | `binder.bound.BindingDependencies` | JVM prepared-statement dependency check | catalog version plus registry version |
| `LBJ-binder-bound-expression` | `binder.bound.BoundExpression` | `src/include/binder/expression` | sealed bound expressions with native unique names |
| `LBJ-binder-unbound-lambda-body` | `binder.bound.UnboundLambdaBody` | JVM-specific (native keeps the parsed lambda in its expression) | opaque parsed body of an unbound lambda; `binder.ParsedLambdaBody` is the only implementation |
| `LBJ-binder-bound-reading-clause` | `binder.bound.BoundReadingClause` | `src/include/binder/query/reading_clause/bound_reading_clause.h` | sealed reading-clause kinds with exhaustive dispatch |
| `LBJ-binder-bound-unwind-clause` | `binder.bound.BoundUnwindClause` | `src/binder/bind/read/bind_unwind.cpp` | list expression and element-typed alias |
| `LBJ-binder-bound-call-clause` | `binder.bound.BoundCallClause` | `src/binder/bind/read/bind_in_query_call.cpp`, `src/function/table` | table function rows computed at binding, output variables, predicate |
| `LBJ-binder-bound-match-clause` | `binder.bound.BoundMatchClause` | `src/include/binder/query/reading_clause/bound_match_clause.h` | query graph collection plus predicate |
| `LBJ-binder-bound-projection-body` | `binder.bound.BoundProjectionBody` | `src/include/binder/query/return_with_clause/bound_projection_body.h` | projection, grouping, aggregates, order, row counts |
| `LBJ-binder-bound-regular-query` | `binder.bound.BoundRegularQuery` | `src/include/binder/query/bound_regular_query.h` | bound QUERY statement |
| `LBJ-binder-bound-statement` | `binder.bound.BoundStatement` | `src/include/binder/bound_statement.h` | bound statement root |
| `LBJ-binder-bound-statement-result` | `binder.bound.BoundStatementResult` | `src/include/binder/bound_statement_result.h` | native column names, types, nullability |
| `LBJ-binder-bound-value` | `binder.bound.BoundValue` | `src/include/common/types/value/value.h` (`Value` of a literal) | typed constants without executable strings |
| `LBJ-binder-parameter-values` | `binder.bound.ParameterValues` | `parameterMap` of `src/include/main/prepared_statement.h` | parameter values of one bind or execution |
| `LBJ-binder-parameter-signature` | `binder.bound.ParameterSignature` | `canReuseCachedPlanWith` in `src/include/main/prepared_statement.h` | parameter names with their supplied types, the plan reuse key |
| `LBJ-binder-table-function` | `binder.spi.TableFunction` | `src/include/function/table/table_function.h` (catalog functions of `src/function/table/`) | a table function CALL binds, computed at binding |
| `LBJ-binder-table-function-call` | `binder.spi.TableFunctionCall` | `src/binder/bind/read/bind_in_query_call.cpp` | one CALL's arguments, catalog and value encoding |
| `LBJ-binder-table-function-registry` | `binder.TableFunctionRegistry` | JVM-specific | built-in and plugin table functions by name |
| `LBJ-binder-exception` | `binder.BinderException` | `src/include/common/exception/binder.h` | exact native message plus span |
| `LBJ-binder-constant-evaluator` | `binder.ConstantEvaluator` | `src/binder/expression_binder.cpp` | caller-supplied folding of list constants (`foldExpression`) |
| `LBJ-binder-constant-folder` | `binder.ConstantFolder` | `src/binder/expression_binder.cpp` | bind-time folding of scalar constants (`foldExpression`); also evaluates a literal cast to a property's type for a zone-map hint |
| `LBJ-binder-interval-constants` | `binder.IntervalConstants` | JVM-specific (change 052; native evaluates `TO_INTERVAL` at execution) | the value of a constant interval for planning, through the binder's folder |
| `LBJ-binder-normalized-query-part` | `binder.bound.NormalizedQueryPart` | `src/include/binder/query/normalized_query_part.h` | reading clauses, projection, and projection-body predicate |
| `LBJ-binder-normalized-single-query` | `binder.bound.NormalizedSingleQuery` | `src/include/binder/query/normalized_single_query.h` | query parts plus result |
| `LBJ-binder-query-graph` | `binder.bound.QueryGraph` | `src/include/binder/query/query_graph.h` | connected pattern graph |
| `LBJ-binder-path-semantic` | `binder.bound.PathSemantic` | `QueryRelTypeUtils::getPathSemantic` in `src/common/enums/query_rel_type.cpp` | walk, trail and acyclic as bound from the pattern keyword |
| `LBJ-binder-recursive-search` | `binder.bound.RecursiveSearch` | `QueryRelType` of `src/include/common/enums/query_rel_type.h` | variable-length or one of the four shortest-path kinds |
| `LBJ-binder-recursive-info` | `binder.bound.RecursiveInfo` | `RecursiveInfo` of `src/include/binder/expression/rel_expression.h` | bounds, semantic, comprehension node and relationship, split predicates, virtual length |
| `LBJ-binder-time-respecting-condition` | `binder.bound.TimeRespectingCondition` | — (no native counterpart; native enumerates paths and filters them) | recognized order, gap and window conjuncts of a path, or the decline reason |
| `LBJ-binder-query-graph-collection` | `binder.bound.QueryGraphCollection` | `src/include/binder/query/query_graph.h` (`QueryGraphCollection`) | connected components in native merge order |
| `LBJ-binder-recursive-path` | `binder.RecursivePath` | recursive pattern surface of `src/include/binder` | deferred: recursive path binding placeholder |
| `LBJ-binder-stale-binding` | `binder.StaleBindingException` | JVM prepared-statement dependency check | stale catalog or registry rejection |
| `LBJ-binder-unsupported-casts` | `binder.UnsupportedCasts` | `src/binder/expression_binder.cpp` (`forceCast`, `implicitCast`) | deferred: runtime casts |
| `LBJ-binder-unsupported-expressions` | `binder.UnsupportedExpressions` | `src/binder/bind_expression` boolean, null, and string operators | deferred: operators outside the subset, and subqueries in an OPTIONAL MATCH WHERE, a lambda or quantifier body, or an unprojected ORDER BY key |
| `LBJ-binder-unsupported-literals` | `binder.UnsupportedLiterals` | `src/binder/bind_expression/bind_literal_expression.cpp` | deferred: DOUBLE/INT128/UINT128 literals |
| `LBJ-binder-unsupported-patterns` | `binder.UnsupportedPatterns` | `src/binder/bind/bind_graph_pattern.cpp`, `src/binder/bind/read/bind_match.cpp` | deferred: non-reproducible pattern forms |
| `LBJ-binder-unsupported-types` | `binder.UnsupportedTypes` | `src/include/common/types/types.h` types outside the benchmark set | deferred: non-benchmark type operations |
| `LBJ-catalog-catalog` | `catalog.Catalog` | src/catalog/catalog.cpp, src/include/catalog/catalog.h | immutable decoded snapshot of the ten version-49 sets; no mutation semantics |
| `LBJ-catalog-ddl` | `catalog.internal.CatalogDdl` | native Catalog create/alter/drop surface | deferred: DDL mutation and entry version chains placeholder |
| `LBJ-catalog-entry` | `catalog.CatalogEntry` | `src/include/catalog/catalog_entry/catalog_entry.h` | catalog entry root |
| `LBJ-catalog-entry-id` | `catalog.CatalogEntryId` | `oid_t` in `src/include/common/types/types.h` | identifier wrapper; INVALID mirrors `UINT64_MAX` |
| `LBJ-catalog-entry-kind` | `catalog.CatalogEntryKind` | `src/include/catalog/catalog_entry/catalog_entry_type.h` | kind NAMES only; native numeric values are never assumed |
| `LBJ-catalog-entry-tags` | `catalog.internal.CatalogEntryTags` | src/include/catalog/catalog_entry/catalog_entry_type.h | fixture-established wire tag constants; unknown, never-serialized, and dummy tags fail deterministically |
| `LBJ-catalog-names` | `catalog.internal.CatalogNames` | `case_insensitive_map` comparator of `src/include/catalog/catalog_map.h` | one native name fold (ASCII A-Z) shared by duplicate validation, lookup, and reports |
| `LBJ-catalog-extension-types` | `catalog.internal.ExtensionTypes` | `src/extension`, `src/include/storage/storage_extension.h` | deferred: extension-provided types placeholder |
| `LBJ-catalog-logical-type-frame` | `catalog.LogicalTypeFrame` | LogicalType in src/include/common/types/types.h, src/common/types/types.cpp | version-49 type frames; benchmark types concrete, nested/UDT frames reject through stable placeholders |
| `LBJ-catalog-parsed-expression` | `catalog.ParsedExpression` | src/include/parser/expression/parsed_expression.h, src/parser/expression/parsed_expression.cpp | unevaluated default-expression frames, never evaluated |
| `LBJ-catalog-schema` | `catalog.CatalogSchema` | `src/include/catalog` | schema handling |
| `LBJ-catalog-snapshot` | `catalog.CatalogSnapshot` | `src/include/catalog/catalog.h` (one read transaction's catalog view) | decoded catalog paired with its durable identity |
| `LBJ-catalog-version` | `catalog.CatalogVersion` | `src/include/storage/storage_version_info.h` database ID plus consumed catalog bytes | identity checked by bound-statement dependencies |
| `LBJ-catalog-set` | `catalog.CatalogSet` | src/include/catalog/catalog_set.h, src/catalog/catalog_set.cpp | decoded set with next-OID, entries, and the internal boundary 2^63 |
| `LBJ-catalog-transactions` | `catalog.internal.CatalogTransactions` | native catalog transaction surface | deferred: catalog transactions placeholder |
| `LBJ-codegen-backend` | `codegen.CodegenBackend` | JVM-specific (no native counterpart) | the kernel emitter's backend: lowers mapped regions, emits plain Java fused stages as ClassFile API bytecode calling the kernel definition methods, defines them as hidden classes through the database's bounded single-flight stage cache, falls back to the build-time kernels with a recorded reason |
| `LBJ-codegen-compiled-stage` | `codegen.CompiledStage` | JVM-specific (no native counterpart) | generated class ABI: one plain Java row loop per region shape evaluating a batch over a borrowed StageFrame; owns no state or buffer |
| `LBJ-codegen-compiled-operator-stage` | `codegen.CompiledOperatorStage` | JVM-specific (no native counterpart) | generated operator stage ABI: one class per operator key schema running a phase of a hash, aggregate or top-k operator over a borrowed OperatorFrame; owns no state |
| `LBJ-codegen-options` | `codegen.CodegenOptions` | JVM-specific (no native counterpart) | interpreted (default), eager, and tiered modes, cache bound, source budget, compile timeout, verification |
| `LBJ-codegen-stage-constants` | `codegen.runtime.StageConstants` | JVM-specific (no native counterpart) | typed constant slots: literal values, UTF-8 constants, source references |
| `LBJ-codegen-stage-frame` | `codegen.runtime.StageFrame` | JVM-specific (no native counterpart) | per-worker batch frame: input segments, working masks, scratch, outputs, step results, the reused error sink, and the deferred first-error rows and failures |
| `LBJ-codegen-operator-frame` | `codegen.runtime.OperatorFrame` | JVM-specific (no native counterpart) | per-worker frame of a generated operator stage: key segments, tuple rows and the hash output |
| `LBJ-codegen-state-ops` | `codegen.runtime.StateOps` | JVM-specific (no native counterpart) | byte-offset loads and stores of aggregate state for generated updates |
| `LBJ-codegen-order-key-ops` | `codegen.runtime.OrderKeyOps` | JVM-specific (no native counterpart) | big-endian loads and stores of order-key records for generated top-k stages |
| `LBJ-codegen-stage-ir` | `codegen.StageIR` | JVM-specific (no native counterpart) | typed, validated SSA IR of one expression-stage region of a mapped pipeline |
| `LBJ-codegen-statement-stages` | `codegen.StatementStages` | JVM-specific (no native counterpart) | per-statement compilation state, one binding per execution, code generation explain report |
| `LBJ-codegen-vector-ops` | `codegen.runtime.VectorOps` | JVM-specific (no native counterpart) | little-endian value and bit-word access plus checked UTF-8 start and length reads |
| `LBJ-codegen-vector-flavors` | `codegen.runtime.VectorFlavors` | JVM-specific (no native counterpart) | Vector API compare-to-bitmask word of compiled filter stages (change 151.3) |
| `LBJ-codegen-verification-mismatch` | `codegen.CodegenVerificationException` | JVM-specific (no native counterpart) | verification mode: generated and scalar results of a batch disagreed |
| `LBJ-common-auxiliary-buffer` | `common.AuxiliaryBuffer` | auxiliary buffers of `src/include/common/vector/value_vector.h` | sealed UTF-8 cursor/data and named ID-component view roles; general nested children stay rejected |
| `LBJ-common-buffer-lease` | `common.BufferLease` | buffer ownership of `src/include/common/vector/value_vector.h` | retained bounded view with its own Arrow reference; requests through a closed lease fail, and the segment scope always closes before the last Arrow reference drops |
| `LBJ-common-compaction` | `common.Compaction` | JVM-specific (no native counterpart) | the explicit dense copy of selected rows, counted as COMPACT rows and bytes; never implicit |
| `LBJ-common-data-chunk-state` | `common.DataChunkState` | `src/include/common/data_chunk/data_chunk_state.h` | shared selection, count, capacity, flat/unflat and single-value domain state, and packed-slice attachment; publication validates the descriptor independently of the live selection |
| `LBJ-common-data-chunk-pool` | `common.DataChunkPool` | JVM-specific bounded pool over the batch lifecycle of `src/include/common/data_chunk/data_chunk.h` | per-worker/per-pipeline chunk slots: generation-guarded acquisition, deferred reset at reacquire, governor-admitted builds, retention-ceiling and published-slot discards, leak diagnostics at close |
| `LBJ-common-packed-child-slices` | `common.PackedChildSlices` | `PackedChildSlices` of `src/include/common/data_chunk/data_chunk_state.h` | synchronous batch descriptor over state-owned reusable buffers: ordered parent positions plus checked off-heap int64 prefix offsets; independent of the live selection; uninstalled by batch reset |
| `LBJ-common-packed-slice-writer` | `common.PackedSliceWriter` | JVM-specific (writer for the native packed-slice state) | validated per-batch publication into retained state buffers; no native allocation in steady state |
| `LBJ-common-int128-math` | `common.types.internal.Int128Math` | `src/include/common/int128_t.h` and `src/common/int128_t.cpp` | the one library of 128-bit word steps (checked add, subtract, multiply, divide, compare, powers of ten, decimal text, floating conversion) that the definitions, binder and storage share; allocation-free on the value path |
| `LBJ-common-interval-math` | `common.types.internal.IntervalMath` | `src/common/types/interval_t.cpp`, `src/common/types/date_t.cpp`, `src/common/types/timestamp_t.cpp` | the one library of INTERVAL word steps (normalized key, canonical spelling, checked arithmetic, DATE and TIMESTAMP steps); allocation-free on the value path |
| `LBJ-common-temporal-math` | `common.types.internal.TemporalMath` | `src/common/types/date_t.cpp`, `src/common/types/timestamp_t.cpp` | the one calendar library of the temporal functions |
| `LBJ-common-time-zones` | `common.types.internal.TimeZones` | none (native has no session zone) | session zone handles and allocation-free offsets |
| `LBJ-common-copy-reason` | `common.CopyReason` | JVM-specific (no native counterpart) | stable DECODE/COMPACT/INTEROP/SPILL/GROW attribution; unattributed copies are impossible |
| `LBJ-common-memory-governor` | `common.MemoryGovernor` | JVM-specific (native memory-limit analog) | hard byte limit admitted by compare-and-set on one outstanding total, then reserved from the database budget through its holder; reserves complete aligned targets before allocation; chooses the segment lifetime mode |
| `LBJ-common-memory-manager` | `common.MemoryManager` | `BufferManager`/`MemoryManager` budget of `src/include/storage/buffer_manager` | one lock-free database budget: named holders, per-pool accounting, eviction then bounded polling waits, status, leak report at close |
| `LBJ-common-shared-memory-budget` | `common.SharedMemoryBudget` | JVM-specific (native has one buffer manager per database and no process-level budget) | optional lock-free process-level bound over several database budgets; cross-member eviction for execution shortfalls |
| `LBJ-common-memory-planner` | `common.spill.MemoryPlanner` | JVM-specific (native spills only bulk-load node groups) | max-min fair grants of spillable consumers from measured bytes; denied reservations spill sealed runs on their own thread |
| `LBJ-common-query-memory-plan` | `common.spill.QueryMemoryPlan` | JVM-specific (no native counterpart) | one execution's consumers, pinned bytes, spill directory and spill hook |
| `LBJ-common-spill-hook` | `common.SpillHook` | JVM-specific (no native counterpart) | what a denied reservation calls to spill before it fails or waits |
| `LBJ-common-spill-options` | `common.spill.SpillOptions` | `spill_to_disk` setting of `src/include/main/settings.h` | spill directory and quota; off without a directory |
| `LBJ-common-spill-manager` | `common.spill.SpillManager` | `Spiller` of `src/include/storage/buffer_manager` (node groups only) | locked per-database spill root, stale-directory cleanup, quota and usable-space checks |
| `LBJ-common-spill-directory` | `common.spill.SpillDirectory` | JVM-specific (no native counterpart) | per-execution spill files with engine-chosen names, removed on every path |
| `LBJ-common-spill-writer` | `common.spill.SpillWriter` | JVM-specific (native writes raw column chunks) | Arrow IPC spill files from the runs' own segments with checksums |
| `LBJ-common-spill-reader` | `common.spill.SpillReader` | JVM-specific (no native counterpart) | validated read-back into governed spillable owners |
| `LBJ-common-spill-file` | `common.spill.SpillFile` | JVM-specific (no native counterpart) | descriptor of a finished spill file; delete returns its space once |
| `LBJ-common-spill-batch` | `common.spill.SpillBatch` | JVM-specific (no native counterpart) | a batch as IPC field nodes and borrowed buffers |
| `LBJ-common-spill-schema` | `common.spill.SpillSchema` | JVM-specific (no native counterpart) | a spill file's schema built in spill physical forms |
| `LBJ-common-spill-vectors` | `common.spill.SpillVectors` | JVM-specific (no native counterpart) | value trees as spill field nodes and buffers, and their restore |
| `LBJ-common-spill-exception` | `common.spill.SpillException` | JVM-specific (no native counterpart) | managed spill failure, LBJ-processor-spill-failed at query level |
| `LBJ-common-invalid-spill-options-exception` | `common.spill.InvalidSpillOptionsException` | JVM-specific (no native counterpart) | unusable spill directory at open |
| `LBJ-common-spillable-consumer` | `common.spill.SpillableConsumer` | JVM-specific (no native counterpart) | spillable operator state under a fair grant; never waits |
| `LBJ-common-spillable-run` | `common.spill.SpillableRun` | JVM-specific (no native counterpart) | sealed run claimed by compare-and-set; pinned runs are never spilled |
| `LBJ-common-memory-pool` | `common.MemoryPool` | JVM-specific (pool split of the native buffer-manager budget) | stable PAGE_CACHE/EXECUTION/CLIENT_RESULTS/DERIVED codes; evictable pools capped at their share |
| `LBJ-common-memory-evictor` | `common.MemoryEvictor` | eviction of `src/include/storage/buffer_manager` | non-blocking release of unpinned evictable-pool memory on request |
| `LBJ-common-memory-status` | `common.MemoryStatus` | JVM-specific (no native counterpart) | immutable budget, pool, and holder snapshot taken without blocking |
| `LBJ-common-data-chunk` | `common.DataChunk` | `src/include/common/data_chunk/data_chunk.h` | one batch over one row/factorization domain |
| `LBJ-common-format-exception` | `common.FormatException` | deserialization failure paths of `src/common/serializer` | one stable invalid-format diagnostic for truncated, oversized, or mistyped input |
| `LBJ-common-format-reader` | `common.FormatReader` | `src/include/common/serializer/serializer.h`, `src/include/common/serializer/deserializer.h` | bounded little-endian cursor over the confirmed v0.22.1 primitive encodings |
| `LBJ-common-internal-id` | `common.InternalId` | `src/include/common/types/types.h` (`internalID_t`), `src/include/common/types/internal_id_util.h` | logical `(tableId, offset)`, native AoS bytes `(offset, tableId)` |
| `LBJ-common-int128` | `common.Int128` | `src/include/common/types/int128_t.h` | system representation: little-endian uint64 low, then int64 high |
| `LBJ-common-memory-leak-exception` | `common.MemoryLeakException` | JVM-specific (no native counterpart) | names the scope and escaped allocation identifiers after deterministic cleanup |
| `LBJ-common-memory-limit-exceeded-exception` | `common.MemoryLimitExceededException` | JVM-specific (no native counterpart) | typed hard-limit denial from `MemoryGovernor.reserve`; no governor state changes |
| `LBJ-common-memory-budget-exceeded-exception` | `common.MemoryBudgetExceededException` | JVM-specific (native buffer-manager out-of-memory analog) | managed budget denial naming pool, bytes, budget, free bytes, wait, and holders; a memory limit denial |
| `LBJ-common-memory-budget-leak-exception` | `common.MemoryBudgetLeakException` | JVM-specific (no native counterpart) | holders still holding budget bytes when the database closed |
| `LBJ-common-publication-retain` | `common.PublicationRetain` | JVM-specific (no native counterpart) | the one sanctioned publication retain; its buffer addresses reach only the Arrow C Data producer, closed exactly once |
| `LBJ-common-native-buffer` | `common.NativeBuffer` | JVM-specific (native buffers are `std::unique_ptr<uint8_t[]>` in `src/include/common/vector/auxiliary_buffer.h`) | reference-counted 64-byte aligned native bytes from the engine's FFM allocator |
| `LBJ-common-native-allocator` | `common.NativeAllocator` | `MemoryManager` allocation in `src/include/storage/buffer_manager/memory_manager.h` | aligned_alloc/free through FFM downcalls with 64-byte alignment and byte counters |
| `LBJ-common-arrow-c-data` | `common.ArrowCData` | `ArrowConverter` in `src/include/common/arrow/arrow_converter.h` | Arrow C Data producer through FFM: schema, array and stream structs, release callbacks as upcalls |
| `LBJ-common-memory-metrics` | `common.MemoryMetrics` | JVM-specific (no native counterpart) | thread-safe instrumentation; snapshots exact after bounded joins |
| `LBJ-common-memory-owner` | `common.MemoryOwner` | `BufferPool`/`BaseBuffer` ownership of `src/include/common/vector/value_vector.h` | one owner per allocation; idempotent close; physical release at the final lease close, or at region close for an execution-region or result-stream member |
| `LBJ-common-memory-purpose` | `common.MemoryPurpose` | JVM-specific (no native counterpart) | stable allocation-purpose codes |
| `LBJ-common-memory-scope` | `common.MemoryScope` | query/worker/result lifetimes of `src/include/main` and `src/include/processor` | reverse-order cleanup, RESULT transfer, leak diagnostics |
| `LBJ-common-memory-sizes` | `common.MemorySizes` | JVM-specific (no native counterpart) | checked add/multiply/alignment sizing |
| `LBJ-common-segment-lifetime-mode` | `common.SegmentLifetimeMode` | JVM-specific (no native counterpart) | OWNER: one shared arena per owner; CHECKED_LEASE: one arena per lease for tests; EXECUTION_REGION: one shared arena per execution, buffers are slices of region chunks |
| `LBJ-common-execution-region` | `common.ExecutionRegion` | JVM-specific (no native counterpart) | one shared arena per execution; buffers are slices of per-thread region chunks, released at execution end after the arena closes |
| `LBJ-common-result-stream-region` | `common.ResultStreamRegion` | JVM-specific (no native counterpart) | one shared arena per client-result stream epoch; batch and export buffers are publishable slices, marked closed on release; an epoch closes at the retention cap with its last member, the current one with the result's holder |
| `LBJ-common-spill-unit` | `common.SpillUnit` | JVM-specific (no native counterpart) | one shared arena per spill-unit scope (one spillable run) of an execution region; members are buffers of their own, marked closed on release; the unit returns its bytes when its scope has closed and its last member is released, before the execution ends |
| `LBJ-common-region-fallback` | `common.RegionFallback` | JVM-specific (no native counterpart) | why an execution-region or result-stream allocation used an owner arena: size, cap (a grown replacement that would pass it), or a chunk over the query's or result's limit |
| `LBJ-common-arena-reason` | `common.ArenaReason` | JVM-specific (no native counterpart) | why a shared FFM arena was opened: execution region, region exclusion by reason, adopted buffer, owner-mode first or grown allocation, or checked lease; the key of the memory status arena census |
| `LBJ-common-selection-cursor` | `common.SelectionCursor` | JVM-specific (iteration over native `SelectionVector` forms) | reusable amortized constant-time iteration without allocation |
| `LBJ-common-selection-writer` | `common.SelectionWriter` | in-place selection refinement of native filter operators | double-buffered state scratch; validated INDEXED/BITMASK publication, tail bits cleared, prior selection kept on failure |
| `LBJ-common-vector-view` | `common.VectorView` | JVM-specific (batch-level view of `value_vector.h` buffers) | per-batch validated segments and may-have-nulls flag; unchecked typed row helpers; borrow-only |
| `LBJ-common-worker-memory-credit` | `common.WorkerMemoryCredit` | JVM-specific (no native counterpart) | bounded per-worker admission credit; returned at worker scope close and before a denial |
| `LBJ-common-native-layouts` | `common.compat.ser.NativeLayouts` | JVM-specific (native reads host-order values) | shared little-endian unaligned value layouts derived from the contract byte order |
| `LBJ-common-native-uuid` | `common.NativeUuid` | `src/common/types/uuid.cpp` | int128 storage with the sign-bit-flipped 8-4-4-4-12 rendering |
| `LBJ-common-placeholder` | `common.Placeholder` | JVM-specific (no native counterpart) | side-effect-free rejection helper |
| `LBJ-common-scope-role` | `common.ScopeRole` | JVM-specific (no native counterpart) | stable QUERY/WORKER/POOL/SINK/PAGE_PIN/RESULT role codes |
| `LBJ-common-pooled-batch` | `common.PooledBatch` | JVM-specific (no native counterpart) | generation-guarded borrow handle of one pooled chunk slot; markPublished discards the slot at close and a double return is rejected |
| `LBJ-common-selection-form` | `common.SelectionForm` | `src/include/common/data_chunk/sel_vector.h` (selection representation) | explicit stable ALL/INDEXED/BITMASK codes replacing native STATIC/DYNAMIC representation checks |
| `LBJ-common-selection-vector` | `common.SelectionVector` | `src/include/common/data_chunk/sel_vector.h` | ordered ALL/INDEXED/BITMASK selections over off-heap metadata; conversions never touch vector bytes |
| `LBJ-common-serialized-logical-type` | `common.compat.ser.SerializedLogicalType` | LogicalType::serialize identity in src/common/types/types.cpp | one shared serialized-type vocabulary for WAL and catalog readers (moved from storage.wal in stage 06) |
| `LBJ-common-stable-code` | `common.StableCode` | JVM-specific (no native counterpart) | explicit stable identity; never ordinals |
| `LBJ-common-stable-codes` | `common.StableCodes` | JVM-specific (no native counterpart) | declaration-order-independent lookup |
| `LBJ-common-platform-support` | `common.PlatformSupport` | JVM-specific (native platform assumptions are compile-time) | runtime gate: little-endian x86-64 Linux/POSIX before any native file access |
| `LBJ-common-logical-type` | `common.types.LogicalType` | `src/include/common/types/types.h` (`LogicalType` without extra type info) | benchmark expression types; serialized identities map, nested/decimal/UDT rejected |
| `LBJ-common-logical-type-utils` | `common.types.internal.LogicalTypeUtils` | `src/common/types/types.cpp` (`LogicalTypeUtils`) | by-code lookups, diagnostic names, nested/numerical predicates, valid-type order |
| `LBJ-common-unsupported-format-exception` | `common.UnsupportedFormatException` | `validateStorageVersion` in `src/storage/database_header.cpp` | stable diagnostic for well-formed input outside the supported version-49 format |
| `LBJ-common-unsupported-platform-exception` | `common.UnsupportedPlatformException` | JVM-specific | stable diagnostic naming the unmet platform requirement |
| `LBJ-common-state-ownership` | `common.StateOwnership` | JVM-specific (no native counterpart) | ownership classification vocabulary |
| `LBJ-common-support-entry` | `common.SupportEntry` | JVM-specific (no native counterpart) | per-contract metadata record |
| `LBJ-common-support-registry` | `common.SupportRegistry` | JVM-specific (no native counterpart) | validated entry aggregation |
| `LBJ-common-support-status` | `common.contract.SupportStatus` | JVM-specific (no native counterpart) | support metadata vocabulary |
| `LBJ-common-native-format` | `common.contract.NativeFormat` | `src/include/storage/storage_version_info.h`, `src/storage/database_header.cpp`, `cmake/templates/system_config.h.in`, `src/include/common/types/types.h` (invalid sentinels), `src/include/common/null_mask.h`, `src/include/function/hash/hash_functions.h`, `src/include/storage/compression/compression.h` (`CompressionType`), `src/include/storage/index/index.h` | human-owned format table: version, magic, geometry, sentinels, platform, polarity, hash constants, codec, index type, and capability level tables |
| `LBJ-common-limits` | `common.contract.Limits` | `DEFAULT_VECTOR_CAPACITY` of `cmake/templates/system_config.h.in`, `BufferPoolConstants` of `src/include/common/constants.h`; otherwise JVM-specific | human-owned engine limits: vector capacity, memory limits, pool shares, timeouts |
| `LBJ-common-types` | `common.contract.Types` | `src/include/common/types/types.h` (`LogicalTypeID`, `PhysicalTypeID`), `src/common/types/types.cpp` (`getFixedTypeSize`), `src/common/arrow/arrow_converter.cpp` (`setArrowFormat`) | human-owned type tables: native codes, names, physical mapping, widths, Arrow formats, support classes |
| `LBJ-common-unsupported-feature-exception` | `common.UnsupportedFeatureException` | `src/include/common/exception` | one stable error type replaces the native exception taxonomy for unsupported paths |
| `LBJ-common-validity` | `common.Validity` | null-mask handling of `src/include/common/vector/value_vector.h` | Arrow-polarity LSB-first utility; native null bits invert exactly once at import |
| `LBJ-common-scratch-buffers` | `common.ScratchBuffers` | JVM-specific: native allocations are owned by the buffer manager in native | governed native scratch owners for storage page frames and decode scratch |
| `LBJ-common-heap-scratch` | `common.HeapScratch` | JVM-specific: native operator states size their scratch per call | growth rule of worker-local heap scratch sized to the rows served, capped at the batch capacity |
| `LBJ-common-value-vector` | `common.ValueVector` | `src/include/common/vector/value_vector.h` | buffer-view role of the single runtime hierarchy; fixed-width/Boolean/UTF-8/internal-ID layouts and nested list/fixed-list/struct/dense-union vectors with ordered child vectors over Arrow-compatible buffers |
| `LBJ-common-writable-region` | `common.WritableRegion` | JVM-specific (no native counterpart) | checked single-writer token over one vector window; disjoint write ranges must be declared explicitly |
| `LBJ-common-vector-layout` | `common.VectorLayout` | physical value-vector layouts of `src/include/common/types.h` and `src/include/common/vector` | validated physical-form metadata, including nested forms with complete child metadata, and explicit unsupported extension forms |
| `LBJ-common-nested-vectors` | `common.NestedVectors` | nested physical value vectors of `src/include/common/vector` | structural execution layouts of complete LIST, ARRAY, STRUCT, MAP and UNION types and the stable rejection of graph, extension and unsupported layouts before allocation |
| `LBJ-common-type-admission` | `common.types.internal.TypeAdmission` | JVM-specific (native admits by type ID) | per-schema query and storage admission of LIST/ARRAY descendants |
| `LBJ-common-nested-publication` | `common.NestedPublication` | `ArrowConverter` in `src/include/common/arrow/arrow_converter.h` (nested children) | transactional zero-copy publication retains of a canonical vector tree in Arrow preorder and C Data buffer order |
| `LBJ-expression-evaluator` | `expression.ExpressionEvaluator` | `src/include/expression_evaluator/expression_evaluator.h`, `literal_evaluator.h`, `reference_evaluator.h`, `function_evaluator.h` | renamed layer: scalar vector evaluator oracle; literal, reference, and function families with package-private per-family kernels |
| `LBJ-expression-evaluators` | `expression.ExpressionEvaluators` | `ExpressionMapper::getEvaluator` in `src/processor/map/expression_mapper.cpp`, `ExpressionEvaluator::init` | worker-local evaluator trees from shared descriptions; replaces native `clone()` |
| `LBJ-expression-description` | `expression.ExpressionDescription` | JVM-specific: native evaluators hold binder expressions | immutable binder-free description layer below the binder edge |
| `LBJ-expression-execution-parameters` | `expression.ExecutionParameters` | parameter values read by `LiteralExpressionEvaluator` in `src/processor/expression_evaluator/literal_evaluator.cpp` | one execution's parameter values by index |
| `LBJ-expression-data-pos` | `expression.DataPos` | `src/include/processor/data_pos.h` | input chunk and vector position |
| `LBJ-expression-source-ref` | `expression.SourceRef` | JVM-specific (no native counterpart) | expression span and rendering captured at mapping for error context |
| `LBJ-expression-evaluator-family` | `expression.EvaluatorFamily` | `EvaluatorType` in `src/include/expression_evaluator/expression_evaluator.h` | native evaluator family codes |
| `LBJ-expression-evaluation-exception` | `expression.ExpressionEvaluationException` | `src/include/common/exception/conversion.h` raised by evaluation | first error of a batch with native text, span, and row |
| `LBJ-expression-case` | `expression.CaseExpressionEvaluator` | `src/include/expression_evaluator/case_evaluator.h` | each branch evaluated only over its own rows (recorded divergence from native) |
| `LBJ-expression-path` | `expression.PathExpressionEvaluator` | `src/include/expression_evaluator/path_evaluator.h` | deferred: path evaluator placeholder |
| `LBJ-expression-node-rel` | `expression.PatternExpressionEvaluator` | `src/include/expression_evaluator/pattern_evaluator.h` | directed node and relationship values assembled through PATTERN_PACK, null where `_ID` is null |
| `LBJ-expression-lambda-param` | `expression.LambdaParamEvaluator` | `src/include/expression_evaluator/lambda_evaluator.h` | lambda variable over its list lambda's element vector |
| `LBJ-expression-list-lambda` | `expression.ListLambdaEvaluator` | `src/include/expression_evaluator/lambda_evaluator.h` | LIST_TRANSFORM and LIST_FILTER over bounded child batches |
| `LBJ-function-arbitrary-user-functions` | `function.ArbitraryUserFunctions` | JVM-specific deferral (no native counterpart) | deferred: arbitrary UDF registration placeholder |
| `LBJ-function-cast-rules` | `function.CastRules` | `src/function/built_in_function_utils.cpp` (`getCastCost`), `src/common/types/types.cpp` (`tryGetMaxLogicalType`), `src/function/vector_cast_functions.cpp` (`hasImplicitCast`) | native implicit-cast costs and type combination |
| `LBJ-function-nested-fields` | `function.NestedFields` | `src/common/types/types.cpp` (`StructTypeInfo::getStructFieldIdx`) | native struct and union field lookup by case-insensitive name |
| `LBJ-function-conversion-exception` | `function.scalar.FunctionConversionException` | `src/include/common/exception/conversion.h` | native conversion failure text |
| `LBJ-function-date-parser` | `function.scalar.DateParser` | `src/common/types/date_t.cpp` (`Date::fromCString`, `toString`) | native date parsing and rendering |
| `LBJ-function-timestamp-text` | `function.scalar.TimestampText` | `src/common/types/timestamp_t.cpp` (`Timestamp::fromCStringLocal`, `tryConvertTimestamp`), `src/common/type_utils.cpp` (`TypeUtils::toString`) | native timestamp parsing and rendering |
| `LBJ-function-interval-text` | `function.scalar.IntervalText` | `src/common/types/interval_t.cpp` (`Interval::fromCString`), `src/include/common/types/cast_helpers.h` (`IntervalToStringCast`) | native interval parsing and rendering |
| `LBJ-function-datetime-pattern` | `function.scalar.DatetimePattern` | none (Spark 4.0.1 patterns) | datetime pattern formatting and parsing |
| `LBJ-function-timestamp-scalars` | `function.scalar.TimestampScalars` | `src/include/function/cast/functions/cast_functions.h` (`CastDateToTimestamp`, `CastToDate`, `CastBetweenTimestamp`) | temporal casts of one constant for bind-time folding |
| `LBJ-function-integer-scalars` | `function.scalar.IntegerScalars` | `src/include/function/arithmetic/` (`Add`, `Subtract`, `Multiply`, `Divide`, `Modulo`, `Negate`), `src/include/function/cast/functions/numeric_cast.h` | checked integer operations of every width for constant folding |
| `LBJ-function-integer-ranges` | `function.IntegerRanges` | `src/include/function/cast/functions/numeric_limits.h` | minimum, maximum and signedness of every integer width |
| `LBJ-function-floating-scalars` | `function.scalar.FloatingScalars` | `src/include/function/arithmetic/`, `src/include/function/cast/functions/numeric_cast.h`, `src/common/types/int128_t.cpp` (`CastInt128ToFloating`) | floating operations, casts and `INT128` constants to floating types for constant folding |
| `LBJ-function-floating-math` | `function.scalar.FloatingMath` | `src/include/function/arithmetic/modulo.h` (`fmod`), `src/include/function/arithmetic/arithmetic_functions.h` (`pow`) | native `fmod` and `pow` with their NaN results |
| `LBJ-function-floating-text` | `function.scalar.FloatingText` | `src/include/common/type_utils.h` (`std::to_string`) | native `%f` text of floating values |
| `LBJ-function-descriptor` | `function.model.FunctionDescriptor` | `src/include/catalog/catalog_entry/function_catalog_entry.h` with its `function_set` | upper-cased name, kind, native-ordered overloads, matching |
| `LBJ-function-rewrite-function-set` | `function.RewriteFunctionSet` | `src/include/function/rewrite_function.h` (`RewriteFunction::getFunctionSet`) | upper-cased name and native-ordered parameter-type lists with matching and mismatch messages; rewrite functions have no return type and no kernel |
| `LBJ-function-determinism` | `function.model.Determinism` | JVM function metadata | deterministic or not |
| `LBJ-function-error-behavior` | `function.model.ErrorBehavior` | JVM function metadata | errors a well-typed evaluation can raise |
| `LBJ-function-mismatch-exception` | `function.FunctionMismatchException` | `src/function/built_in_function_utils.cpp` (`getFunctionMatchFailureMsg`) | exact native argument-mismatch text |
| `LBJ-function-null-rule` | `function.model.NullRule` | JVM function metadata (native `needToHandleNulls` and null-operator semantics) | result nullability rule |
| `LBJ-function-overload` | `function.model.FunctionOverload` | `src/include/function/function.h` (`ScalarFunction`), `src/include/function/aggregate_function.h` | one overload with semantic, effect, and code-generation metadata |
| `LBJ-function-registry` | `function.FunctionRegistry` | `src/function/function_collection.cpp` | benchmark built-ins plus the native name list |
| `LBJ-function-library` | `function.spi.FunctionLibrary` | JVM-specific (native registers built-ins in `src/function/built_in_function_utils.cpp`) | a named, versioned set of function descriptors; built-ins first, plugins after |
| `LBJ-function-built-in-functions` | `function.BuiltInFunctions` | `src/function/built_in_function_utils.cpp` | the built-in functions as the first library |
| `LBJ-function-scalar-definition` | `function.spi.ScalarDefinition` | JVM-specific | a plugin overload's per-value definition, a method handle over primitive carriers |
| `LBJ-function-aggregate-definition` | `function.spi.AggregateDefinition` | JVM-specific (native `AggregateFunction` initialize/update/combine/finalize of `src/include/function/aggregate_function.h`) | a plugin aggregate's state definitions over a fixed-width state |
| `LBJ-function-plugin-handles` | `function.PluginHandles` | JVM-specific | plugin values as long bits in the vector layouts |
| `LBJ-function-implementation` | `function.model.FunctionImplementation` | JVM-specific | a built-in scalar implementation or a plugin definition |
| `LBJ-function-scalar-functions` | `function.scalar.ScalarFunctions` | `src/include/function/comparison/comparison_functions.h`, `src/include/function/boolean/boolean_functions.h`, `src/include/function/string/functions/contains_function.h` | per-value benchmark semantics |
| `LBJ-function-scalar-implementation` | `function.model.ScalarImplementation` | JVM function metadata | per-value implementation identity |
| `LBJ-function-side-effect` | `function.model.SideEffect` | JVM function metadata | observable side effects |
| `LBJ-function-kernel-descriptor` | `function.KernelDescriptor` | JVM code-generation metadata over native `src/include/function` kernels | versioned per-kernel execution facts: per-value definition, fusion reason, kernel version and ABI |
| `LBJ-function-kernel-method` | `function.KernelMethod` | JVM code-generation metadata | the owner and method of a per-value definition, with NONE for a descriptor without one |
| `LBJ-function-kernel-constant` | `function.KernelConstant` | constant arguments of `src/include/function/arithmetic/` and `src/include/function/cast/functions/cast_decimal.h` decimal operators | the named `long` constants a decimal kernel takes after its operands (precision bound, rescaling factor, their words, source scale), computed from the bound types |
| `LBJ-function-decimal-text` | `function.scalar.DecimalText` | `DecimalType::toString` of `src/common/types/types.cpp` | the `DECIMAL(p, s)` type name inside native's decimal messages, recovered from a kernel's constants |
| `LBJ-function-exact-scalars` | `function.scalar.ExactScalars` | JVM-specific constant folding over the decimal and 128-bit definitions | binder folding of exact numeric casts, arithmetic, negation and comparisons through the same per-value definitions the kernels inline |
| `LBJ-function-kernel-descriptors` | `function.KernelDescriptors` | JVM code-generation metadata | fixed descriptor table of every implemented kernel |
| `LBJ-function-vector-hash-functions` | `function.hash.VectorHashFunctions` | `src/function/vector_hash_functions.cpp`, `src/include/function/hash/hash_functions.h` | native key hashing and combining |
| `LBJ-function-vector-key-equality` | `function.hash.VectorKeyEquality` | key equality of `src/processor/operator/aggregate/aggregate_hash_table.cpp` and `src/processor/result/base_hash_table.cpp` | native key equality at position pairs |
| `LBJ-function-key-hash` | `function.kernel.HashDefinitions` | `Hash` and `CombineHash` in `src/include/function/hash/hash_functions.h` | the one scalar key hash, one method per native overload |
| `LBJ-function-key-equality` | `function.kernel.ComparisonDefinitions` | `Equals` in `src/include/function/comparison/comparison_functions.h` | the one scalar key equality on valid values |
| `LBJ-function-count-inputs` | `function.aggregate.CountInputs` | `src/function/aggregate/count.cpp`, `count_star.cpp` | COUNT and COUNT_STAR batch inputs; state stays with the sink |
| `LBJ-function-aggregate-kind` | `function.aggregate.AggregateKind` | `src/include/function/aggregate_function.h` | the implemented aggregate functions |
| `LBJ-function-aggregate-function` | `function.aggregate.AggregateFunction` | `src/include/function/aggregate/count.h`, `count_star.h`, `sum.h`, `avg.h`, `min_max.h` | Arrow-layout state columns and the update, combine, and finalize kernels; native keeps one state struct per entry |
| `LBJ-function-aggregate-entries` | `function.aggregate.AggregateEntries` | JVM batch addressing of `AggregateState` pointers | where each entry's state lives for one batch |
| `LBJ-function-byte-store` | `function.aggregate.ByteStore` | `src/include/common/in_mem_overflow_buffer.h` | out-of-line MIN/MAX string state as Utf8View data buffers |
| `LBJ-function-exact-average` | `function.aggregate.ExactAverage` | `AvgState::finalize` in `src/include/function/aggregate/avg.h` | integer AVG as the exact quotient rounded once, replacing native's x87 long double path |
| `LBJ-function-aggregate-overflow-exception` | `function.aggregate.AggregateOverflowException` | `Int128_t::Add` in `src/common/types/int128_t.cpp` | aggregate results outside their range |
| `LBJ-function-table-functions` | `function.TableFunctions` | `src/include/function/table/table_function.h` | deferred: table function placeholder |
| `LBJ-function-unsupported-builtin` | `function.UnsupportedBuiltin` | `src/function/function_collection.cpp` entries Ladybug4j does not implement | deferred: natively known built-in placeholder |
| `LBJ-function-vector-capability` | `function.model.VectorCapability` | JVM code-generation metadata | vector execution form |
| `LBJ-function-extension-functions` | `function.ExtensionFunctions` | `src/extension` | deferred: loadable extension functions placeholder |
| `LBJ-function-kind` | `function.model.FunctionKind` | `src/include/function/function.h`, `src/include/function/aggregate_function.h` | scalar/aggregate/table kinds |
| `LBJ-function-byte-string-view` | `function.string.ByteStringView` | `src/include/common/types/types.h` (`string_t`) | retained bounded byte view |
| `LBJ-function-dictionary-string-filter` | `function.string.DictionaryStringFilter` | `src/function/string` | one predicate evaluation per readable dictionary entry |
| `LBJ-function-string-kernel-metrics` | `function.string.StringKernelMetrics` | JVM execution diagnostics | deterministic dictionary work counters |
| `LBJ-function-string-kernels` | `function.string.StringKernels` | `src/include/function/hash/hash_functions.h`, `src/function/string` | v0.22.1 scalar byte equality, length, contains, and hash |
| `LBJ-function-blob-uuid-text` | `function.string.BlobUuidText` | `src/common/types/blob.cpp`, `src/common/types/uuid.cpp` | BLOB and UUID text forms and parsers |
| `LBJ-function-regex-functions` | `function.string.RegexFunctions` | `src/function/string/regex_full_match_function.cpp`, `src/function/string/regex_replace_function.cpp`, `src/include/function/string/functions/` | regex functions over the vendored RE2/J standing for `third_party/re2` |
| `LBJ-function-list-constant` | `function.model.ListConstant` | `src/c_api/value.cpp` (`lbug_value_create_list`) | list query parameter values typed as native types them |
| `LBJ-function-ascii-case` | `function.string.AsciiCase` | `src/function/string` (`tolower`/`toupper` in the C locale) | ASCII case mapping by byte and by word |
| `LBJ-function-text-functions` | `function.string.TextFunctions` | `src/function/vector_string_functions.cpp`, `src/function/string`, `src/include/function/string/functions` | v0.22.1 case, trim, pad, repeat, replace, split part, and grapheme functions over byte ranges |
| `LBJ-function-unsupported-string-operations` | `function.string.UnsupportedStringOperations` | deferred native string functions | regex, variable-arity, list-output, and collation placeholder |
| `LBJ-function-utf8-constant` | `function.model.Utf8Constant` | JVM parser/plan constant | immutable encoded literal with native hash |
| `LBJ-function-utf8-constant-pool` | `function.model.Utf8ConstantPool` | JVM parser/plan constant pool | one encoding per distinct literal |
| `LBJ-function-utf8proc-tables` | `function.string.Utf8procTables` | `third_party/utf8proc` (utf8proc 2.4.0) | generated case and grapheme boundary tables, Unicode 12.1.0 |
| `LBJ-graph-recursive-graph` | `graph.RecursiveGraph` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-recursive-run` | `graph.RecursiveRun` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-activation` | `graph.Activation` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-slot-source` | `graph.SlotSource` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-slot-combine` | `graph.SlotCombine` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-level-executor` | `graph.LevelExecutor` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-level-job` | `graph.LevelJob` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-iteration-control` | `graph.IterationControl` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-edge-step` | `graph.EdgeStep` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-level-sink` | `graph.LevelSink` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-frontier-view` | `graph.FrontierView` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-frontier-runtime` | `graph.FrontierRuntime` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-graph-time-respecting-search` | `graph.TimeRespectingSearch` | — (no native counterpart; native enumerates paths and filters them) | state-carrying walk search of time-respecting patterns |
| `LBJ-graph-path-semantic` | `graph.PathSemantic` | `PathSemantic` in `src/include/common/enums/path_semantic.h` | walk, trail and acyclic kinds used by variable-length patterns |
| `LBJ-graph-weighted-shortest-search` | `graph.WeightedShortestSearch` | `src/function/gds/wsp_paths.cpp`, `src/function/gds/awsp_paths.cpp` | exact lowest-cost search within the hop bound, per-level states with parent records |
| `LBJ-graph-bidirectional-shortest-search` | `graph.BidirectionalShortestSearch` | — (no native counterpart; native searches from the source only) | single-pair first-visit search from both ends, meeting at the first shared level |
| `LBJ-graph-path-enumerator` | `graph.PathEnumerator` | `PathsOutputWriter::dfsSlow` in `src/function/gds/output_writer.cpp`, parent records of `src/function/gds/bfs_graph.cpp` | path enumeration with native output checks and deterministic ACYCLIC self-loop handling |
| `LBJ-graph-edge-step-factory` | `graph.EdgeStepFactory` | edge-compute hook of `src/function/gds/rec_joins.cpp` | one predicate edge step per relationship step |
| `LBJ-graph-multiplicity-overflow` | `graph.MultiplicityOverflow` | `src/include/function/gds/gds_frontier.h`, `src/include/function/gds/frontier_morsel.h`, `src/include/function/gds/gds_utils.h` | used by variable-length patterns |
| `LBJ-api-connection` | `api.Connection` | JVM-specific (native `src/include/main/connection.h` is the closest surface) | public Java connection facade |
| `LBJ-api-database` | `api.Database` | JVM-specific (native `src/include/main/database.h` is the closest surface) | public Java database facade with startup validation |
| `LBJ-api-database-options` | `api.DatabaseOptions` | JVM-specific (native `src/include/main/db_config.h` is the closest surface) | string-keyed open options checked by the client's option code |
| `LBJ-api-shared-memory-budget` | `api.SharedMemoryBudget` | JVM-specific (no native counterpart) | a memory budget several databases of one process share through their options |
| `LBJ-api-prepared-statement` | `api.PreparedStatement` | JVM-specific (native `src/include/main/prepared_statement.h` is the closest surface) | public Java prepared statement facade |
| `LBJ-api-query-parameters` | `api.QueryParameters` | JVM-specific | public Java parameter values over the engine's typed values |
| `LBJ-api-query-result` | `api.QueryResult` | JVM-specific (native `src/include/main/query_result.h` is the closest surface) | column names and types, one Arrow reader over the C stream export |
| `LBJ-arrow-results` | `arrow.ArrowResults` | none; native results are read through `QueryResult::getArrowSchema`/`getNextArrowChunk` in `src/include/main/query_result.h` | optional Arrow Java reader that imports the engine's Arrow C stream export |
| `LBJ-bolt-result-format` | `bolt.BoltResultFormat` | none; native has no Bolt server | optional result format of framed Bolt RECORD messages |
| `LBJ-bolt-connection` | `bolt.BoltConnection` | none; native has no Bolt server | optional Bolt 5.0-5.4 session over host-provided streams |
| `LBJ-bolt-authenticator` | `bolt.BoltAuthenticator` | none; native has no Bolt server | the host's check of a Bolt authentication token |
| `LBJ-bolt-column-type` | `bolt.BoltColumnType` | none; native has no Bolt server | deferred: Bolt values for UINT64, INT128, UINT128, DECIMAL and non-string-keyed MAP columns |
| `LBJ-main-arrow-export` | `main.client.ArrowExport` | `ArrowConverter` in `src/include/common/arrow/arrow_converter.h`; `QueryResult::getArrowSchema`/`getNextArrowChunk` in `src/include/main/query_result.h` | A0 Arrow C stream export of results and session tables; views of result buffers, BOOL as one counted interop copy |
| `LBJ-main-arrow-export-type` | `main.client.ArrowExportType` | `ArrowConverter` in `src/include/common/arrow/arrow_converter.h` | deferred: Arrow export of logical types without a mapping |
| `LBJ-main-multi-statement` | `main.MultiStatement` | `ClientContext::query` in `src/main/client_context.cpp` over several statements; `QueryResult::hasNextQueryResult` in `src/include/main/query_result.h` | deferred: one query text running several statements |
| `LBJ-main-client-error-codes` | `api.ClientErrorCodes` | JVM-specific (native `c_api` is the closest surface) | stable codes of the client facade's own errors |
| `LBJ-main-client-exception` | `api.ClientException` | JVM-specific (native `c_api` is the closest surface) | the only exception crossing the client boundary |
| `LBJ-main-client-parameters` | `main.client.ClientParameters` | parameter binding of `src/include/c_api/lbug.h` prepared statements | parameter-set handles with typed setters, consumed by prepare |
| `LBJ-main-client-parameter-types` | `main.client.ClientParameterTypes` | the other `lbug_prepared_statement_bind_*` value types of `src/include/c_api/lbug.h` | deferred: parameter value types without a setter (UINT128, INTERVAL, UUID, BLOB, nested and graph values); BOOL, the integer types, INT128, decimal and floating types, DATE, the five timestamp types and STRING have one |
| `LBJ-main-client-session` | `main.client.ClientSession` | `src/include/c_api/lbug.h` | primitive-in facade for in-process foreign callers |
| `LBJ-main-connection` | `main.Connection` | `src/include/main/connection.h` | per-session API |
| `LBJ-main-database` | `main.Database` | `src/include/main/database.h` | opened read-only database entry |
| `LBJ-main-database-options` | `main.DatabaseOptions` | `src/include/main/db_config.h` | execution limits and per-query memory limit |
| `LBJ-main-result-formats` | `main.ResultFormats` | JVM-specific | a database's registered result formats, `arrow` first |
| `LBJ-main-query-admission` | `main.QueryAdmission` | JVM-specific | the bound on executions running at once across connections, with a first-come queue and a finite wait |
| `LBJ-main-plan-cache` | `main.PlanCache` | JVM-specific (native keeps no plans across `prepare` calls) | a database's plans by query text, shared by its connections, validated against re-collected planner statistics |
| `LBJ-main-native-storage-provider` | `main.NativeStorageProvider` | `src/main/database.cpp` storage open | the built-in native provider; `main.NativeStorage` is its handle |
| `LBJ-main-storage-providers` | `main.StorageProviders` | JVM-specific | a database's registered storage providers, `native` first and selected by default |
| `LBJ-main-byte-sources` | `main.ByteSources` | JVM-specific | a database's registered byte sources, `file` first; resolves a location to the source of its scheme |
| `LBJ-main-function-libraries` | `main.FunctionLibraries` | JVM-specific | a database's plugin function libraries and table functions and the registries they make |
| `LBJ-main-temporal-adjacency-options` | `main.TemporalAdjacencyOptions` | JVM-specific (no native counterpart) | temporal adjacency OFF, AUTO or EAGER with a table.property list validated and built at open (change 149) |
| `LBJ-main-ddl-execution` | `main.DdlExecution` | DDL surface of `src/main` | deferred: DDL placeholder |
| `LBJ-main-planner-statistics-collector` | `main.PlannerStatisticsCollector` | `getPlannerStats`/`buildPlannerTableStats` in `src/planner/join_order/cardinality_estimator.cpp` and `src/storage/stats/planner_stats.cpp` | storage statistics to optimizer snapshot, cached per handle |
| `LBJ-main-launcher` | `main.Launcher` | JVM-specific (native `c_api` is the closest surface) | CLI entry: version, support matrix, startup validation, F0 inspect, W0 wal inspect |
| `LBJ-storage-pending-artifacts` | `storage.PendingWalArtifacts` | `src/storage/wal/wal_replayer.cpp` open boundary and `StorageUtils` path helpers | pending active/frozen WAL and shadow refusal at page-file open and at read-snapshot acquisition |
| `LBJ-storage-read-snapshot` | `storage.spi.ReadSnapshot` | JVM-specific: no native counterpart (native reads run inside a transaction) | one read of a storage provider, required by node and relationship scans, degree/count helpers, and index lookups |
| `LBJ-storage-page-file-snapshot` | `storage.PageFileSnapshot` | JVM-specific | the native provider's read: proof of one pending-artifact check per read, required by native scans and index-store open |
| `LBJ-storage-provider` | `storage.spi.StorageProvider` | JVM-specific (native has one storage format) | the storage-provider extension interface; `main.NativeStorageProvider` is the built-in (change 017) |
| `LBJ-storage-handle` | `storage.spi.StorageHandle` | `src/include/storage/storage_manager.h` | one opened database's catalog, tables and reads |
| `LBJ-storage-byte-source-provider` | `storage.spi.ByteSourceProvider` | `src/include/common/file_system/virtual_file_system.h` (file systems by path prefix) | where a location's bytes live, by URI scheme: version, existence, open |
| `LBJ-storage-byte-source` | `storage.spi.ByteSource` | `src/include/common/file_system/file_info.h` | one storage object opened read-only: size, positioned reads, optional shared lock |
| `LBJ-storage-source-version` | `storage.spi.SourceVersion` | JVM-specific | an object's identity, size and modification time as its byte source reports them |
| `LBJ-storage-local-files` | `storage.LocalFiles` | `src/common/file_system/local_file_system.cpp` | the built-in `file` byte source over `NativeFile` |
| `LBJ-storage-context` | `storage.spi.StorageContext` | JVM-specific | byte sources and derived provider memory (`storage.spi.ProviderMemory`, implemented by `storage.GovernedMemory`) lent to a provider |
| `LBJ-storage-provider-memory` | `storage.spi.ProviderMemory` | JVM-specific | memory lent to a provider per scan, helper, probe context or derived holder; `storage.GovernedMemory` is the engine's implementation |
| `LBJ-storage-node-offset-mask` | `storage.spi.NodeOffsetMask` | read side of `SemiMask` in `src/include/common/mask.h` | the semi mask a scan receives; `storage.SemiMask` implements it |
| `LBJ-storage-index-probe-context` | `storage.spi.IndexProbeContext` | JVM-specific (no native counterpart) | the engine's view of a source's index read context; `storage.IndexReadContext` implements it |
| `LBJ-storage-temporal-window` | `storage.spi.TemporalWindow` | JVM-specific (no native counterpart) | the temporal adjacency window an extend scan receives; `storage.TemporalAdjacencyWindow` implements it |
| `LBJ-storage-database-changed` | `storage.CheckpointFingerprint` | JVM-specific: native read-only processes take no main-file lock (`storage_manager.cpp` `initDataFileHandle`); checkpoints rewrite the main file (`checkpointer.cpp`) | open-time fingerprint of the main file (identity, size, modification time, header page), validated at snapshot acquisition, before root batch and end-of-stream publication, and before lazily built indexes and statistics publish; first mismatch marks the database stale |
| `LBJ-main-prepared-statement` | `main.PreparedStatement` | `src/include/main/prepared_statement.h` | prepared statement |
| `LBJ-main-query-parameters` | `main.QueryParameters` | the `std::unordered_map<std::string, std::unique_ptr<Value>>` of `Connection::executeWithParams` in `src/include/main/connection.h` | typed parameter values by name |
| `LBJ-main-query-result` | `main.QueryResult` | `src/include/main/query_result.h` | client result owning retained leases until close |
| `LBJ-main-startup-validator` | `main.StartupValidator` | JVM-specific (no native counterpart) | JDK/module/platform gate before native access |
| `LBJ-main-support-matrix` | `main.SupportMatrix` | JVM-specific (no native counterpart) | deterministic registry-to-JSON serialization |
| `LBJ-main-support-registry` | `main.LadybugSupportRegistry` | JVM-specific (no native counterpart) | composition root of the support registry |
| `LBJ-main-write-path` | `main.WritePath` | write surface of `src/main`/`src/include/main/connection.h` | deferred: API write placeholder |
| `LBJ-optimizer-pass-remove-factorization-rewriter` | `optimizer.pass.RemoveFactorizationRewriter` | `src/optimizer/remove_factorization_rewriter.cpp` | implemented: flatten strip |
| `LBJ-optimizer-pass-correlated-subquery-unnest-solver` | `optimizer.pass.CorrelatedSubqueryUnnestSolver` | `src/optimizer/correlated_subquery_unnest_solver.cpp` | build-depends-on-probe SIP for correlated optional legs and subqueries |
| `LBJ-optimizer-pass-remove-unnecessary-join-optimizer` | `optimizer.pass.RemoveUnnecessaryJoinOptimizer` | `src/optimizer/remove_unnecessary_join_optimizer.cpp` | implemented: bare-scan join sides dropped |
| `LBJ-optimizer-pass-unwind-dedup-optimizer` | `optimizer.pass.UnwindDedupOptimizer` | `src/optimizer/unwind_dedup_optimizer.cpp` | placeholder: only MERGE plans need it, and MERGE is not supported |
| `LBJ-optimizer-pass-count-rel-table-optimizer` | `optimizer.pass.CountRelTableOptimizer` | `src/optimizer/count_rel_table_optimizer.cpp` | partial: anti-edge chain (`CountChains.antiEdgeChain` matches the edges of any join order, not native's one tree shape), extend chain and basic COUNT_REL_TABLE; other count rewrites placeholders |
| `LBJ-optimizer-pass-foreign-join-push-down-optimizer` | `optimizer.pass.ForeignJoinPushDownOptimizer` | `src/optimizer/foreign_join_push_down_optimizer.cpp` | placeholder: no foreign tables |
| `LBJ-optimizer-pass-bool-folding-optimizer` | `optimizer.pass.BoolFoldingOptimizer` | `src/optimizer/bool_folding_optimizer.cpp` | implemented: three-valued literal folding |
| `LBJ-optimizer-pass-group-key-predicate-push-down-optimizer` | `optimizer.pass.GroupKeyPredicatePushDownOptimizer` | `src/optimizer/group_key_predicate_push_down_optimizer.cpp` | placeholder: no predicates over aggregates are planned |
| `LBJ-optimizer-pass-filter-push-down-optimizer` | `optimizer.pass.FilterPushDownOptimizer` | `src/optimizer/filter_push_down_optimizer.cpp` | partial: pushdown, primary-key scans, zone-map hints |
| `LBJ-optimizer-pass-projection-push-down-optimizer` | `optimizer.pass.ProjectionPushDownOptimizer` | `src/optimizer/projection_push_down_optimizer.cpp` | partial: scan, extension, and build-payload pruning |
| `LBJ-optimizer-pass-order-by-push-down-optimizer` | `optimizer.pass.OrderByPushDownOptimizer` | `src/optimizer/order_by_push_down_optimizer.cpp` | placeholder: foreign-only |
| `LBJ-optimizer-pass-limit-push-down-optimizer` | `optimizer.pass.LimitPushDownOptimizer` | `src/optimizer/limit_push_down_optimizer.cpp` | implemented: distinct cap |
| `LBJ-optimizer-pass-hash-join-sip-optimizer` | `optimizer.pass.HashJoinSIPOptimizer` | `src/optimizer/acc_hash_join_optimizer.cpp` | partial: hash-join and intersect semi masks |
| `LBJ-optimizer-pass-top-k-optimizer` | `optimizer.pass.TopKOptimizer` | `src/optimizer/top_k_optimizer.cpp` | implemented: limit folded into order-by |
| `LBJ-optimizer-pass-factorization-rewriter` | `optimizer.pass.FactorizationRewriter` | `src/optimizer/factorization_rewriter.cpp` | implemented: flatten reconstruction |
| `LBJ-optimizer-pass-agg-key-dependency-optimizer` | `optimizer.pass.AggKeyDependencyOptimizer` | `src/optimizer/agg_key_dependency_optimizer.cpp` | placeholder: no dependent aggregate keys |
| `LBJ-optimizer-pass-remove-unnecessary-distinct-optimizer` | `optimizer.pass.RemoveUnnecessaryDistinctOptimizer` | `src/optimizer/remove_unnecessary_distinct_optimizer.cpp` | implemented: unique-key distinct removal |
| `LBJ-optimizer-pass-remove-unnecessary-order-by-optimizer` | `optimizer.pass.RemoveUnnecessaryOrderByOptimizer` | `src/optimizer/remove_unnecessary_order_by_optimizer.cpp` | implemented: order-by under keyless aggregate removed |
| `LBJ-optimizer-pass-cardinality-updater` | `optimizer.pass.CardinalityUpdater` | `src/optimizer/cardinality_updater.cpp` | implemented: estimate attach, always run |
| `LBJ-optimizer-pass-sequence` | `optimizer.PassSequence` | `Optimizer::optimize` in `src/optimizer/optimizer.cpp` | native pass order with Ladybug4j steps at fixed positions |
| `LBJ-optimizer-optimizer` | `optimizer.Optimizer` | `Optimizer::optimize` in `src/optimizer/optimizer.cpp`; join-order choice in `src/planner/plan/plan_join_order.cpp` | cost-based join order, then the native passes |
| `LBJ-optimizer-pass-context` | `optimizer.PassContext` | JVM-specific (native passes share the client context) | per-optimization statement, statistics, estimator, and reasons |
| `LBJ-optimizer-trace` | `optimizer.OptimizerTrace` | JVM-specific (native passes report nothing) | deterministic per-pass trace |
| `LBJ-optimizer-rule` | `optimizer.spi.OptimizerRule` | pass surface of `src/include/optimizer` (one `*_optimizer.h` per pass); native has no rule plugins | the one optimizer step interface: every default-sequence pass, built-in rule and plugin rule implements it (changes 161, 016) |
| `LBJ-optimizer-rule-context` | `optimizer.spi.RuleContext` | JVM-specific | read-only rule inputs: statement, statistics and their state, the planning estimator, reasons |
| `LBJ-optimizer-statistics-provider` | `optimizer.spi.StatisticsProvider` | JVM-specific | planner statistics a storage handle may provide (change 017) |
| `LBJ-optimizer-rules` | `optimizer.OptimizerRules` | JVM-specific | per-database built-in rules (on by default unless switched off, or off unless switched on) and user rules, validated at open |
| `LBJ-optimizer-rule-time-respecting-ordered-steps` | `optimizer.TimeRespectingOrderedSteps` | JVM-specific (change 150.1 mechanism D) | opt-in rule marking ordered steps |
| `LBJ-optimizer-rule-generated-top-k` | `optimizer.GeneratedTopK` | JVM-specific (change 136) | opt-in rule marking top-k order-bys for the generated top-k stage |
| `LBJ-optimizer-rule-aggregate-keys-by-node-id` | `optimizer.AggregateKeysByNodeId` | JVM-specific (change 013-3) | opt-in rule grouping an aggregate keyed by `STRING` node properties by the node's internal ID, joining the keys once per group |
| `LBJ-optimizer-rule-aggregate-optional-matches` | `optimizer.AggregateOptionalMatches` | JVM-specific (changes 433, 495; native builds every optional row before aggregating) | rule on by default aggregating the optional side of a left join by its join keys before the join and merging the partial counts, sums, minima and maxima above it |
| `LBJ-optimizer-rule-count-extend-trees` | `optimizer.CountExtendTrees` | JVM-specific (change 013-3; native counts linear chains only) | opt-in rule counting a keyless `COUNT(*)` over a tree of extensions as a `COUNT_EXTEND_CHAIN` of tree hops |
| `LBJ-optimizer-rule-adaptive-conjunct-order` | `optimizer.AdaptiveConjunctOrder` | JVM-specific (change 013-4; native evaluates filters in plan order) | opt-in rule marking runs of adjacent error-free filters, evaluated by `processor.AdaptiveFilter` in an observed order |
| `LBJ-optimizer-rule-empty-limit-folding` | `optimizer.EmptyLimitFolding` | JVM-specific (change 451; native runs the plan below a `LIMIT 0`, upstream #2048) | default step (after `BoolFoldingOptimizer`) keeping the projection or distinct that ends a `LIMIT 0` body over an empty result and dropping the limit; the physical `processor.EmptyResult` installs its scope's vectors |
| `LBJ-optimizer-rule-unique-keys-by-multiplicity` | `optimizer.UniqueKeysByMultiplicity` | JVM-specific (change 050; native `JoinNodeIDUniquenessAnalyzer` proves uniqueness only from scans) | default step (before `FactorizationRewriter`) marking hash joins whose node-ID build key is unique through a relationship declared `ONE` on its bound side; `planner.OperatorSchemas.hashJoin` keeps their probe key unflat and puts every build column in its group |
| `LBJ-optimizer-rule-batch-flat-matches` | `optimizer.BatchFlatMatches` | JVM-specific (change 043; native emits one match of a flat probe tuple per batch) | opt-in rule marking inner hash joins whose build keys may repeat; `planner.OperatorSchemas.hashJoin` puts their new build columns in one new unflat group and `processor.join.HashJoinProbe` fills it a batch of matches at a time |
| `LBJ-optimizer-rule-distinct-recursive-walks` | `optimizer.DistinctRecursiveWalks` | JVM-specific (change 044; native emits one row per walk of a variable-length pattern) | opt-in rule marking plain walk `RECURSIVE_EXTEND`s whose consumers depend on the set of their rows only; `processor.recursive.RecursiveExtend` then emits each level entry once and runs the frontier without multiplicity |
| `LBJ-optimizer-rule-weighted-recursive-walks` | `optimizer.WeightedRecursiveWalks` | JVM-specific (change 071, on by default since change 101; native emits one row per walk) | rule marking plain walk `RECURSIVE_EXTEND`s below operators that honour batch multiplicity; `processor.recursive.RecursiveExtend` stores each level entry once with its walk count and `FactorizedTableScan.weighted` emits runs of one count as batch multiplicity; a hash join on such a path over weighted walks gets `HashJoin.weightedBuild`, so `HashJoinBuild` stores each tuple once with an `INT64` weight in the table's state area (`HashTable.enableWeights`) and the flat-key `HashJoinProbe` emits it as each match's batch multiplicity |
| `LBJ-optimizer-rule-degree-counts` | `optimizer.DegreeCounts` | JVM-specific (change 075; native decodes every neighbour) | opt-in rule attaching `DegreeCountCandidate` to an extension below an aggregate whose neighbour and relationship nothing reads; `processor.scan.ScanRelTable` then emits one batch per bound node with its degree as multiplicity |
| `LBJ-optimizer-rule-top-k-boundary-flatten` | `optimizer.TopKBoundaryFlatten` | JVM-specific (change 079, on by default since change 101; native checks the boundary in the top-k only) | rule marking the flatten of a top-k first key's group in its pipeline; `processor.Flatten` drops rows outside the worker's `TopKBoundary` offered by `processor.sort.OrderBySink` |
| `LBJ-optimizer-rule-spread-fan-out` | `optimizer.SpreadFanOut` | JVM-specific (change 084; native runs a one-seed fan-out on the worker that drew the seed) | opt-in rule wrapping the first extension of a primary-key seed in a spreading `ACCUMULATE` (`LogicalOperator.Accumulate.spreadRows`); `processor.accumulate.FactorizedTableScan.spreading` hands its rows out in single-row slices and reports no exact work |
| `LBJ-optimizer-rule-batch-and-byte-join-cost` | `optimizer.BatchAndByteJoinCost` | JVM-specific (change 111; native costs join order by a sum of cardinalities) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` replace the join-order step with one costing candidates through `BatchByteCostModel` (estimated batches, rows and hash-table bytes over `CardinalityEstimator.rows`, the final-mode rows twin); the rule's own pass changes no plan; final-plan estimates stay native's |
| `LBJ-optimizer-rule-semi-masked-join-cost` | `optimizer.SemiMaskedJoinCost` | JVM-specific (change 128; native costs a semi-masked probe in full during join order) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` replace the join-order step with one costing candidates through `SemiMaskedNativeCostModel`; `BatchAndByteJoinCost` takes precedence when both run; the rule's own pass changes no plan; final-plan estimates stay native's |
| `LBJ-optimizer-rule-not-null-and-inequality-shares` | `optimizer.NotNullAndInequalityShares` | JVM-specific (change 127; native gives any non-equality predicate 0.1) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step an estimator (`CardinalityEstimator.withCorrections`) in which `IS NOT NULL` keeps 0.9 and `<>` one minus one over the distinct count, under whichever cost model runs; correlated-domain rectification and final-plan estimates stay native's; the rule's own pass changes no plan |
| `LBJ-optimizer-rule-seed-degree-estimates` | `optimizer.SeedDegreeEstimates` | JVM-specific (change 127; native extends every node at the average degree) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step an estimator in which an extension whose bound group estimates under two rows uses `CardinalityEstimator.seedRate`, `sqrt(average * maxDegree)` per direction; final-plan estimates stay native's; the rule's own pass changes no plan |
| `LBJ-optimizer-rule-degree-moment-estimates` | `optimizer.DegreeMomentEstimates` | JVM-specific (change 133; native assumes independent degrees) | rule before `JoinOrder`, on by default since change 492, that makes `OptimizerRules.sequence()` give the join-order step an estimator reading `PlannerStatistics.degreeMoments`, and makes `OptimizerRules.readsDegreeMoments()` true so that `PlannerStatisticsCollector` computes them (`storage.NodeDegreeMoments`); a pass denied memory leaves the table without moments for that statement (`PlannerStatisticsCollector.deniable`); final-plan estimates stay native's; the rule's own pass changes no plan |
| `LBJ-optimizer-rule-greedy-join-order-bound` | `optimizer.GreedyJoinOrderBound` | JVM-specific (change 402; native enumerates join orders without a bound) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step the greedy bound; under `NativeCostModel` only, `JoinOrderEnumerator` plans each graph of at least `GREEDY_BOUND_MIN_VARIABLES` variables without a recursive relationship greedily (one subgraph per level), then prunes candidates and joins above the greedy plan's cost, opens the `maxCost` gate of a subgraph that lost a candidate, and reruns unbounded when no complete plan is left; `EnumeratedPlans.candidates`/`pruned` count the work; the rule's own pass changes no plan |
| `LBJ-optimizer-rule-uncapped-correlated-domains` | `optimizer.UncappedCorrelatedDomains` | JVM-specific (change 405; native `rectifyCardinality` caps a correlated node's domain at the outer plan's cardinality) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step `withUncappedCorrelatedDomains()`; `JoinOrderStep.rectifyCorrelated` then skips `CardinalityEstimator.rectifyDomain` for the clause's correlated node IDs and still records the correlated optional leg's expressions-scan cardinality |
| `LBJ-optimizer-rule-masked-correlated-domains` | `optimizer.MaskedCorrelatedDomains` | JVM-specific (change 409; native `rectifyCardinality` caps every correlated node's domain) | rule on by default (`OptimizerRules.ON_BY_DEFAULT`) before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step `withCorrelatedDomains(CAPPED_WHERE_MASKED)`, which `UncappedCorrelatedDomains` overrides when switched on; `JoinOrderStep.domainCapTrial` runs `JoinOrderStep.trial` for each correlated regular clause, capped and then, if that plan is not masked, uncapped, each on a `CardinalityEstimator.withMode` copy through a `TrialContext`, running `PlannerSipProhibitions`, `RemoveFactorizationRewriter` and `HashJoinSipOptimizer` on `Planner.clausePlan`; it caps the real estimator's domains when the capped plan's clause join takes `SipDirection.PROBE_TO_BUILD`, uncaps when neither plan does, and when only the uncapped plan does uncaps only if the plan before times `SIP_RATIO` is below the smallest correlated `CardinalityEstimator.nodeDomain`; the step reuses the adopted trial's cost model and enumerated candidates; a correlated optional leg (`Planner.correlatedClauseExpressions` non-empty) stays capped |
| `LBJ-optimizer-rule-masked-closing-builds` | `optimizer.MaskedClosingBuilds` | JVM-specific (change 428; native prices a closing join's build whole) | rule on by default before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step `withMaskedClosingBuilds()`; `JoinOrderStep` then costs with `new NativeCostModel(costed, true)`, whose `maskedCost` and `hashJoinCandidateCost` subtract `closingBuildCredit` for two-key inner joins over a bare key-node scan build that `HashJoinSipOptimizer` would mask probe-to-build (`probeQualified`, no build-to-probe, probe below build), skipping probes that read an `ExpressionsScan` |
| `LBJ-optimizer-rule-to-one-extensions` | `optimizer.ToOneExtensions`, `processor.scan.ToOneColumns` | JVM-specific (change 438; native flattens the bound group of every extension) | opt-in rule before `FactorizationRewriter` that adds `PhysicalAlternative.ToOneCandidate` to a directed extension whose scanned tables declare `ONE` on the neighbour side or have a CSR maximum degree of at most one (`PlannerStatistics.DirectionStatistics.boundKeysUnique()`); `OperatorSchemas.extend` then puts the neighbour in the bound group and `FlattenRules` adds no flatten; `PhysicalMapper.toOneExtend` builds a `ScanRelTable` with to-one outputs that scatters decoded slots into the bound group through `ToOneColumns` and narrows the bound selection |
| `LBJ-optimizer-rule-to-one-extension-costs` | `optimizer.ToOneExtensionCosts` | JVM-specific (change 438; native's extend cost counts the flattened bound nodes) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step `withToOneExtensions()`, whose `NativeCostModel` drops the input term of extensions `ToOneExtensions.toOne` accepts |
| `LBJ-optimizer-rule-merge-pass-through-matches` | `optimizer.MergePassThroughMatches`, `planner.MatchMerging` | JVM-specific (change 516; native merges consecutive plain `MATCH` clauses only inside a part whose every reading clause is a plain `MATCH`) | rule on by default before `JoinOrder`; when it is in the sequence, `Optimizer.optimize` rewrites the bound statement with `MatchMerging.apply` (adjacent plain `MATCH` clauses of a part, and a part's last plain `MATCH` with the next part's first across a `WITH` that keeps rows, has no predicate left and projects only variables and their properties, become one clause unless the later predicate can raise) and plans the rewritten statement before `ShortWalkUnrolling` and the passes run; the rule's own pass only records the reason |
| `LBJ-optimizer-rule-unroll-short-walks` | `optimizer.UnrollShortWalks`, `planner.ShortWalkUnrolling` | JVM-specific (change 439; native runs every variable-length relationship as a recursive extend) | rule on by default before `JoinOrder`; when it is in the sequence, `Optimizer.optimize` rewrites the bound statement with `ShortWalkUnrolling.apply` (a qualifying fixed-length walk becomes a chain of plain relationships with per-step predicate copies) and plans the rewritten statement before the passes run; the rule's own pass only records the reason |
| `LBJ-optimizer-rule-correlated-key-masks` | `optimizer.CorrelatedKeyMasks` | JVM-specific (change 441; native's probe qualification declines an expressions-scan probe, and which orientation of the tied correlated-leg join native keeps depends on its unordered subplan table) | rule on by default after `HashJoinSIPOptimizer` that calls `HashJoinSipOptimizer.maskFromCorrelatedKeys` on each inner hash join left without SIP whose probe, below flattens and a distinct, is an `ExpressionsScan`: the keys are accumulated and mask the build side's key-node scans as probe-to-build SIP |
| `LBJ-optimizer-rule-multi-table-rel-counts` | `optimizer.MultiTableRelCounts`, `optimizer.CountRelTableOptimizer` | JVM-specific (change 458; native `canOptimize` declines a multi-labelled relationship) | rule on by default before `ForeignJoinPushDownOptimizer` that calls `CountRelTableOptimizer.directCount` with multi-label allowed on a keyless row count or constant `SUM` (`ConstantSums`) whose extension reads a relationship of several tables; `LogicalOperator.CountRelTable.of` keeps every table whose ends match the pattern's node tables and `PhysicalMapper.relTableHops` counts each from its bound-side node table |
| `LBJ-optimizer-rule-closure-sample-estimates` | `optimizer.ClosureSampleEstimates` | JVM-specific (change 138; native assumes a closing relationship is independent of the open path, and caps an intersect at a tenth of its probe) | rule before `JoinOrder`, on by default since change 492, that makes `OptimizerRules.sequence()` give the join-order step an estimator reading `PlannerStatistics.cycleCounts` through `optimizer.ClosureCycles`, and makes `OptimizerRules.readsCycleCounts()` true so that `PlannerStatisticsCollector` samples every simple cycle of up to six relationships of the statement's query graphs (`optimizer.CycleShape`, `main.CycleSampler`) once per shape and open database, a sample denied memory leaving the cycle without a count for that statement; final-plan estimates stay native's; the rule's own pass changes no plan |
| `LBJ-optimizer-rule-negated-edge-density` | `optimizer.NegatedEdgeDensity` | JVM-specific (change 415; native keeps a fixed 0.1 for a negated pattern) | rule before `JoinOrder`, on by default since change 492, that makes `OptimizerRules.sequence()` give the join-order step `withNegatedEdges()`; its cost model's `CardinalityEstimator.withCorrections(..., negatedEdges)` estimates a `Filter` over `NOT(mark)` by `negatedEdgeShare`: when the mark `HashJoin`'s build is one predicate-free `Extend` between the join's two key nodes over a `ScanNodeTable`, it keeps `1 - extensionRate(extend) / |neighbour tables|`; final-plan estimates stay native's |
| `LBJ-optimizer-rule-empty-list-costs` | `optimizer.EmptyListCosts` | JVM-specific (change 494; native costs an extension by its whole input, whatever the lists before it) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step `withEmptyLists()`; with `DegreeMomentEstimates` its cost model's `CardinalityEstimator.withEmptyLists()` charges an extension's input and output at `liveShare`, the product over earlier unflat extensions of the same bound node of `activeShare`, their groups' `numActiveBoundNodes` over the bound tables' cardinality |
| `LBJ-optimizer-rule-canonical-join-order-ties` | `optimizer.CanonicalJoinOrderTies` | JVM-specific (change 508; native keeps the first of equal-cost plans, so the order of a query's patterns can change its plan) | opt-in rule before `JoinOrder` that makes `OptimizerRules.sequence()` give the join-order step `withCanonicalTies()`; its `planner.CostBasedRetention` breaks cost ties by `optimizer.CanonicalTieOrder` (estimated rows summed over the plan's operators, then `LogicalPlan.encodeJoin`), which `JoinOrderEnumerator` also applies in its greedy pass and by which it offers hash joins whose candidate cost equals the subgraph's maximum; the step's final choice uses the same order |
| `LBJ-optimizer-optimized-plan` | `optimizer.OptimizedPlan` | JVM-specific (native optimizes the plan in place) | plan with estimates and trace |
| `LBJ-optimizer-planner-statistics` | `optimizer.estimate.PlannerStatistics` | `PlannerTableStats` in `src/include/storage/stats/planner_stats.h` | immutable snapshot-tagged statistics |
| `LBJ-optimizer-cycle-shape` | `optimizer.CycleShape` | JVM-specific (change 138; native keeps no cycle statistics) | simple cycles of a query graph and their rotation- and direction-free key, under which `main.CycleSampler` publishes a sampled match count in `PlannerStatistics.cycleCounts` |
| `LBJ-optimizer-cardinality-estimator` | `optimizer.estimate.CardinalityEstimator` | `src/planner/join_order/cardinality_estimator.cpp`, `src/optimizer/cardinality_updater.cpp` | planner and final estimates |
| `LBJ-optimizer-native-cost-model` | `optimizer.NativeCostModel` | `src/planner/join_order/cost_model.cpp` | native plan cost |
| `LBJ-optimizer-batch-byte-cost-model` | `optimizer.BatchByteCostModel` | JVM-specific (change 111; native costs join order by a sum of cardinalities) | opt-in join-order cost profile in estimated nanoseconds |
| `LBJ-optimizer-semi-masked-native-cost-model` | `optimizer.SemiMaskedNativeCostModel` | JVM-specific (change 128; native costs join order by a sum of cardinalities) | opt-in join-order cost profile: native's sum with semi-masked probe pipelines at the build's share |
| `LBJ-parser-arrow-direction` | `parser.query.ArrowDirection` | `ArrowDirection` in `src/include/parser/query/graph_pattern/rel_pattern.h` | native codes LEFT=0, RIGHT=1, BOTH=2 |
| `LBJ-parser-completions` | `parser.Completions` | JVM-specific (no native counterpart; the native shell completes from a keyword list) | grammar-expected keywords and identifier position at a cursor |
| `LBJ-parser-conversion-exception` | `parser.ConversionException` | `common::ConversionException` raised by `Transformer::transformIntegerLiteral` | integer literal beyond UINT128 |
| `LBJ-parser-expression-type` | `parser.model.ExpressionType` | `src/include/common/enums/expression_type.h` | native uint8 codes |
| `LBJ-parser-literal-value` | `parser.expression.LiteralValue` | `common::Value` built in `src/parser/transform/transform_expression.cpp` | typed literal: NULL, BOOL, INT64, INT128, UINT128, DOUBLE, STRING, and the INT32 default slice endpoints |
| `LBJ-parser-unwind-clause` | `parser.query.UnwindClause` | `src/include/parser/query/reading_clause/unwind_clause.h` | UNWIND expression AS alias |
| `LBJ-parser-call-clause` | `parser.query.CallClause` | `src/include/parser/query/reading_clause/in_query_call_clause.h` | in-query CALL function, WHERE, YIELD items |
| `LBJ-parser-match-clause` | `parser.query.MatchClause` | `src/include/parser/query/reading_clause/match_clause.h` | MATCH patterns and WHERE |
| `LBJ-parser-match-clause-type` | `parser.model.MatchClauseType` | `MatchClauseType` in `src/include/common/enums/clause_type.h` | native codes |
| `LBJ-parser-node-pattern` | `parser.query.NodePattern` | `src/include/parser/query/graph_pattern/node_pattern.h` | variable, labels, inline properties |
| `LBJ-parser-parsed-expression` | `parser.expression.ParsedExpression` | `src/include/parser/expression/parsed_expression.h` | sealed unbound expression root with native raw names |
| `LBJ-parser-parsed-function-expression` | `parser.expression.ParsedFunctionExpression` | `src/include/parser/expression/parsed_function_expression.h` | function call, DISTINCT flag, optional-argument names |
| `LBJ-parser-parsed-lambda-expression` | `parser.expression.ParsedLambdaExpression` | `src/include/parser/expression/parsed_lambda_expression.h` | lambda argument: variable names and body |
| `LBJ-parser-parsed-literal-expression` | `parser.expression.ParsedLiteralExpression` | `src/include/parser/expression/parsed_literal_expression.h` | typed literal |
| `LBJ-parser-parsed-operator-expression` | `parser.expression.ParsedOperatorExpression` | base `ParsedExpression` of `src/include/parser/expression/parsed_expression.h` | boolean, comparison, and null-test operators |
| `LBJ-parser-parsed-property-expression` | `parser.expression.ParsedPropertyExpression` | `src/include/parser/expression/parsed_property_expression.h` | property lookup |
| `LBJ-parser-parsed-subquery-expression` | `parser.expression.ParsedSubqueryExpression` | `src/include/parser/expression/parsed_subquery_expression.h` | EXISTS or COUNT subquery and pattern expression: type, pattern elements, WHERE |
| `LBJ-parser-parsed-case-expression` | `parser.expression.ParsedCaseExpression` | `src/include/parser/expression/parsed_case_expression.h` | simple or searched CASE: optional operand, WHEN/THEN alternatives in source order, optional ELSE, raw text name |
| `LBJ-parser-parsed-parameter-expression` | `parser.expression.ParsedParameterExpression` | `src/include/parser/expression/parsed_parameter_expression.h` | `$name` or `$<n>`: raw name after `$`, backquotes kept |
| `LBJ-parser-parsed-variable-expression` | `parser.expression.ParsedVariableExpression` | `src/include/parser/expression/parsed_variable_expression.h` | variable reference |
| `LBJ-parser-parser` | `parser.Parser` | `src/include/parser/parser.h`, `src/parser/parser.cpp` | partial: benchmark read subset; other syntax fails as unsupported |
| `LBJ-parser-parser-exception` | `parser.ParserException` | `src/include/common/exception/parser.h` and `src/parser/antlr_parser/*` | native diagnostic text, line, and offset |
| `LBJ-parser-pattern-element` | `parser.query.PatternElement` | `src/include/parser/query/graph_pattern/pattern_element.h` | node followed by chains |
| `LBJ-parser-pattern-element-chain` | `parser.query.PatternElementChain` | `src/include/parser/query/graph_pattern/pattern_element_chain.h` | relationship and next node |
| `LBJ-parser-projection-body` | `parser.query.ProjectionBody` | `src/include/parser/query/return_with_clause/projection_body.h` | items, ORDER BY, SKIP, LIMIT |
| `LBJ-parser-projection-item` | `parser.query.ProjectionItem` | alias of `ParsedExpression` in `src/include/parser/expression/parsed_expression.h` | JVM divergence: alias lives on the item |
| `LBJ-parser-property-entry` | `parser.query.PropertyEntry` | `s_parsed_expr_pair` of `src/include/parser/expression/parsed_expression.h` | inline pattern property entry |
| `LBJ-parser-query-part` | `parser.query.QueryPart` | `src/include/parser/query/query_part.h` | native shape; WITH is rejected this stage |
| `LBJ-parser-query-rel-type` | `parser.model.QueryRelType` | `src/include/common/enums/query_rel_type.h` | native codes |
| `LBJ-parser-reading-clause` | `parser.query.ReadingClause` | `src/include/parser/query/reading_clause/reading_clause.h` | sealed; MATCH only |
| `LBJ-parser-recursive-rel-pattern-info` | `parser.query.RecursiveRelPatternInfo` | `RecursiveRelPatternInfo` of `src/include/parser/query/graph_pattern/rel_pattern.h` | bound texts, comprehension variables and predicates, projection lists |
| `LBJ-parser-regular-query` | `parser.query.RegularQuery` | `src/include/parser/query/regular_query.h` | QUERY statement |
| `LBJ-parser-rel-pattern` | `parser.query.RelPattern` | `src/include/parser/query/graph_pattern/rel_pattern.h` | relationship pattern with its kind, direction, table names, inline properties and optional recursive info |
| `LBJ-parser-return-clause` | `parser.query.ReturnClause` | `src/include/parser/query/return_with_clause/return_clause.h` | RETURN projection |
| `LBJ-parser-single-query` | `parser.query.SingleQuery` | `src/include/parser/query/single_query.h` | reading clauses and return |
| `LBJ-parser-sort-item` | `parser.query.SortItem` | ORDER BY entries of `src/include/parser/query/return_with_clause/projection_body.h` | key and direction |
| `LBJ-parser-source-span` | `parser.model.SourceSpan` | JVM-specific (no native counterpart) | code-point span on the original input |
| `LBJ-parser-statement` | `parser.Statement` | `src/include/parser/statement.h` | statement root |
| `LBJ-parser-statement-type` | `parser.StatementType` | `src/include/common/enums/statement_type.h` | native uint8 codes |
| `LBJ-parser-subquery-type` | `parser.model.SubqueryType` | `src/include/common/enums/subquery_type.h` | native codes |
| `LBJ-parser-unsupported-clauses` | `parser.UnsupportedSyntax (clause category)` | clause transforms of `src/parser/transform/` | deferred: CALL, LOAD FROM, updating clauses, hints |
| `LBJ-parser-unsupported-expressions` | `parser.UnsupportedSyntax (expression category)` | `src/parser/transform/transform_expression.cpp` | deferred: arithmetic, unary, bitwise, regex, list, struct, CASE, CAST, parameters, quantifiers, lambdas, named arguments, `.*` |
| `LBJ-parser-unsupported-statements` | `parser.UnsupportedSyntax (statement category)` | statement dispatch of `src/parser/transformer.cpp` | deferred: every non-QUERY statement and EXPLAIN/PROFILE |
| `LBJ-parser-unsupported-syntax` | `parser.UnsupportedSyntax` | JVM-specific (no native counterpart) | stable feature identifiers |
| `LBJ-parser-unsupported-syntax-exception` | `parser.UnsupportedSyntaxException` | JVM-specific (no native counterpart) | feature plus source span |
| `LBJ-planner-accumulate-type` | `planner.plan.AccumulateType` | `src/include/common/enums/accumulate_type.h` | native codes; REGULAR and unmarked OPTIONAL_ supported |
| `LBJ-planner-canonical-retention` | `planner.CanonicalRetention` | `SubgraphPlans::addPlan` in `src/planner/subplans_table.cpp` | statistics-free, cap per root join kind |
| `LBJ-planner-cost-based-retention` | `planner.CostBasedRetention` | `SubgraphPlans::addPlan` in `src/planner/subplans_table.cpp` | one plan per factorization key, strictly cheaper replaces |
| `LBJ-planner-enumerated-plans` | `planner.EnumeratedPlans` | JVM-specific (no native counterpart) | complete plans plus truncation counts |
| `LBJ-planner-exception` | `planner.PlannerException` | `RuntimeException` raised in `src/planner/plan/plan_join_order.cpp` | native message with prefix |
| `LBJ-planner-extend-direction` | `planner.plan.ExtendDirection` | `src/include/common/enums/extend_direction.h` | native codes |
| `LBJ-planner-factorization` | `planner.Factorization` | `src/optimizer/remove_factorization_rewriter.cpp`, `src/optimizer/factorization_rewriter.cpp` | strip and reconstruct with the planner's flatten rules |
| `LBJ-planner-factorization-group` | `planner.plan.FactorizationGroup` | `src/include/planner/operator/schema.h` | flat and single-state flags, no multiplier |
| `LBJ-planner-index-access-mode` | `planner.plan.IndexAccessMode` | JVM-specific (no native counterpart) | native or rebuilt index of a chosen scan |
| `LBJ-planner-invariant` | `planner.PlannerInvariantException` | JVM-specific (no native counterpart) | planner defect, never a user diagnostic |
| `LBJ-planner-join-order-enumerator` | `planner.JoinOrderEnumerator` | `src/planner/plan/plan_join_order.cpp`, `src/include/planner/join_order_enumerator_context.h` | native DP; canonical or cost-based retention |
| `LBJ-planner-join-type` | `planner.plan.JoinType` | `src/include/common/enums/join_type.h` | native codes; every kind representable and supported: INNER, LEFT, MARK with its mark, COUNT |
| `LBJ-planner-join-condition` | `planner.plan.JoinCondition` | `join_condition_t` in `src/include/planner/operator/logical_hash_join.h` | probe/build key pair; value pairs planned for optional legs, not mapped |
| `LBJ-planner-correlated-scans` | `planner.CorrelatedScans` | `src/optimizer/correlated_subquery_unnest_solver.cpp` | expressions-scan to accumulate links, derived rather than stored |
| `LBJ-planner-logical-operator` | `planner.plan.LogicalOperator` | `src/include/planner/operator/logical_operator.h` and the emitted `logical_*` operators | sealed records with native schema derivation; checks at checkpoints |
| `LBJ-planner-logical-operator-type` | `planner.plan.LogicalOperatorType` | `LogicalOperatorType` in `src/include/planner/operator/logical_operator.h` | 62 native ordinals and print names |
| `LBJ-planner-logical-plan` | `planner.plan.LogicalPlan` | `src/include/planner/operator/logical_plan.h`, `src/planner/operator/logical_plan_util.cpp` | plan root, operator IDs, estimates, explain, encodeJoin |
| `LBJ-planner-lookup-join-estimates` | `planner.LookupJoinEstimates` | `tryPlanLookupJoin` estimates in `src/planner/plan/plan_join_order.cpp` | lookup-join estimate boundary; estimator is optimizer scope |
| `LBJ-planner-physical-alternative` | `planner.plan.PhysicalAlternative` | JVM-specific (no native counterpart) | candidates the optimizer selects from |
| `LBJ-planner-plan-cost-model` | `planner.PlanCostModel` | `LogicalPlan::getCost` in `src/include/planner/operator/logical_plan.h` | cost boundary; estimator is optimizer scope |
| `LBJ-planner-plan-estimates` | `planner.plan.PlanEstimates` | operator cardinality in `src/include/planner/operator/logical_operator.h`, plan cost in `logical_plan.h` | side table outside plan equality |
| `LBJ-planner-plan-rewrites` | `planner.PlanRewrites` | `LogicalOperatorVisitor::visitOperatorReplaceSwitch` in `src/optimizer/logical_operator_visitor.cpp` | copy-on-write path rebuilds |
| `LBJ-planner-plan-validator` | `planner.PlanValidator` | JVM-specific (no native counterpart) | named validation checkpoints |
| `LBJ-planner-planner` | `planner.Planner` | `src/include/planner/planner.h`, `src/planner/plan` | statistics-free reference plans and plan assembly over every query part; recorded divergence: native's primary-key-lookup and seeded-chain shortcuts on a non-empty left plan are not ported |
| `LBJ-planner-primary-key-scan` | `planner.plan.PrimaryKeyScan` | `PrimaryKeyScanInfo` in `src/include/planner/operator/scan/logical_scan_node_table.h` | equality key only |
| `LBJ-planner-boolean-folding` | `planner.BooleanFolding` | `foldBool` in `src/optimizer/bool_folding_optimizer.cpp` | three-valued literal folding (native folds null as false) |
| `LBJ-planner-predicate-forms` | `planner.PredicateForms` | `estimateFilter` in `src/planner/join_order/cardinality_estimator.cpp`; `ColumnPredicateUtil::tryConvert` in `src/storage/predicate/column_predicate.cpp` | equality and column-predicate shapes |
| `LBJ-planner-count-chain-hop` | `planner.plan.CountChainHop` | `CountChainRelScanSpec` in `src/include/planner/operator/scan/logical_count_extend_chain.h` | one relationship table per hop |
| `LBJ-planner-pushed-predicate` | `planner.plan.PushedPredicate` | `setPropertyPredicates` of scans and extends; `src/storage/predicate/column_predicate.cpp` | zone-map hint, still filtered |
| `LBJ-planner-retained-plans` | `planner.RetainedPlans` | `SubgraphPlans` in `src/include/planner/subplans_table.h` | plans with fingerprints, keys, costs |
| `LBJ-planner-scan-node-table-type` | `planner.plan.ScanNodeTableType` | `src/include/planner/operator/scan/logical_scan_node_table.h` | native codes; SCAN planned, PRIMARY_KEY_SCAN by rewrites |
| `LBJ-planner-schema` | `planner.plan.Schema` | `src/include/planner/operator/schema.h` | groups and scope |
| `LBJ-planner-semi-mask-key-type` | `planner.plan.SemiMaskKeyType` | `src/include/planner/operator/sip/logical_semi_masker.h` | native codes; NODE supported |
| `LBJ-planner-walk-rows` | `planner.plan.WalkRows` | JVM-specific (changes 044, 071; native emits every walk) | EVERY_WALK, DISTINCT and WEIGHTED walk rows of a plain walk extend |
| `LBJ-planner-semi-mask-position` | `planner.plan.SemiMaskPosition` | `src/include/planner/operator/sip/side_way_info_passing.h` | native codes |
| `LBJ-planner-semi-mask-target-type` | `planner.plan.SemiMaskTargetType` | `src/include/planner/operator/sip/semi_mask_target_type.h` | native codes |
| `LBJ-planner-semi-mask-targets` | `planner.SemiMaskTargets` | target pointers of `LogicalSemiMasker`, `src/optimizer/acc_hash_join_optimizer.cpp` | structural target resolution |
| `LBJ-planner-sip-dependency` | `planner.plan.SipDependency` | `src/include/planner/operator/sip/side_way_info_passing.h` | native codes |
| `LBJ-planner-sip-direction` | `planner.plan.SipDirection` | `src/include/planner/operator/sip/side_way_info_passing.h` | native codes; forced direction unsupported |
| `LBJ-planner-sip-info` | `planner.plan.SipInfo` | `SIPInfo` in `src/include/planner/operator/sip/side_way_info_passing.h` | hash-join and intersect SIP |
| `LBJ-planner-subgraph-plan-retention` | `planner.SubgraphPlanRetention` | `src/include/planner/subplans_table.h` | retention boundary |
| `LBJ-planner-unsupported-plans` | `planner.UnsupportedPlans` | `src/planner/plan` clause planners | deferred: the optional-match primary-key lookup leg, grouped reachable counts, table functions, DDL, writes, path masks, recursive and GDS mask targets, forced SIP, secondary index scans |
| `LBJ-processor-accumulate-factorized` | `processor.accumulate.FactorizedAccumulate` | `src/processor/map/map_accumulate.cpp` (unflat-column `FactorizedTable`) | deferred: accumulate with unflat payloads |
| `LBJ-processor-aggregate` | `processor.aggregate.Aggregate` | `src/processor/operator/aggregate`, `src/processor/map/map_aggregate.cpp` | hash and simple aggregate sinks with finalize folded into shared state, and their result scans; the scan merges one partition's runs per morsel |
| `LBJ-processor-count-rel-table` | `processor.recursive.CountRelTable` | `src/processor/operator/scan/count_rel_table.cpp` | deferred to stage 22 |
| `LBJ-processor-cross-product` | `processor.join.CrossProduct` | `src/processor/operator/cross_product.cpp`, `src/processor/map/map_cross_product.cpp` | build collected once, read back whole per probe batch |
| `LBJ-processor-distinct` | `processor.aggregate.Distinct` | `src/processor/map/map_distinct.cpp`, `createDistinctHashAggregate` in `src/processor/map/map_aggregate.cpp` | a hash-aggregate sink over the distinct keys without aggregates and its result scan; a pushed-down limit caps each worker's directory entries and stops its pull early |
| `LBJ-processor-dummy-scan` | `processor.scan.DummyScan` | `src/processor/map/map_dummy_scan.cpp` | one-row source |
| `LBJ-processor-table-function-call` | `processor.TableFunctionCall` | `src/processor/operator/table_function_call.cpp` | source of bound table function rows |
| `LBJ-processor-empty-result` | `processor.EmptyResult` | `src/processor/operator/empty_result.cpp` | empty source |
| `LBJ-processor-execution-context` | `processor.ExecutionContext` | `src/include/processor/execution_context.h` | one execution's snapshot, memory, shared states, first error, cancellation |
| `LBJ-processor-execution-failed` | `processor.QueryExecutionException` | first exception of `src/include/common/task_system/task.h` | first worker failure, memory limit, or cancellation |
| `LBJ-processor-execution-options` | `processor.ExecutionOptions` | `threads`/`timeout` settings of `src/include/main/settings.h` | worker count and finite timeouts |
| `LBJ-processor-execution-timeout` | `processor.ExecutionTimeoutException` | timeout branch of `src/common/task_system/task_scheduler.cpp` | deadline or join timeout naming the pipeline |
| `LBJ-processor-expression-mapper` | `processor.ExpressionMapper` | `src/processor/map/expression_mapper.cpp` | bound expressions to evaluator descriptions |
| `LBJ-processor-constant-expression-evaluator` | `processor.ConstantExpressionEvaluator` | `src/expression_evaluator/expression_evaluator_utils.cpp` | one-shot constant evaluation for binder folding |
| `LBJ-processor-expression-stage-region` | `processor.ExpressionStageRegion` | JVM-specific (no native counterpart) | generated-block region of adjacent filters and projections with its ordered steps |
| `LBJ-processor-factorized-table-scan` | `processor.accumulate.FactorizedTableScan` | `src/processor/operator/table_scan/ftable_scan_function.cpp` | accumulated-table scan source |
| `LBJ-processor-filter` | `processor.Filter` | `src/processor/operator/filter.cpp` | in-place predicate filter |
| `LBJ-processor-unwind` | `processor.Unwind` | `src/processor/operator/unwind.cpp` | one flat list per tuple into a new unflat chunk |
| `LBJ-processor-flatten` | `processor.Flatten` | `src/processor/operator/flatten.cpp` | one position at a time, selection restored |
| `LBJ-processor-hash-join` | `processor.join.HashJoin` | `src/processor/operator/hash_join` | inner, left, mark and count joins on node internal IDs: `HashJoinBuild` sink, `HashJoinProbe` over the shared `HashTable` (direct or chained); other keys deferred |
| `LBJ-processor-hash-table` | `processor.join.HashTable` | `JoinHashTable` in `src/processor/operator/hash_join/join_hash_table.cpp`, `AggregateHashTable` in `src/processor/operator/aggregate/aggregate_hash_table.cpp`, `BaseHashTable` in `src/processor/result/base_hash_table.cpp` | one off-heap table partitioned by hash bits and merged per partition, Arrow-layout columns, 64-bit references, insert-or-find through a bounded worker directory whose resets keep appending into the same chunks, chain links only in join tables; native keeps one unpartitioned table per operator |
| `LBJ-processor-intersect` | `processor.join.Intersect` | `src/processor/operator/intersect` | deferred |
| `LBJ-processor-limit` | `processor.Limit` | `src/processor/operator/limit.cpp` | shared-counter limit |
| `LBJ-processor-multiplicity-reducer` | `processor.MultiplicityReducer` | `src/processor/operator/multiplicity_reducer.cpp` | re-emits multiplicity times |
| `LBJ-processor-node-label-filter` | `processor.NodeLabelFilter` | `NodeLabelFiler` in `src/processor/operator/filter.cpp` | table-ID filter |
| `LBJ-processor-operator-local-state` | `processor.OperatorLocalState` | `LocalState` in `src/include/processor/operator/physical_operator.h` | worker-local operator state |
| `LBJ-processor-operator-profile` | `processor.OperatorProfile` | per-copy metrics of `src/include/common/profiler.h` | worker-local counters |
| `LBJ-processor-operator-shared-state` | `processor.OperatorSharedState` | `SharedState` in `src/include/processor/operator/physical_operator.h` | execution-shared operator state |
| `LBJ-processor-order-by` | `processor.sort.OrderBy` | `src/processor/operator/order_by` | full sort (`ORDER_BY`, `ORDER_BY_SCAN`) and top-k (`TOP_K`, `TOP_K_SCAN`): `OrderBySink` worker runs of byte-comparable key records, radix sorted, merged by the single-threaded `OrderByScan`; native `ORDER_BY_MERGE` folded into the scan |
| `LBJ-processor-physical-mapper` | `processor.PhysicalMapper` | `src/include/processor/plan_mapper.h`, `src/processor/map` | logical-to-physical mapping |
| `LBJ-processor-physical-operator` | `processor.PhysicalOperator` | `src/include/processor/operator/physical_operator.h` | physical operator root |
| `LBJ-processor-physical-operator-kind` | `processor.PhysicalOperatorKind` | named kinds across `src/include/processor/operator` | CSR expansion, index lookup, hash, aggregate, sort, storage access stay visible operators |
| `LBJ-processor-physical-operator-type` | `processor.PhysicalOperatorType` | `PhysicalOperatorType` in `src/include/processor/operator/physical_operator.h` | native operator type names |
| `LBJ-processor-physical-plan` | `processor.PhysicalPlan` | `src/include/processor/physical_plan.h` | mapped physical plan |
| `LBJ-processor-pipeline` | `processor.Pipeline` | pipeline decomposition in `src/processor` | execution structure |
| `LBJ-processor-region-stage` | `processor.RegionStage` | JVM-specific (no native counterpart) | replaces the operator instances of one bound expression-stage region |
| `LBJ-processor-scan-predicate-kernel` | `processor.scan.ScanPredicateStage` | JVM-specific (no native counterpart) | the generated kernel of one predicate stage of a node scan or an extend |
| `LBJ-processor-predicate-scan` | `processor.scan.PredicateScan` | JVM-specific (no native counterpart) | a node or relationship scan that lists its predicate stages for code generation |
| `LBJ-processor-stage-bindings` | `processor.StageBindings` | JVM-specific (no native counterpart) | the region stages one execution uses |
| `LBJ-processor-region-status-source` | `processor.RegionStatusSource` | JVM-specific (no native counterpart) | the live status, compile time, and queue wait of one adaptive region |
| `LBJ-processor-operator-stage` | `processor.OperatorStage` | JVM-specific (no native counterpart) | the generated per-type row work of a hash, aggregate or top-k operator |
| `LBJ-processor-key-hash-stage` | `processor.aggregate.KeyHashStage` | JVM-specific (no native counterpart) | the generated key hashing of one key schema |
| `LBJ-processor-key-hash-schema` | `processor.aggregate.KeyHashSchema` | JVM-specific (no native counterpart) | the key schema of an operator that hashes keys per batch |
| `LBJ-processor-aggregate-stage` | `processor.aggregate.AggregateStage` | JVM-specific (no native counterpart) | the generated key and DISTINCT-argument hashing of one aggregate sink |
| `LBJ-processor-aggregate-step` | `processor.aggregate.AggregateStep` | JVM-specific (no native counterpart) | one aggregate of a sink as a generated update sees it |
| `LBJ-processor-operator-stage-binding` | `processor.OperatorStageBinding` | JVM-specific (no native counterpart) | the binding and adaptive trigger of one operator's generated stage |
| `LBJ-processor-fused-update` | `processor.FusedUpdate` | JVM-specific (no native counterpart) | the generated update of an aggregate sink whose arguments the region feeding it computes in the update loop |
| `LBJ-processor-top-k-stage` | `processor.sort.TopKStage` | JVM-specific (no native counterpart) | the generated leading-key pre-filter and order-key encoding of one top-k sink |
| `LBJ-processor-order-key-schema` | `processor.sort.OrderKeySchema` | JVM-specific (no native counterpart) | the order-key schema of a top-k sink |
| `LBJ-processor-pooled-result` | `processor.result.PooledResult` | JVM-specific (no native counterpart) | generation-guarded borrow handle of one pooled result slot; close discards published slots |
| `LBJ-processor-stage-backend` | `processor.StageBackend` | JVM-specific (no native counterpart) | execution's one boundary to code generation; `StageBackend.INTERPRETER` prepares no stage, `codegen.CodegenBackend` implements it |
| `LBJ-processor-primary-key-scan-node-table` | `processor.scan.PrimaryKeyScanNodeTable` | `src/processor/operator/scan/primary_key_scan_node_table.cpp` | one-morsel primary-key lookup |
| `LBJ-processor-projection` | `processor.Projection` | `src/processor/operator/projection.cpp` | scalar projection |
| `LBJ-processor-query-primary-key-lookup` | `processor.scan.QueryPrimaryKeyLookup` | `src/processor/operator/query_primary_key_lookup.cpp`, `NodeTable::lookupPK` in `src/storage/table/node_table.cpp` | lookup join resolving internal IDs to offsets without an index probe |
| `LBJ-processor-query-processor` | `processor.QueryProcessor` | `src/processor/processor.cpp` | dependency-ordered pipeline execution |
| `LBJ-processor-query-profile` | `processor.QueryProfile` | `src/include/common/profiler.h`, `src/common/metric.cpp` | execution profile |
| `LBJ-processor-result-batch` | `processor.result.ResultBatch` | `src/include/processor/result/factorized_table.h` | one batch of flat result rows owning its buffers |
| `LBJ-processor-result-collector` | `processor.result.ResultCollector` | `src/processor/operator/result_collector.cpp` | materializing sink |
| `LBJ-processor-result-holder` | `processor.result.ResultHolder` | `src/include/main/query_result.h` | a result's CLIENT_RESULTS governor, RESULT scope, and tokens |
| `LBJ-processor-result-set` | `processor.ResultSet` | `src/include/processor/result/result_set.h` | groups chunks, multiplicities, factorization domains |
| `LBJ-processor-result-set-descriptor` | `processor.ResultSetDescriptor` | `src/include/processor/result/result_set_descriptor.h` | one chunk per factorization group |
| `LBJ-processor-result-set-pool` | `processor.ResultSetPool` | result-set reuse surface of `src/include/processor/result/result_set.h` | bounded result slots on the common chunk-pool slot protocol; no second owning hierarchy |
| `LBJ-processor-result-stream` | `processor.result.ResultStream` | `src/include/main/query_result.h` | the forward-only stream of a running query's result batches |
| `LBJ-processor-result-format` | `processor.spi.ResultFormat` | JVM-specific (native has one result format) | the result-format extension interface; `processor.result.ArrowResultFormat` is the built-in, plugins register through the database options (change 200) |
| `LBJ-processor-result-writer` | `processor.spi.ResultWriter` | `FactorizedTable` append in `src/processor/operator/result_collector.cpp` | one root worker's writer of expanded row blocks |
| `LBJ-processor-result-unit` | `processor.spi.ResultUnit` | JVM-specific | one handed-over output unit; `ResultBatch` is the Arrow format's |
| `LBJ-processor-result-context` | `processor.spi.ResultContext` | JVM-specific | a writer's columns, vector capacity and memory leases |
| `LBJ-processor-result-lease` | `processor.spi.ResultLease` | JVM-specific | result-memory bytes a plugin unit owns |
| `LBJ-processor-arrow-result-format` | `processor.result.ArrowResultFormat` | `src/processor/operator/result_collector.cpp` | the built-in default format: Arrow result batches |
| `LBJ-processor-retained-chunks` | `processor.result.RetainedChunks` | none: native builds worker state per execution | a prepared statement's worker chunks kept between executions in the `DERIVED` pool (change 135.9) |
| `LBJ-processor-saved-selection` | `processor.SavedSelection` | `SelVectorOverWriter` in `src/include/processor/operator/filtering_operator.h` | worker-local saved selection form, domain, and positions; `ALL` saves in O(1), restored before the next pull |
| `LBJ-processor-recursive-extend` | `processor.recursive.RecursiveExtend` | `src/processor/operator/recursive_extend.cpp` and `src/include/processor/operator/recursive_extend.h`; `VarLenJoinsAlgorithm` in `src/function/gds/variable_length_path.cpp` | implemented: iterative recursive extend, its factorized-table-scan probe, masks and profile |
| `LBJ-processor-count-extend-chain` | `processor.recursive.CountExtendChain` | `src/processor/operator/scan/count_extend_chain.cpp` and `src/processor/map/map_count_extend_chain.cpp` | implemented: iterative backward path counts, parallel by from-table offsets |
| `LBJ-processor-count-anti-edge-chain` | `processor.recursive.CountAntiEdgeChain` | `src/processor/operator/scan/count_anti_edge_chain.cpp` and `src/processor/map/map_count_anti_edge_chain.cpp` | implemented: T - S - A arithmetic, self-loops subtracted once |
| `LBJ-processor-path-property-probe` | `processor.recursive.PathPropertyProbe` | `src/processor/operator/path_property_probe.cpp` and `src/processor/map/map_path_property_probe.cpp`; planned in `src/planner/plan/append_extend.cpp` | implemented: RECURSIVE_REL values of a tracking recursive extend, properties gathered from ID-keyed hash-join builds |
| `LBJ-processor-scan-node-table` | `processor.scan.ScanNodeTable` | `src/processor/operator/scan/scan_node_table.cpp` | node-group morsel scan with semi-mask skips |
| `LBJ-processor-scan-rel-table` | `processor.scan.ScanRelTable` | `src/processor/operator/scan/scan_rel_table.cpp` | CSR extend with semi-mask neighbor filter |
| `LBJ-processor-secondary-index-scan` | `processor.scan.SecondaryIndexScan` | `src/processor/operator/scan/primary_key_scan_node_table.cpp` | one-morsel secondary ART equality scan (change 129.3) |
| `LBJ-processor-semi-masker` | `processor.join.SemiMasker` | `src/processor/operator/semi_masker.cpp` | node-key masks of node scans and extensions, merged at finalize; other key and target types deferred |
| `LBJ-processor-sink` | `processor.Sink` | `src/include/processor/operator/sink.h` | pipeline-ending instance |
| `LBJ-processor-skip` | `processor.Skip` | `src/processor/operator/skip.cpp` | shared-counter skip |
| `LBJ-processor-storage-view` | `processor.scan.StorageView` | storage manager and catalog of `src/include/storage` | tables and indexes a plan reads |
| `LBJ-processor-task` | `processor.Task` | `src/include/processor/processor_task.h` | one pipeline execution with bounded workers |
| `LBJ-processor-task-scheduler` | `processor.TaskScheduler` | `src/include/common/task_system/task_scheduler.h` | fixed worker pool |
| `LBJ-processor-worker-context` | `processor.WorkerContext` | per-thread state of `src/processor/processor_task.cpp` | worker scope, result set, profile |
| `LBJ-python-cli` | `ladybug4j.cli` console command under `python/` | `tools/shell` | one-number memory sizing, worker count, codegen mode, `-c`/`-f` output formats, minimal REPL, `--tui` with `--max-rows`, `ladybug4j-tui` console script |
| `LBJ-python-embedding` | Python package `ladybug4j` under `python/` | `tools/python_api` | JPype in-process JVM, Arrow C stream import, `Connection.interrupt`, `QueryResult.read_next_batch`, `Database.memory_status`, `Database.catalog`, `Database.completions`, `Connection.explain`, opt-in `execute(..., profile=True)` with `QueryResult.get_profile`; parameters unsupported |
| `LBJ-python-tui` | `ladybug4j.tui` Textual application under `python/` | none; upstream has no TUI, `tools/shell` is the nearest interactive client | public-API-only client: highlighted multi-statement editor with emacs-style keys and completion, schema browser, Arrow batch grid with a row cap, Explain, Profile, and Memory tabs with closing the shown result, worker-thread execution with cancel, memory status bar, context help line and key map |
| `LBJ-storage-catalog-reader` | `storage.CatalogReader` | Catalog::deserialize in src/catalog/catalog.cpp | catalog section decode with tag dispatch, frame decoders, and pre-publication validation |
| `LBJ-storage-checkpoint-application` | `storage.CheckpointApplication` | `src/include/storage/checkpointer.h` | deferred: checkpoint application placeholder |
| `LBJ-storage-database-header` | `storage.DatabaseHeader` | `src/include/storage/database_header.h`, `src/storage/database_header.cpp` | strict version-49 page-zero header codec; provenance in `fixtures/native-v49/format-ledger.json` |
| `LBJ-storage-format-inspector` | `storage.FormatInspector` | `DatabaseHeader::readDatabaseHeader` plus read-only entry points of `src/include/storage` | F0 validation plus the F1 catalog/metadata slice: catalog sets, storage metadata, page ranges, and index declarations/storage entries decode; index content and payloads stay unread |
| `LBJ-storage-csr-group` | `storage.CsrGroup` | `src/include/storage/table/csr_node_group.h`, `csr_chunked_node_group.h` | durable CSR chunking |
| `LBJ-storage-rel-direction` | `storage.model.RelDirection` | `src/include/common/enums/rel_direction.h` | persisted FWD/BWD CSR collection and bound/neighbor table resolution |
| `LBJ-storage-bound-capture` | `storage.model.BoundCapture` | `src/storage/table/rel_table.cpp` | how a relationship scan captures a bound batch: strict, or skipping null IDs and other node tables as native's scan does |
| `LBJ-storage-rel-group` | `storage.RelGroup` | `src/include/catalog/catalog_entry/rel_group_catalog_entry.h`, `StorageManager::serialize` | one inner relationship table per catalog node pair with validated directions |
| `LBJ-storage-rel-table` | `storage.RelTable` | `src/include/storage/table/rel_table.h`, `src/storage/table/rel_table.cpp` | directional relationship scans, internal-ID columns, and degree helpers |
| `LBJ-storage-rel-table-scan-state` | `storage.RelTableScanState` | `CSRNodeGroupScanState::tryScanCachedTuplesPacked` | owned packed descriptor (ordered parent positions + prefix offsets) on the output chunk, cursor resume, neighbor mask, and exact degree/count helpers |
| `LBJ-storage-csr-placeholders` | `storage.CsrPlaceholders` | unsupported CSR write/traversal surface of `src/include/storage` | deterministic refusals for writes, checkpoint merging, index-backed access, multi-inner scans, predicate-filtered counts, local rows, and update overlays before any page read or durable allocation |
| `LBJ-storage-index` | `storage.StorageIndex` | `src/include/storage/index/index.h` (+ `hash_index.h`, `art_index.h`) | read-only native-shaped equality/range contract with mutation placeholders |
| `LBJ-storage-index-info` | `storage.model.IndexInfo` | `IndexInfo` in `src/include/storage/index/index.h` | decoded declaration fields; metadata only |
| `LBJ-storage-index-codes` | `storage.IndexCodes` | `IndexConstraintType`, `IndexDefinitionType`, and the builtin `IndexType` names of `src/include/storage/index/index.h`, `hash_index.h`, `art_index.h` | by-code and by-name lookups over the contract index tables; unknown codes are format errors |
| `LBJ-storage-index-storage-info` | `storage.model.IndexStorageInfo` | `IndexStorageInfo` subclasses in `src/include/storage/index` | 8-byte HASH, 16-byte ART, opaque fallback |
| `LBJ-storage-index-storage-entry` | `storage.model.IndexStorageEntry` | `IndexStorageEntry` in `src/include/storage/index/index.h` | component/page-range/size metadata |
| `LBJ-storage-index-descriptor` | `storage.model.IndexDescriptor` | planner-facing facts derived from native index declarations | capability, modes, estimates, reasons |
| `LBJ-storage-index-access-mode` | `storage.model.IndexAccessMode` | JVM disclosure vocabulary over native/rebuilt/scan paths | NATIVE, REBUILT, SCAN |
| `LBJ-storage-hyper-log-log` | `storage.HyperLogLog` | `src/include/storage/stats/hyperloglog.h`, `src/storage/stats/hyperloglog.cpp` | native `count()` over persisted registers |
| `LBJ-storage-rel-direction-statistics` | `storage.RelDirectionStatistics` | `computeRelDirectionStats` in `src/storage/stats/planner_stats.cpp`, `RelTable::getDegreeEntries` | per-direction rows, active bound nodes, maximum degree from CSR headers |
| `LBJ-storage-node-degree-moments` | `storage.NodeDegreeMoments` | JVM-specific (change 133; native keeps no degree moments) | per node table, the degree sums of every stored direction bound to it and the pairwise sums of degree products, from one node-group-aligned CSR header pass; read by the `DegreeMomentEstimates` rule |
| `LBJ-storage-planner-table-statistics` | `storage.PlannerTableStatistics` | `TableStats`/`ColumnStats` in `src/include/storage/stats`, `appendIndexStats` in `src/storage/stats/planner_stats.cpp` | node cardinality, distinct-value estimates, primary-key availability |
| `LBJ-storage-index-store` | `storage.IndexStore` | `PrimaryKeyIndex::load`, `ArtPrimaryKeyIndex::load`, `NodeTable` index lookup surface | lazy native/rebuilt slot owner |
| `LBJ-storage-temporal-adjacency` | `storage.TemporalAdjacency` | JVM-specific (no native counterpart; native CSR keeps insertion order) | derived per-node edges sorted by (value, native position), off-heap, with the per-node range search (change 149) |
| `LBJ-storage-temporal-adjacency-bounds` | `storage.model.TemporalAdjacencyBounds` | JVM-specific (no native counterpart) | inclusive physical window of an owned range conjunct |
| `LBJ-storage-temporal-adjacency-key` | `storage.TemporalAdjacencyKey` | JVM-specific (no native counterpart) | (inner relationship table, stored direction, property column) slot key |
| `LBJ-storage-temporal-adjacency-store` | `storage.TemporalAdjacencyStore` | JVM-specific (no native counterpart) | lazy derived slot owner and DERIVED evictor of one database, never waited on |
| `LBJ-storage-temporal-adjacency-window` | `storage.TemporalAdjacencyWindow` | JVM-specific (no native counterpart) | worker-local pin and in-range position scratch of one extend scan |
| `LBJ-storage-index-read-context` | `storage.IndexReadContext` | JVM-specific (no native counterpart) | worker-local governed read scratch, per-read counters, and per-call truncation |
| `LBJ-storage-index-metrics` | `storage.model.IndexMetrics` | hash/ART probe and rebuild work counters | one writer per slot load or read context |
| `LBJ-storage-index-metadata-reader` | `storage.IndexMetadataReader` | index storage-info deserializers and catalog/table cross-check | metadata-only declaration validation |
| `LBJ-storage-metadata` | `storage.StorageMetadata` | StorageManager::serialize records of src/storage/storage_manager.cpp and node_group/column_chunk metadata | typed metadata records with source page and offset per structure |
| `LBJ-storage-metadata-reader` | `storage.StorageMetadataReader` | Checkpointer::serializeMetadata, StorageManager::serialize, FreeSpaceManager::deserialize | metadata section decode plus cross-reference validation and the opaque page-manager tail |
| `LBJ-storage-committed-visibility` | `storage.CommittedVisibility` | `src/storage/table/version_info.cpp` `getSelVectorToScan` | committed visibility from checkpointed version records at the latest committed snapshot; transaction-local reads stay placeholders |
| `LBJ-storage-chunked-node-group` | `storage.ChunkedNodeGroup` | `src/storage/table/chunked_node_group.cpp` `ChunkedNodeGroup::scan` | one checkpointed chunked group per node group: zone-map skip, visibility, segment drops, semi-mask intersection, dense column decode |
| `LBJ-storage-codec` | `storage.Codec` | `src/include/storage/compression` | the fixture-required codec subset (uncompressed, constant, integer bit-packing, boolean bit-packing); other codes fail deterministically |
| `LBJ-storage-codecs` | `storage.Codecs` | `src/storage/compression/compression.cpp`, `bitpacking_utils.cpp` | wire-exact segment decoders with the statistics-derived frame of reference |
| `LBJ-storage-column-predicate` | `storage.model.ColumnPredicate` | `src/include/storage/predicate/column_predicate.h` | typed constant comparisons, null tests, and string equality with zone-map checks |
| `LBJ-storage-column-predicate-set` | `storage.model.ColumnPredicateSet` | `src/include/storage/predicate/column_predicate.h` | per-column predicate conjunctions for chunk- and segment-level skips |
| `LBJ-storage-node-group` | `storage.NodeGroup` | `src/include/storage/table/node_group.h`, `src/storage/table/node_group.cpp` | morsel iteration over one node group's checkpointed chunked groups; CSR groups open through `CsrGroup` |
| `LBJ-storage-node-group-collection` | `storage.NodeGroupCollection` | `src/include/storage/table/node_group_collection.h` | ID-ordered node groups validated against cardinality and file geometry |
| `LBJ-storage-node-table` | `storage.NodeTable` | `src/include/storage/table/node_table.h`, `src/storage/table/node_table.cpp` | projected, visibility-aware node-column scans with full open-time geometry validation and the synthesized internal-ID column |
| `LBJ-storage-node-table-scan` | `storage.spi.NodeTableScan` | `src/include/processor/operator/scan_table/table_scan_state.h` | node-scan contract: native window batching whichever source serves it |
| `LBJ-storage-rel-table-source` | `storage.spi.RelTableSource` | `src/include/storage/table/rel_table.h` | relationship-table read contract of the extend operator; served by `RelTable` and by in-memory test fixtures |
| `LBJ-storage-rel-table-scan` | `storage.spi.RelTableScan` | `src/include/storage/table/rel_table.h` `RelTableScanState` | extend-scan contract: native packed batching whichever source serves it |
| `LBJ-storage-node-table-scan-state` | `storage.NodeTableScanState` | `src/include/processor/operator/scan_table/table_scan_state.h` | single-worker morsel loop across node-group, chunked-group, and vector boundaries |
| `LBJ-storage-node-group-scan-state` | `storage.NodeGroupScanState` | native `NodeGroupScanState` in `src/include/storage/table/node_group.h` | projected columns opened per chunked group, pushed predicates, and decode accounting |
| `LBJ-storage-scan-metrics` | `storage.model.ScanMetrics` | JVM-specific accounting of the native scan counters | pages read/skipped by reason, skips, byte attribution, values, dropped rows, emitted morsels |
| `LBJ-storage-scan-row-filter` | `storage.model.ScanRowFilter` | — (no native counterpart; native evaluates filters after the scan) | scan predicates a node or rel scan evaluates before decoding the rest of its projection (change 126) |
| `LBJ-storage-served-parent-runs` | `storage.model.ServedParentRuns` | — (no native counterpart; native evaluates filters after the scan) | the rows of a relationship scan predicate stage grouped by served parent, for stages over an extend's bound-side values (change 145.1) |
| `LBJ-storage-string-range-predicate` | `storage.model.StringRangePredicate` | — (no native counterpart; native copies strings into its vectors before filters run) | a string scan predicate stage a node scan evaluates on each value's stored bytes in its pinned dictionary page, without copying the values (change 104) |
| `LBJ-storage-semi-mask` | `storage.SemiMask` | `src/include/common/mask.h` `SemiMask` | mask, maskRange, isMasked, range, enable; the scan pre-checks and intersects |
| `LBJ-storage-buffer-manager` | `storage.BufferManager` | `src/include/storage/buffer_manager/buffer_manager.h`, `page_state.h` | one shared page cache per database: CAS page-state words, pinned read-only frames, second-chance eviction of clean frames, PAGE_CACHE evictor |
| `LBJ-storage-page-cache-status` | `storage.PageCacheStatus` | JVM-specific diagnostics of the native buffer manager | lock-free snapshot of frames, pins, loads, and evictions |
| `LBJ-storage-native-file` | `storage.NativeFile` | `pread` on the descriptor of `src/common/file_system/local_file_system.cpp` | one read-only descriptor per file, positional reads that a thread interrupt cannot close; no writing call |
| `LBJ-storage-page-file` | `storage.PageFile` | read-only file access of `src/include/common/file_system/file_info.h` | positioned page reads with bounded, exactly-once leases; no raw-address or writable API |
| `LBJ-storage-page-range` | `storage.model.PageRange` | `src/include/storage/page_range.h` | uint32 range with `INVALID_PAGE_IDX`; overflow rejected at construction |
| `LBJ-storage-page-range-reader` | `storage.PageRangeReader` | native Serializer/Deserializer over checkpoint page ranges | bounded little-endian virtual stream over one header PageRange; no data-page access |
| `LBJ-storage-table` | `storage.spi.NodeTableSource` | `src/include/storage/table/node_table.h` | node-table read contract of the scan and lookup operators; served by `NodeTable` and by in-memory test fixtures |
| `LBJ-storage-wal` | `storage.WriteAheadLog` | `src/include/storage/wal/wal.h` | durable WAL manager; the write side stays a placeholder |
| `LBJ-storage-wal-input` | `storage.wal.WalInput` | read-only file access of `src/include/common/file_system/file_info.h` | positioned bounded WAL reads over a snapshotted length |
| `LBJ-storage-wal-checksum` | `storage.wal.WalChecksum` | `src/common/checksum.cpp` | exact v0.22.1 object checksum port, golden-verified against native output |
| `LBJ-storage-wal-header` | `storage.wal.WalHeader` | `WAL::writeHeader` in `src/storage/wal/wal.cpp` | 16-byte database ID plus checksums-enabled flag, optional checksum word |
| `LBJ-storage-wal-frame` | `storage.wal.WalFrame` | `WALRecord::serializeWithLength` and `ChecksumReader` framing | length-prefixed frames with optional checksums; bounded cursor stops at the first untrusted boundary |
| `LBJ-storage-wal-record-type` | `storage.wal.WalRecordType` | `WALRecordType` in `src/include/storage/wal/record/wal_record_base.h` | 16 explicit native codes |
| `LBJ-storage-wal-record` | `storage.wal.WalRecord` | `src/storage/wal/records` serializers | sealed immutable variants with fixture-backed fields; catalog/index/alter bodies stay opaque |
| `LBJ-storage-serialized-value-vector` | `storage.wal.SerializedValueVector` | `ValueVector::serialize` in `src/common/vector/value_vector.cpp` | format-layer vector model with explicit cardinality/validity and typed opaque values; owns no execution buffer |
| `LBJ-storage-wal-replay-plan` | `storage.wal.WalReplayPlan` | `dryReplay` trusted-offset logic in `src/storage/wal/wal_replayer.cpp` | descriptive trusted-range metadata; no apply method |
| `LBJ-storage-wal-inspector` | `storage.wal.WalInspector` | `WALReplayer::dryReplay` boundaries of `src/storage/wal/wal_replayer.cpp` | W0 read-only inspection: framing, checksums, records, commit boundaries, tail classification |
| `LBJ-storage-wal-replay` | `storage.wal.WalReplayer` | replay paths of `src/include/storage/wal/wal_replayer.h` | deferred: replay, shadow handling, checkpoint cleanup, and durable mutation placeholder |
| `LBJ-storage-write-path` | `storage.WritePath` | local storage and WAL record surfaces of `src/storage` | deferred: durable row mutation placeholder |
| `LBJ-tools-inspector` | `tools.Inspector` | native repo-root `tools/` inspectors | offline inspector entry; F0 validation plus the F1 catalog/metadata report sections implemented |
| `LBJ-tools-wal-inspect` | `tools.WalInspect` | native repo-root `tools/wal_dump` | W0 `wal inspect` command: deterministic human/JSON reports over one selected WAL artifact |
| `LBJ-tools-shell` | `tools.Shell` | native repo-root `tools/shell` | interactive shell entry |
| `LBJ-s3-byte-sources` | `s3.S3ByteSources` | none (native reads local files only) | `s3://` byte-source plugin: HEAD versions, entity-tag pinned ranged GETs, SigV4 |
| `LBJ-s3-config` | `s3.S3Config` | none | endpoint, region, credentials, timeouts and retries of the `s3` byte source |
| `LBJ-s3-credentials` | `s3.S3Credentials` | none | SigV4 access key with optional session token |
| `LBJ-webhdfs-byte-sources` | `webhdfs.WebHdfsByteSources` | none (native reads local files only) | `webhdfs://`/`swebhdfs://` byte-source plugin: GETFILESTATUS versions, OPEN with offset and length |
| `LBJ-webhdfs-config` | `webhdfs.WebHdfsConfig` | none | user name or delegation token, timeouts and retries of the `webhdfs` byte source |
| `LBJ-transaction-mvcc` | `storage.transaction.Mvcc` | `src/include/transaction` (MVCC state) | version coordination |
| `LBJ-transaction-read-only` | `storage.transaction.ReadOnlyTransaction` | `src/include/transaction/transaction.h` (`READ_ONLY` transaction) | one storage read snapshot per execution |
| `LBJ-transaction-snapshot` | `storage.transaction.Snapshot` | snapshot state of `src/include/transaction` | committed-only read view |
| `LBJ-transaction-write-behavior` | `storage.transaction.Transaction` | `src/include/transaction/transaction.h` | write transactions, commit, and rollback are the write-behavior placeholder |

## 6. Regeneration note

Rows in section 5 are checked against the committed support matrix
(`support-matrix.json`) by the map-coverage test: adding, renaming, or removing a
public contract requires updating this map in the same change.
