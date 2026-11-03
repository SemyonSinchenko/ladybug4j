# query-specific-simd Specification

## Purpose

Executes eligible straight-line filter and projection regions of already mapped physical pipelines as query-specific generated Java stages with explicit Vector API SIMD, with the scalar evaluators as semantic oracle and complete fallback.

## Requirements

### Requirement: Lowering after physical mapping only
Stage IR SHALL be built only from an expression-stage region of a mapped physical pipeline, after binding, optimization, mapping, and pipeline cutting. Each region SHALL lower to exactly one stage IR. Lowering MUST NOT change the physical plan, its operators, its pipelines, or its result-set layout.

#### Scenario: Region lowers to one stage
- **WHEN** a prepared statement whose pipeline contains a filter followed by a projection is lowered
- **THEN** exactly one stage IR exists for that region, and the physical plan explain text is identical with code generation enabled or disabled

#### Scenario: Boundaries stay operators
- **WHEN** a pipeline contains a filter, a CSR extend, and another filter
- **THEN** two separate stage IRs are built, and the extend remains a physical operator between them

### Requirement: Typed stage IR values
Every stage IR value SHALL carry its logical and physical type, validity source, encoding, row domain, effects, error behavior, source span, and last use. Stage IR SHALL be immutable and validated before rendering. Invalid IR MUST be rejected with an invariant error and never rendered.

#### Scenario: Validation rejects a type mismatch
- **WHEN** a stage IR is constructed whose comparison node has an `INT64` and a `STRING` input
- **THEN** validation fails with an invariant error naming the node, and no source is rendered

#### Scenario: Row domains are explicit
- **WHEN** a filter predicate compares an unflat column with a flat column of another chunk
- **THEN** the stage IR records the unflat chunk as the row domain and the flat input as a broadcast value

### Requirement: Capability classification
Each stage IR node SHALL be classified as exactly one of `VECTOR_DENSE`, `VECTOR_MASKED`, `VECTOR_GATHER`, `SCALAR_LANE`, `SCALAR_BATCH`, `BARRIER`, `SIDE_EFFECT`, or `UNSUPPORTED`. The class SHALL be a deterministic function of the operation, physical input types, null rule, encoding, flatness, and vector species policy.

#### Scenario: Fixed-width comparison
- **WHEN** an unflat `INT64` column is compared with an `INT64` literal under a species policy that supports 64-bit lanes
- **THEN** the node is classified `VECTOR_MASKED`

#### Scenario: Fallible conversion
- **WHEN** a string-to-date conversion has an unflat input
- **THEN** the node is classified `SCALAR_LANE`, and with a flat input it is classified `SCALAR_BATCH`

#### Scenario: Species unavailable
- **WHEN** the species policy reports no vector support for a node's lane type
- **THEN** a node that would be vector-classified is classified `SCALAR_LANE` instead, and the reason is recorded

#### Scenario: Deterministic classification
- **WHEN** the same stage IR is classified twice under the same species policy
- **THEN** both classifications are identical

### Requirement: SIMD blocks and scalar islands share buffers
A generated stage SHALL partition its nodes into vector blocks and scalar islands that read and write the same chunk buffers and stage-owned scratch. A block transition MUST NOT convert to or from Arrow vectors, compact the selection, or copy a column.

#### Scenario: Island between blocks
- **WHEN** a stage evaluates an `INT64` comparison, a string ordering comparison, and a `DATE` comparison combined by `AND`
- **THEN** the explain report shows vector blocks around a scalar island, and the copy and compaction counters for the execution are zero

### Requirement: Eligibility and scalar fallback
A region SHALL run as a generated stage only when every node has a supported class and the stage fits the source budget. Any other region SHALL run on the scalar evaluators unchanged, with a recorded fallback reason. Fallback MUST never change results or fail the query.

#### Scenario: Unsupported node
- **WHEN** a region contains a node classified `UNSUPPORTED`
- **THEN** the region runs on the scalar evaluators, and the explain report names the node and the fallback reason

