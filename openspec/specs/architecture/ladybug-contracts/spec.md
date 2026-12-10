# ladybug-contracts Specification

## Purpose

Defines the native-shaped Java architecture Ladybug4j commits to before any layer is implemented: module boundaries mirroring Ladybug `v0.22.1`, preserved Ladybug terminology, state-ownership and identifier-stability contracts, support-status metadata with safe placeholders, and enforced dependency direction.

## Requirements

### Requirement: Native-shaped module structure
Every top-level native layer of Ladybug `v0.22.1` SHALL have a corresponding Gradle subproject and root Java package: `common`, `parser`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `transaction`, `expression`, `processor`, `graph`, `main`, and `tools`. The JVM-specific `codegen` execution backend SHALL exist as an additional subproject. The vendored third-party regex engine SHALL exist as the additional subproject `re2j` with the root package `io.github.semyonsinchenko.ladybug4j.re2j`; it SHALL be classified as vendored third-party code, carry its upstream license and a provenance record naming the upstream release, the checksum of its source archive and every local change, and stay outside the formatting gate and the architecture scans of hand-written sources. Build/support projects SHALL be identified separately and MUST NOT be presented as native runtime layers.

#### Scenario: Every named layer has a Java counterpart
- **WHEN** the set of Gradle subprojects and root packages is listed
- **THEN** each named runtime layer plus `codegen` has exactly one subproject and root package
- **AND** `benchmark`, `spike`, and other build/support projects are explicitly classified rather than reported as runtime support

#### Scenario: Dependency direction follows the approved Java layering
- **WHEN** Gradle project dependencies and compiled cross-module references are checked against the complete allowed-edge table
- **THEN** every observed edge is explicitly allowed, every omitted edge is rejected, and no package cycle crosses runtime modules
- **AND** injected violations such as storage-format code depending on Arrow, parser depending on processor or codegen, or generated-code packages depending on storage internals fail the build

#### Scenario: Vendored module is classified
- **WHEN** the architecture map and the dependency-edge table are checked
- **THEN** `re2j` is classified once as vendored third-party code, and its provenance record names upstream RE2/J 1.9

### Requirement: Architecture map
The repository SHALL contain an architecture map, committed at `docs/not-for-humans/architecture-map.md` and checked by an architecture test, that links every Java module and public contract to corresponding Ladybug `v0.22.1` implementation and `src/include` paths and documents every intentional Java difference. It is data verified against the support registry, not human documentation. The map SHALL include the `expression_evaluator` to `expression` mapping, the handling of native `c_api`, `extension`, `antlr4`, and `include`, and the JVM/project-specific `codegen`, `tools`, `benchmark`, and `spike` areas.

#### Scenario: Map covers every module and public contract
- **WHEN** the architecture map is checked against Gradle projects and the support registry
- **THEN** every project is classified and every public contract identifier has exactly one map entry naming its native counterpart or documenting that it is JVM-specific

### Requirement: Preserved Ladybug terminology
Core runtime contracts SHALL keep Ladybug names and responsibilities: `ValueVector`, `DataChunk`, `SelectionVector`, `ResultSet`, logical and physical operators, the physical mapper, local/shared operator state, node group, CSR group, index, WAL, and transaction.

#### Scenario: Runtime types keep native names
- **WHEN** the stage-02 public contract inventory is compared with the architecture map
- **THEN** each named concept appears under its Ladybug name, in its owning module, with its native responsibility

### Requirement: Single runtime hierarchy
The architecture SHALL define one runtime hierarchy in which `ValueVector` is the column/buffer-view contract, `DataChunk` is one batch and row/factorization-domain contract, and `ResultSet` groups chunks and factorization domains. The `CompiledStage` contract SHALL borrow those views directly. A second owning batch/column hierarchy MUST NOT be introduced.

#### Scenario: Generated-stage contract reuses the runtime hierarchy
- **WHEN** the `CompiledStage` contract and all public batch/column contracts are inspected
- **THEN** `CompiledStage` refers to `ValueVector`, `DataChunk`, and `ResultSet` directly and no parallel owning batch or column contract exists

### Requirement: State ownership classification
The contracts SHALL classify state as immutable plan/configuration, statement-retained, execution-global, worker-local, batch-local, or durable. Statement-retained state is owned by a prepared statement and outlives each of its executions: an execution takes it exclusively, and it is released when the statement or the database closes, or earlier on memory pressure or a failed execution. Every public contract SHALL record all classifications it participates in and document the lifetime boundary that governs each classification.

#### Scenario: Every contract states its ownership class
- **WHEN** public contracts are compared with their support entries and documentation
- **THEN** every contract has an explicit ownership set, including an explicitly empty set where it owns no state, and its documentation names the corresponding lifetime boundaries

