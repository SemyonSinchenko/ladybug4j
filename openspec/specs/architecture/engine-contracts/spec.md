# engine-contracts Specification

## Purpose

The engine's structural contracts: module layout, the single runtime hierarchy, state ownership classes, execution flow and code-generation placement, the support registry with safe placeholders for the read-only engine, the generated support matrix, capability levels, and the engine limits table.

## Requirements

### Requirement: Module structure
The runtime SHALL have one Gradle subproject and root package each for `common`, `parser`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `expression`, `processor`, `graph`, `main`, `tools` (Ladybug's layers) and `codegen`, plus the subproject `regex`, which builds the third-party regex engine SafeRE (module `org.safere`, keeping its upstream package) from the pinned `safere` git submodule. Ladybug's `transaction` layer SHALL live in `storage` as the package `storage.transaction`. `processor` SHALL keep its pipeline runtime and physical mapper in its root package, its operator families in sub-packages: `accumulate`, `aggregate`, `join`, `recursive`, `result`, `scan` and `sort`, and its extension interfaces in `spi`. `regex` SHALL carry SafeRE's license and a provenance record (upstream, fork, base commit, fork changes), and the submodule sources SHALL stay outside the formatting gate and source scans.

#### Scenario: Every runtime layer has one subproject
- **WHEN** the set of Gradle subprojects and root packages is listed
- **THEN** each named runtime layer plus `codegen` has exactly one subproject and root package, `regex` has one subproject and builds the module `org.safere`, and no subproject named `transaction` exists

#### Scenario: Vendored module is classified
- **WHEN** the architecture map and the module descriptors are checked
- **THEN** `regex` is classified once as third-party code built from the `safere` submodule, and its provenance record names upstream SafeRE, the fork, its base commit and the fork's changes

#### Scenario: Processor sub-packages
- **WHEN** the packages of `processor`'s main sources are listed
- **THEN** they are the root package and exactly `accumulate`, `aggregate`, `join`, `recursive`, `result`, `scan`, `sort` and `spi`

### Requirement: Architecture map
`docs/not-for-humans/architecture-map.md`, checked by an architecture test, SHALL link every module and public contract to its Ladybug counterpart or mark it JVM-specific, and record every intentional Java difference. Core contracts SHALL keep their Ladybug names and roles: `ValueVector`, `DataChunk`, `SelectionVector`, `ResultSet`, logical and physical operators, the physical mapper, local/shared operator state, node group, CSR group, index, WAL, and transaction.

#### Scenario: Map covers every module and public contract
- **WHEN** the architecture map is checked against Gradle projects and the support registry
- **THEN** every project is classified, every public contract identifier has exactly one entry naming its native counterpart or documenting that it is JVM-specific, and the differences for `expression_evaluator` to `expression`, native `c_api`, `extension`, `antlr4`, `include`, and the `codegen`, `tools`, and `benchmark` areas are recorded

#### Scenario: Runtime types keep native names
- **WHEN** the public contract inventory is compared with the architecture map
- **THEN** each named concept appears under its Ladybug name, in its owning module, with its native responsibility

### Requirement: Single runtime hierarchy
There SHALL be one runtime hierarchy: `ValueVector` is the column and buffer-view contract, `DataChunk` is one batch and row/factorization domain, and `ResultSet` groups chunks, multiplicities, and factorization domains. `CompiledStage` and borrowed kernels SHALL borrow those views directly and never close, retain, or own them. A second owning batch or column hierarchy MUST NOT be introduced.

#### Scenario: Generated-stage contract reuses the runtime hierarchy
- **WHEN** the `CompiledStage` contract and all public batch/column contracts are inspected, and a chunk passes from a source through an operator or generated-stage boundary into a result set
- **THEN** `CompiledStage` refers to `ValueVector`, `DataChunk`, and `ResultSet` directly, no parallel owning batch or column contract exists, and the chunk is never adapted into another owning model

#### Scenario: Stage invocation preserves ownership
- **WHEN** a generated-stage-shaped function reads and writes borrowed fixed-width views and returns
- **THEN** owner and lease counts are unchanged and the caller remains responsible for their lifetime

### Requirement: State ownership classification
State SHALL be classified as immutable plan/configuration, statement-retained, execution-global, worker-local, batch-local, or durable. Statement-retained state is owned by a prepared statement and outlives its executions: an execution takes it exclusively, and it is released when the statement or database closes, or earlier on memory pressure or a failed execution. Every public contract SHALL record its classifications and the lifetime boundary of each.

#### Scenario: Every contract states its ownership class
- **WHEN** public contracts are compared with their support entries and documentation
- **THEN** every contract has an explicit ownership set, including an explicitly empty set where it owns no state, and its documentation names the corresponding lifetime boundaries

#### Scenario: Statement-retained chunks are classified
- **WHEN** the ownership set of the contract that holds the data chunks a prepared statement retains across executions is read
- **THEN** it includes the statement-retained class, and its documentation names the prepared statement as their owner and the statement's close as the boundary that releases them

### Requirement: Execution flow and code-generation placement
The contract graph SHALL keep the order parser, binder, logical planner, optimizer, physical mapper, pipelines. Generated code SHALL run only after physical mapping: as fused evaluator stages (`StageIR`, `CompiledStage`) inside a mapped pipeline, or as stateless, buffer-free kernels borrowed by a visible physical operator that owns their state (extend, recursive extend, hash, aggregate, top-k). CSR expansion, index lookup, hash, aggregate, sort and storage access SHALL stay physical operators.

#### Scenario: Code generation does not bypass planning
- **WHEN** the architecture map, public contract references, and the physical-operator inventory are inspected
- **THEN** `CompiledStage` and every borrowed kernel are reachable only after physical mapping, no contract substitutes for a planning phase, and CSR expansion, index lookup, hash, aggregate, sort, and storage access are named physical operator kinds, not members of `CompiledStage`

#### Scenario: Borrowed kernel behind a visible operator
- **WHEN** an extend, recursive extend, hash, aggregate, or top-k operator runs a generated kernel
- **THEN** `EXPLAIN` shows that operator, the operator owns the state and buffers the kernel reads and writes, and the kernel retains none of them after its call

### Requirement: Support status metadata
Every public contract, a public top-level type of an unqualified-exported package, SHALL have exactly one support entry under its module's area (`api` for the user API) with status `IMPLEMENTED` (all declared behaviour supported for its listed scope), `PARTIAL` (a named supported subset; the rest rejected deterministically), or `PLACEHOLDER` (metadata and deterministic unsupported behaviour only), its supported versions and types where applicable, a globally unique stable diagnostic identifier, and its ownership classes. Entries for internal types and entries that name a capability rather than a type are capability claims: allowed, with the same fields, but not required. Unsupported paths SHALL use one stable unsupported-feature error type.

#### Scenario: Metadata is complete and unambiguous
- **WHEN** the complete support registry is validated against the compiled module descriptors
- **THEN** every public top-level type of every unqualified export appears exactly once under its area, no contract is registered twice, diagnostic identifiers are unique, required fields are complete, and an unregistered public contract fails the check

#### Scenario: Status agrees with callable behavior
- **WHEN** a contract's support status and callable paths are compared
- **THEN** implemented paths cover the declared scope and every path excluded by `PARTIAL` or `PLACEHOLDER` fails through the stable unsupported-feature error

### Requirement: Read-only engine and placeholders
The engine SHALL be read-only. Writes and DDL, catalog mutation and transactions, checkpoint application, WAL replay and recovery, user-defined functions beyond the plugin scalar functions of a registered function library, and behaviour beyond the supported read-only Cypher subset SHALL be registered `PLACEHOLDER` or bounded `PARTIAL` entries. A placeholder path SHALL fail with the stable unsupported-feature error before allocating durable identifiers, touching files, or publishing partial state, and SHALL NOT fabricate empty results.

#### Scenario: Every deferred area is registered
- **WHEN** the support registry is compared with the placeholder areas above
- **THEN** every area has a correctly located `PLACEHOLDER` or explicitly bounded `PARTIAL` entry

#### Scenario: Placeholder fails before side effects
- **WHEN** a write, DDL, catalog-mutation, catalog-transaction, checkpoint-apply, WAL-replay, or shadow-parsing placeholder is invoked with allocation, file-access, and publication probes
- **THEN** it fails with the stable unsupported-feature error naming the exact contract and its diagnostic identifier, the same ones `EXPLAIN`, CLI errors, and compatibility reports use, and no probe observes a side effect, a fabricated result, or a modified database, WAL, or shadow artifact

#### Scenario: CSR placeholder operations
- **WHEN** a caller invokes a relationship write, checkpoint merge, index-backed relationship access, multi-inner collection expansion within one scan, partitioned node endpoints, predicate-filtered relationship count, transaction-local relationship rows, or update overlays
- **THEN** the call fails with `LBJ-storage-csr-placeholders` before any page read or durable state allocation

#### Scenario: Index placeholders
- **WHEN** a caller requests index creation, drop, insert, delete, update, or checkpoint serialization, or an index declares multiple keys, an extension definition, or WAL replay state
- **THEN** mutation fails with the unsupported-feature diagnostic before touching the catalog or index pages, index DDL has a single entry point (`LBJ-catalog-ddl`), and the unusual index stays inspectable but every lookup fails before reading its content

#### Scenario: Node-scan placeholder paths
- **WHEN** a caller invokes a write-column read, a local-storage or transaction-local read, checkpoint merging, an update overlay, an index-content read through a node scan, or a codec outside the profile's set
- **THEN** the call fails with the stable unsupported-feature diagnostic before any page read or allocation

### Requirement: Generated support matrix
The launcher and version output SHALL include a deterministically generated support matrix derived from the complete code registry and the contract type, codec, and index type tables, and the build manifest and the committed `support-matrix.json` SHALL contain the same matrix. A committed matrix that differs from the generated one MUST fail the check.

#### Scenario: Version output reports the matrix
- **WHEN** CLI version or support-matrix output is produced
- **THEN** it lists every registered contract area, status, supported scope, and diagnostic identifier in deterministic order, and the build manifest contains the same matrix

#### Scenario: Rows come from the contract tables
- **WHEN** the support matrix is generated
- **THEN** it holds one type row per logical type row, ordered by native code, with name, native code, physical type, width, alignment, Arrow format, support class, status, and provenance change; one codec row per compression row with name, native code, support, and status; and one index row per index type row with name, storage-info width, and capability level, in table order

#### Scenario: Stale committed matrix
- **WHEN** a contract table row changes and `support-matrix.json` is not regenerated
- **THEN** the committed support-matrix check fails

### Requirement: Capability level vocabulary
The native format contract SHALL contain one table of the published compatibility levels `F0`, `W0`, `F1`, `I0`, `F2-HASH`, `F2-ART`, `Q1`, and `A0`, each with its published name. Every report, diagnostic, and support-matrix row that names a capability level SHALL read its name from this table.

#### Scenario: Level names come from the table
- **WHEN** the format inspector, WAL inspector, and index reports are produced for the existing fixtures
- **THEN** every capability level they name comes from the table, spelled with its published name

### Requirement: Engine limits table
The contract SHALL contain one limits file with every engine-wide default limit as a named constant: the execution vector capacity and its maximum, the maximum fixed value width of a vector layout, the default per-query memory limit, the worker credit chunk, the query, worker stop, compile, statistics lock, index load, and memory wait timeouts, the task poll interval, the default database memory budget ratio, and the default memory pool shares.

#### Scenario: Limits are pinned
- **WHEN** a unit test reads the limits constants
- **THEN** the default vector capacity is 2048, the default per-query memory limit is `Long.MAX_VALUE` (unlimited), the default database budget ratio is 80 percent, every timeout and poll constant is a positive number of milliseconds, and every other constant equals the value the limits test pins

#### Scenario: Memory pool shares
- **WHEN** the default memory pool shares are read
- **THEN** there is one share for each of `PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, and `DERIVED`, each between 1 and 100 percent, summing to 100

### Requirement: Plugin registration
Every extension point (storage providers, functions, optimizer rules, result sinks, byte sources) SHALL register into one per-database registry, explicitly through the database options, in the order given. A database SHALL also load `ServiceLoader` providers of the same interfaces into that registry when, and only when, an option enables discovery; discovery SHALL be off by default, so the class path never changes a plan silently. Built-in implementations SHALL register explicitly through the same registry and SHALL NOT be declared with `provides`. An extension interface SHALL live in an unqualified-exported `spi` package whose public signatures name only API, `spi`, JDK and Arrow types and the types of its model packages: packages exported unqualified as unstable because extensions exchange their types. The model packages SHALL hold the model, not the engine that produces it: every public top-level type of a model package SHALL be reached from a public `spi` or `api` type through the closure below, apart from a pinned list of engine helpers, each with its reason, that may only shrink; an engine helper that other modules use SHALL live in a package exported only to them, and one that no other package uses SHALL be package-private. The model packages are `planner.plan` (the logical plan), `binder.bound` (the bound statement), `function.model` (function descriptors and overloads), `optimizer.estimate` (statistics and the cardinality estimator), `catalog`, `storage.model` (the scan filters, index descriptors, directions, captures, temporal bounds and scan and index accounting the storage SPI exchanges), `parser.model` (the expression, subquery, match-clause and relationship kinds and the source spans the bound statement shares with the parser), and `common.types`, `common.contract`, `common.vector`, `common.memory` and `common.compat` (internal IDs and the stable codes of enum constants); the `parser`, `parser.expression`, `parser.query`, `planner`, `binder`, `optimizer`, `function`, `storage` and `common.compat.ser` packages SHALL be exported only to named modules. A runtime object that an SPI method passes or returns and that one side builds for its own use (the memory lent to a storage provider, semi masks, index probe contexts, temporal adjacency windows) SHALL cross the SPI as an `spi` interface holding only the operations the other side needs, and an object of one side's own representation that the model keeps (the parsed body of an unbound lambda) SHALL cross as an opaque model interface that only that side reads; a built-in implementation MAY cast such an object to its own class when the engine is the only producer, and SHALL fail deterministically on a foreign one. Every engine type reachable from a public `spi` type, through supertypes, permitted subclasses, public nested types and public or protected member signatures and declared exceptions, SHALL lie in an unqualified export, with no exception. The set of unqualified exports SHALL be pinned by an architecture test, and a change that adds an SPI names the model packages it exports. A module SHALL require transitively every other project module and every Arrow module whose types the public signatures of its unqualified exports name, so a consumer that requires one module reads every type its exported signatures name.

#### Scenario: Discovery is off by default
- **WHEN** a provider jar for an extension interface is on the class or module path and a database opens with default options
- **THEN** the provider is not registered, and it is registered after the explicit ones when the discovery option is on

#### Scenario: Built-ins use the registry
- **WHEN** the registry of a default database is listed
- **THEN** every built-in implementation of an extension interface appears in it, registered explicitly, and no module descriptor declares `provides` for a built-in

#### Scenario: SPI signatures stay inside the public surface
- **WHEN** the public signatures of every type in an unqualified-exported `spi` package are read from the compiled classes
- **THEN** each names only types of unqualified-exported packages, Arrow or the JDK, and the unqualified exports equal the pinned set

#### Scenario: The SPI closure stays inside the public surface
- **WHEN** the engine types reachable from every public `spi` type are collected transitively from the compiled classes of all modules
- **THEN** each lies in an unqualified-exported package

#### Scenario: A consumer reads every type an exported signature names
- **WHEN** the public signatures of every public type in an unqualified-exported package are read from the compiled classes
- **THEN** every other project module or Arrow module they name is required transitively by the declaring module's descriptor

#### Scenario: Storage runtime objects cross the SPI as interfaces
- **WHEN** the public signatures of the storage `spi` package are read from the compiled classes
- **THEN** they name no type of the `storage` package and none of `MemoryGovernor`, `MemoryScope` or `MemoryManager`: the memory, the semi mask, the index probe context and the temporal window are `storage.spi` interfaces, and every other storage type they name lies in `storage.model`

#### Scenario: The bound model names no parser syntax tree
- **WHEN** the public signatures of `binder.bound` are read from the compiled classes
- **THEN** they name no type of the `parser`, `parser.expression` or `parser.query` packages, and an unbound lambda keeps its parsed body behind the opaque `binder.bound.UnboundLambdaBody`

#### Scenario: Model packages hold only the reached model
- **WHEN** the public top-level types of every unqualified-exported package other than `api` and the `spi` packages are compared with the types reached from the public `spi` and `api` types
- **THEN** every unreached type is in the pinned helper list, and every type of that list is still public and unreached