#### Scenario: Source budget exceeded
- **WHEN** a region's rendered stage exceeds the source budget after method splitting
- **THEN** the region runs on the scalar evaluators with the fallback reason `SOURCE_BUDGET`

#### Scenario: Region without expressions
- **WHEN** a region evaluates no expression, such as a projection that only passes references through
- **THEN** nothing is compiled, its operators run unchanged, and it reports the status `EMPTY`

### Requirement: Trusted generated source
Generated source SHALL be rendered only from validated stage IR and trusted templates. Query text, identifiers, string values, literal values, paths, and arbitrary object text MUST NOT appear in source. Literals, UTF-8 constants, source references, and kernel contexts SHALL live in typed constant slots.

#### Scenario: Hostile literal
- **WHEN** a filter compares a column with the string literal `"\"); System.exit(1); //"`
- **THEN** the rendered source does not contain the literal's bytes or text, the literal is in a constant slot, and the stage returns the scalar result

#### Scenario: Literal values share a class
- **WHEN** two queries differ only in an `INT64` literal value
- **THEN** both use the same generated class with different constant slots

### Requirement: Generated classes own no state
A generated class SHALL contain no mutable static state, no worker or query state, no buffer, lease, segment, raw address, or storage object in any field. It SHALL be loaded by a class loader that exposes only the permitted runtime packages.

#### Scenario: Class field audit
- **WHEN** every generated class of the benchmark plans is inspected by reflection
- **THEN** every static field is a final vector species or primitive constant, and no field of any kind has a memory, lease, storage, or buffer type

#### Scenario: Forbidden reference
- **WHEN** a template change makes generated source reference a storage or memory-adapter internal class
- **THEN** compilation fails at class loading, and the region falls back to scalar with the reason recorded

### Requirement: Borrowing stage ABI
A compiled stage SHALL borrow the worker's chunks, vectors, and selections for one call. It MUST NOT close, retain beyond the call, or publish ownership of any argument. Its output and scratch buffers SHALL be owned by the worker-local stage state and released exactly once when that state closes.

#### Scenario: Borrow only
- **WHEN** a generated stage runs over a batch and the worker state is then closed
- **THEN** every lease count equals the count before the stage first ran, and the scope reports no leak

### Requirement: Semantic equivalence with scalar
For every batch, a generated stage SHALL produce the same values, validity, selected positions, selection form, flat results, and per-operator row counts as the scalar evaluators of the same region.

#### Scenario: Filter selection equivalence
- **WHEN** a filter region runs on the same input batch through the generated stage and through the scalar evaluators
- **THEN** both leave the same selected positions in the same selection form

#### Scenario: Projection equivalence
- **WHEN** a projection computes a Boolean comparison over a batch with nulls
- **THEN** the projected vector's values and validity at every selected position equal the scalar result

#### Scenario: Profile row counts
- **WHEN** a query runs with code generation enabled and disabled
- **THEN** every operator's output and selected row counts are equal

### Requirement: Null and three-valued semantics
A generated stage SHALL apply each kernel's null rule and the three-valued `AND`. A filter SHALL keep only rows whose predicate is valid and true. Values of null inputs MUST NOT influence any result.

#### Scenario: Null is not true
- **WHEN** a filter predicate evaluates to null at a selected row
- **THEN** the row is not selected

#### Scenario: Three-valued AND
- **WHEN** `AND` combines false with null, and true with null
- **THEN** the results are false and null respectively

#### Scenario: Garbage under null
- **WHEN** a null input row holds an arbitrary data value
- **THEN** the result does not depend on that value

### Requirement: Evaluation order and first error
A generated stage SHALL report the same first error as the scalar evaluators: fallible nodes run in scalar evaluation order, each over the selection the scalar path would use, and the failing row is the lowest selected position. A failed batch MUST publish no result and leave the input selection unchanged.

#### Scenario: First failing row
- **WHEN** a date conversion fails at several selected rows of a batch
- **THEN** the error carries the native message, source span, and position of the lowest failing selected row