#### Scenario: Statement-retained chunks are classified
- **WHEN** the ownership set of the contract that holds the data chunks a prepared statement retains across executions is read
- **THEN** it includes the statement-retained class, and its documentation names the prepared statement as their owner and the statement's close as the boundary that releases them

### Requirement: Stable identifiers and native numeric encodings
Internal identifiers, enums, and type descriptors SHALL use stable explicit names or codes independent of Java enum ordinals and Arrow type ordinals. Native logical and physical type codes SHALL live in the contract type tables. Every other native numeric encoding SHALL live in a dedicated compatibility package. Every encoding introduced in either place SHALL be covered by a fixture or property test. Unknown native encodings MUST NOT be guessed.

#### Scenario: Ordinal-independent identity
- **WHEN** Java enum declaration order changes or an Arrow ordinal shifts
- **THEN** no internal identifier, serialized metadata value, diagnostic value, or native encoding changes

#### Scenario: Encoding round trip
- **WHEN** a compatibility-package or contract-table encoding is applied to and reversed from its documented native representation
- **THEN** the round trip matches the recorded `v0.22.1` fixture exactly

### Requirement: Support status metadata
Every public contract SHALL have exactly one support entry with status `IMPLEMENTED`, `PARTIAL`, or `PLACEHOLDER`, supported native versions/types where applicable, a globally unique stable diagnostic identifier, and ownership classifications. Unsupported public paths SHALL use one stable unsupported-feature error type.

#### Scenario: Metadata is complete and unambiguous
- **WHEN** the complete support registry is validated
- **THEN** every public contract appears exactly once, diagnostic identifiers are unique, required fields are complete, and unregistered or multiply registered contracts fail the check

### Requirement: Support status semantics
`IMPLEMENTED` SHALL mean all behavior currently declared by a contract is supported for its listed scope. `PARTIAL` SHALL identify its supported subset and deterministically reject the remainder. `PLACEHOLDER` SHALL provide only contract metadata and deterministic unsupported behavior. A status MUST NOT claim behavior that the archived changes do not implement.

#### Scenario: Status agrees with callable behavior
- **WHEN** a contract's support status and callable paths are compared
- **THEN** implemented paths cover the declared scope and every path excluded by `PARTIAL` or `PLACEHOLDER` fails through the stable unsupported-feature error

### Requirement: Safe placeholder behavior
A callable placeholder path SHALL fail with the stable unsupported-feature error before allocating durable identifiers, accessing or mutating files, or publishing partial state, and SHALL NOT return fabricated empty results. Its support entry SHALL provide the exact contract name and diagnostic identifier used by future `EXPLAIN`, CLI error, and compatibility-report surfaces.

#### Scenario: Placeholder fails before side effects
- **WHEN** a callable placeholder public path is invoked with observable allocation, file-access, and publication probes
- **THEN** it raises the stable unsupported-feature error and none of the probes observes a side effect or fabricated result

#### Scenario: Diagnostic metadata names the contract
- **WHEN** a placeholder error or support entry is inspected
- **THEN** it names the exact unsupported contract and its stable diagnostic identifier

### Requirement: Placeholder scope
Writes and DDL execution, checkpoint application, WAL replay, recursive path queries, nested and extension types, out-of-core spilling, arbitrary user-defined functions, and behavior beyond the supported read-only Cypher subset SHALL remain explicit placeholders until a later proposal implements them.

#### Scenario: Every deferred area is registered
- **WHEN** the support registry is compared with the proposal-named placeholder inventory
- **THEN** every deferred area has a correctly located `PLACEHOLDER` or explicitly bounded `PARTIAL` entry

#### Scenario: Mutating operation is rejected
- **WHEN** a write, DDL, checkpoint-apply, or WAL-replay placeholder is invoked
- **THEN** it fails with the stable unsupported-feature error and no durable identifier, database, WAL, or shadow artifact is created, opened, or modified

### Requirement: Execution-flow and code-generation contracts
The contract graph SHALL preserve the native order parser, binder, logical planner, optimizer, physical mapper, and pipeline decomposition. Generated code SHALL run only after physical mapping, in one of two forms: fused evaluator stages (`StageIR` and `CompiledStage`) inside an already mapped physical pipeline, or kernels borrowed by a named, visible physical operator that owns its state, namely extend, recursive extend, hash, aggregate, and top-k. A borrowed kernel SHALL own no state and no buffer. CSR expansion, index lookup, hash, aggregate, sort, and storage access SHALL remain named physical-operator contracts.