#### Scenario: Later filter sees refined selection
- **WHEN** a region filters `c.length > 1000` and then filters a date conversion that would fail only on rows the first filter rejected
- **THEN** no error is raised, as on the scalar path

#### Scenario: No partial publication
- **WHEN** a batch fails during a scalar island after a vector block refined its working mask
- **THEN** the chunk's published selection and projected vectors are unchanged

### Requirement: Selection forms, tails, and slices
A generated stage SHALL accept `ALL`, `INDEXED`, and `BITMASK` selections, sliced and unaligned buffers, and any row count up to the vector capacity. Vector loops SHALL use full-vector bounds and in-range tail masks, and sparse selections SHALL use a scalar selected path.

#### Scenario: Tails
- **WHEN** a batch has a row count that is not a multiple of the species lane count
- **THEN** the tail rows are evaluated, no out-of-range address is formed, and the result equals scalar

#### Scenario: Sparse selection
- **WHEN** the input selection is `INDEXED` or a bitmask below the density threshold
- **THEN** the stage evaluates only the selected positions on its scalar selected path, and the profile counts those rows as scalar-selected

#### Scenario: Sliced buffers
- **WHEN** input vectors are views at a nonzero, unaligned base offset
- **THEN** results equal scalar

### Requirement: Explicit species policy
Every vector block SHALL use an explicitly chosen species from a species policy derived from the running JVM and machine. The policy SHALL be part of the cache key and the explain report.

#### Scenario: Policy recorded
- **WHEN** a stage is compiled
- **THEN** its explain entry names the species of each vector block, and the cache key includes the species policy

### Requirement: String predicates use the byte-string kernels
String equality, inequality, and containment against a constant SHALL use the stage-08 byte-string semantics, ASCII confirmation, and SIMD enablement policy. Other string comparisons SHALL run as scalar lanes with stage-08 byte ordering.

#### Scenario: ASCII equality path
- **WHEN** a filter `t.name = "Jamaica"` runs over an ASCII-confirmed column under a policy that enables the vector path
- **THEN** the string kernel counters record the vector path, and the result equals scalar

#### Scenario: Non-ASCII input
- **WHEN** a containment filter runs over values containing bytes above `0x7F`
- **THEN** the stage-08 non-ASCII routing applies, and the result equals scalar

### Requirement: Canonical cache key
A compiled stage SHALL be cached under a canonical key covering the canonical stage IR, input and output physical schemas and nullability, template and kernel ABI versions, kernel versions, JDK and Vector API versions, species policy, semantic settings, and debug mode. Literal values MUST NOT be part of the key.

#### Scenario: Version change misses
- **WHEN** a kernel descriptor's version changes
- **THEN** a stage using that kernel gets a different key and is compiled again

#### Scenario: Collision safety
- **WHEN** two different keys share a hash value
- **THEN** each lookup returns only the stage compiled for its own full key

### Requirement: Bounded reclaimable cache
The stage cache SHALL be bounded and owned by the database. It SHALL hold only compiled stage factories, never execution buffers or worker state. An evicted stage's class loader SHALL become unreachable once no execution uses it.

#### Scenario: Eviction
- **WHEN** more distinct stages are compiled than the cache capacity
- **THEN** the cache size stays at its bound, and a weak reference to an evicted, unused stage's class loader is cleared after garbage collection

#### Scenario: Shared across connections
- **WHEN** two connections of one database prepare the same query
- **THEN** the second preparation reports a cache hit

### Requirement: Compilation modes
The database SHALL support interpreted, eager, and tiered compilation modes, and interpreted mode SHALL be the default. Interpreted mode SHALL never compile. Eager mode SHALL compile at prepare. Tiered mode SHALL run scalar until a prepared statement reaches an execution-count threshold, then compile. Eager, tiered, and verification modes SHALL stay selectable by explicit configuration.

#### Scenario: Interpreted mode
- **WHEN** a statement is prepared and executed in interpreted mode
- **THEN** no class is compiled and every region runs on the scalar evaluators

#### Scenario: Default mode
- **WHEN** a database is opened with default options, and a statement with an eligible filter region is prepared and executed
- **THEN** no class is compiled, the region's status and cache status are `NOT_COMPILED`, and the result equals the eager-mode result

#### Scenario: Explicit eager mode
- **WHEN** a database is opened with eager mode selected explicitly, and the same statement is prepared
- **THEN** the eligible region is compiled at prepare and runs generated

#### Scenario: Tiered threshold
- **WHEN** a statement with tiered threshold 2 is executed three times
- **THEN** the first two executions run scalar, the third runs generated, and all three results are equal

### Requirement: One stable stage binding per execution
One execution SHALL use one fixed choice of compiled or scalar stage per region for all of its workers and batches. A compilation that completes during an execution MUST NOT affect that execution.

#### Scenario: Concurrent compilation
- **WHEN** a tiered statement is executed concurrently from two connections at the threshold
- **THEN** each execution uses one backend for every batch of a region, and both results equal scalar

### Requirement: Visible compilation failure
A compilation failure SHALL fall back to the scalar evaluators for that region, record the failure reason and compile time, and appear in the explain report and the execution profile. It MUST NOT fail the query.

#### Scenario: Injected compile failure
- **WHEN** the compiler is forced to fail for a region
- **THEN** the query returns the scalar result, the explain report shows the region as fallback with the compile failure reason and its compile time, and the execution profile records the same status and compile time under the region's first operator

#### Scenario: Bounded wait for a compilation
- **WHEN** an execution, a status request, or an explain report needs a statement whose compilation holds its lock for longer than the compile timeout
- **THEN** the execution runs on the bindings published so far, and the status request and report fail with a deterministic error instead of waiting longer

### Requirement: Code generation explain report
A prepared statement SHALL render a code generation report showing, for each pipeline and region: the operators covered, vector blocks and scalar islands with their nodes, species, string paths, selection handling, materialized values, barriers, fallback reasons, cache status, source size, and compile time.

#### Scenario: Benchmark explain
- **WHEN** the code generation report of a benchmark query with a string filter and a date filter is rendered
- **THEN** it lists the region's operators, each block and island, the species, the string path, the cache status, and a nonzero source size

#### Scenario: Deterministic report
- **WHEN** the same statement is prepared twice with a warm cache
- **THEN** both reports are identical except for timing fields

### Requirement: Generated stage profile counters
The execution profile SHALL report, per region, rows evaluated on vector paths, rows evaluated on scalar selected paths, rows evaluated in scalar islands, rows its string nodes compared on the vector and scalar byte paths, and whether the region ran generated or scalar. A row domain with no vector block counts its rows as scalar selected.

#### Scenario: Counters match work
- **WHEN** a generated filter region processes a known number of selected rows
- **THEN** the sum of its vector and scalar-selected row counters equals the number of selected input rows, for 1 and 4 workers

### Requirement: Worker-local state and cleanup
Each worker SHALL create its own stage state from the shared compiled stage. On success, error, cancellation, and timeout, that state SHALL release every buffer it owns exactly once, and the query SHALL return no partial result.

#### Scenario: Cancellation
- **WHEN** an execution running generated stages is cancelled between batches
- **THEN** no further batch is evaluated, and native bytes, leases, and scopes return to their baselines

#### Scenario: Error cleanup
- **WHEN** a generated stage raises a conversion error
- **THEN** the query fails with that error, and no leak is reported

### Requirement: Steady-state allocation budget
A generated stage SHALL allocate no Java object per row and no heap array or native buffer per steady-state batch.

#### Scenario: Allocation budget
- **WHEN** a generated filter and a generated projection run repeatedly over warmed batches
- **THEN** per-thread allocated bytes per batch are within the stage-15 steady-state budget, and the governor records no allocation after the first batch