#### Scenario: Contract graph does not permit code generation to bypass planning
- **WHEN** the architecture map and public contract references are inspected
- **THEN** `CompiledStage` and every borrowed kernel are reachable only from the pipeline/code-generation boundary or from their owning physical operator after physical mapping, and no contract substitutes for parsing, binding, logical planning, optimization, or physical mapping

#### Scenario: Reusable operators stay visible
- **WHEN** the physical-operator contract inventory is inspected
- **THEN** CSR expansion, index lookup, hash, aggregate, sort, and storage access are represented as named physical operator kinds rather than members of `CompiledStage`

#### Scenario: Borrowed kernel behind a visible operator
- **WHEN** an extend, recursive extend, hash, aggregate, or top-k operator runs a generated kernel
- **THEN** `EXPLAIN` shows that operator, the operator owns the state and buffers the kernel reads and writes, and the kernel retains none of them after its call

### Requirement: Generated support matrix in CLI and version output
The launcher and version output SHALL include a deterministically generated support matrix derived from the complete code registry and the contract logical type table, so compatibility claims do not depend on hand-maintained prose.

#### Scenario: Version output reports the matrix
- **WHEN** CLI version or support-matrix output is produced
- **THEN** it lists every registered contract area, status, supported scope, and diagnostic identifier in deterministic order
- **AND** the build manifest contains the same generated matrix

#### Scenario: Type rows come from the contract table
- **WHEN** the support matrix is generated
- **THEN** it contains one type row per logical type table row, ordered by native code, with the type's name, native code, physical type, width, alignment, Arrow format, support class, status, and provenance change
- **AND** changing a row of the table changes the generated type row, and the committed `support-matrix.json` check fails until the matrix is regenerated

### Requirement: Project classification
Every project included by `settings.gradle.kts` SHALL be classified exactly once in the committed dependency-edge table (`main/src/test/resources/dependency-edges.json`) as a runtime module or a build/support project; `build-logic` SHALL be an included build, not a runtime module.

#### Scenario: Unclassified project fails
- **WHEN** a Gradle project is added without a dependency-table classification
- **THEN** the architecture check fails naming the project

### Requirement: Module dependency invariants
The default-deny dependency-edge table SHALL preserve these invariants: `common` depends on no module; `re2j` depends on no module, and `function` is the only module that depends on `re2j`; `codegen` depends only on `common`, `function`, `expression`, and `processor`, and `processor` MUST NOT depend on `codegen`; `expression` depends only on `common` and `function`; `main` is the only module that may depend on `tools` and `codegen`; `tools` MUST NOT depend on `main`; `planner` MUST NOT depend on `storage`; runtime modules MUST NOT depend on `benchmark` or `spike`.

#### Scenario: Forbidden edge
- **WHEN** a compiled reference from `processor` to `codegen`, from `tools` to `main`, or from `planner` to `storage` is injected
- **THEN** the dependency check fails

### Requirement: Type support decisions read the contract table
Every decision whether Ladybug4j supports a logical type SHALL read the support class of that type's row in the contract logical type table. No module SHALL keep its own set, switch, or range of supported or known type codes. The binder SHALL accept an operation over a type only when the class is `QUERY`, and the column decoder SHALL decode a column only when the class is `SCAN` or `QUERY`.

#### Scenario: Binder rejects a type the table does not mark QUERY
- **WHEN** a query compares, projects, or calls a function over a `POINTER` property, whose class is `CATALOG`
- **THEN** binding fails with the stable `LBJ-binder-unsupported-types` diagnostic

#### Scenario: Column decoder agrees with the table
- **WHEN** a column layout is requested for a catalog column of each logical type
- **THEN** a layout is returned for exactly the types whose class is `SCAN` or `QUERY`, and every other type fails with the unsupported-feature diagnostic

### Requirement: Hand-written hot method size
Every method of a listed hand-written hot class (operators, storage decode, hash table, aggregate, sort and selection loops in `processor`, `storage`, `common` and `function`) and of its nest members SHALL compile to at most 1,000 bytes of bytecode, the budget recorded next to the architecture check, which reads the class files without an agent. Constructors and class initializers are not checked, and generated code keeps its own budgets. A change that adds a hot class SHALL add it to the list.

#### Scenario: Oversized hot method fails
- **WHEN** a method of a listed hot class, or of one of its nested classes, compiles to more than 1,000 bytes of bytecode
- **THEN** the architecture check fails naming the class, the method with its descriptor, and its size

#### Scenario: Planted canary
- **WHEN** the check runs over a planted class with a method one byte above the budget, a method exactly at the budget, and a constructor above the budget
- **THEN** it reports exactly the method above the budget

#### Scenario: Listed class disappears
- **WHEN** a listed hot class is renamed or removed without updating the list
- **THEN** the architecture check fails naming the missing class