### Requirement: Differential coverage
Every generated template SHALL be differentially tested against the scalar evaluators and the row reference evaluator over seeded inputs covering nulls, empty and multibyte strings, dates, extreme values, all selection forms, tails, slices, flat and unflat inputs, errors, and multi-worker execution.

#### Scenario: Seeded differential run
- **WHEN** the seeded differential suite runs every template over its input matrix
- **THEN** values, validity, selections, and first errors are identical across generated, scalar, and row reference results

#### Scenario: Verification mode
- **WHEN** a query runs in verification mode
- **THEN** each batch is evaluated by both the generated and scalar paths into separate outputs, and a mismatch fails the query with a diagnostic naming the region and row

### Requirement: SIMD key hashing agrees with scalar hashing
A vector path for hashing node internal-ID keys SHALL produce hashes equal to the scalar native hash for every selected row, and SHALL be enabled by default only on machines whose facts (architecture, JDK feature release, preferred vector size) match a measurement that recorded a benefit.

#### Scenario: Hash equivalence
- **WHEN** a batch of internal-ID keys is hashed by the vector and scalar paths, with and without nulls and for every selection form
- **THEN** every selected hash value is identical

#### Scenario: Policy off
- **WHEN** the policy disables the vector hash path
- **THEN** hash joins use the scalar path, and join results are unchanged

#### Scenario: Unmeasured machine
- **WHEN** the running machine's architecture, JDK feature release, or preferred vector size differs from every measured machine
- **THEN** the vector hash path is off by default

### Requirement: Generated-stage regression coverage
Every expression-stage region of the LDBC regression plans that evaluates an expression and whose nodes are all supported SHALL run as a generated stage in eager mode. Every executable regression plan fragment SHALL return the scalar and row reference results, and every query of the compatibility suite SHALL return its captured native result, with code generation enabled. The LDBC regression plans are a regression set, not an acceptance target.

#### Scenario: Regression regions are generated
- **WHEN** the regression plan fragments that map are executed in eager and verification modes on the benchmark fixture database
- **THEN** every eligible region reports generated execution, each other region reports `EMPTY` or its fallback reason, and every result multiset equals the scalar and row reference results

#### Scenario: Native oracle queries
- **WHEN** the native-oracle pipeline queries are executed in eager and verification modes
- **THEN** every result multiset equals the native oracle result

### Requirement: Generated-stage coverage freeze
The set of generated-stage coverage SHALL equal a pinned set: every combination of scalar operation, first-input physical type, and flatness whose node class is not `UNSUPPORTED`, plus the production source files that use the Vector API. Growing or shrinking either set SHALL fail the pin. This pin SHALL hold until the single-source kernel emitter replaces it with its own coverage rule.

#### Scenario: Pinned coverage
- **WHEN** the coverage pin test classifies every scalar operation over every physical type, flat and unflat, under a species policy that supports every lane type
- **THEN** the set of combinations not classified `UNSUPPORTED` equals the pinned set exactly

#### Scenario: Pinned Vector API users
- **WHEN** the coverage pin test lists the production source files that import the Vector API
- **THEN** the list equals the pinned list exactly

#### Scenario: Operation outside the pinned set
- **WHEN** a region whose predicate uses a scalar operation outside the pinned set is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, the code generation report names the node and the fallback reason, the execution profile records the region as scalar, and the result equals interpreted mode

### Requirement: Generated regions undo selection refinement before the next pull
A generated region that publishes a refined selection SHALL restore each refined group's selection to the one its input published before it pulls the input again, exactly as the scalar filter does. Over a re-emitted unflat batch, every generated mode SHALL return the scalar result.

#### Scenario: Flattened sibling group in every mode
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a.id < b.id RETURN count(*)` runs over the `csr-scan/csr-deletes-db` fixture in interpreted, eager, and tiered modes
- **THEN** every mode returns `17`

#### Scenario: Region over a re-emitted batch
- **WHEN** a generated filter region receives the same unflat batch under several flat tuples
- **THEN** each published selection equals the scalar filter's for that tuple, and the input selection is intact before each pull
