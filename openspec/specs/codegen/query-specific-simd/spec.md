# query-specific-simd Specification

## Purpose

Executes eligible straight-line filter and projection regions of already mapped physical pipelines as query-specific fused plain-Java stages rendered by the kernel emitter, with the build-time generated kernels as complete fallback and the row reference evaluator as semantic oracle.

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
Each stage IR node SHALL be classified as exactly one of `SCALAR_LANE`, `SCALAR_BATCH`, `SIDE_EFFECT`, or `UNSUPPORTED`. The class SHALL be a deterministic function of the operation, physical input types, the descriptor's fusion facts, and flatness: an unflat node with a fusable definition is `SCALAR_LANE`, a flat one `SCALAR_BATCH`.

#### Scenario: Fixed-width comparison
- **WHEN** an unflat `INT64` column is compared with an `INT64` literal
- **THEN** the node is classified `SCALAR_LANE`

#### Scenario: Fallible conversion
- **WHEN** a string-to-date conversion has an unflat input
- **THEN** the node is classified `SCALAR_LANE`, and with a flat input it is classified `SCALAR_BATCH`

#### Scenario: Species unavailable
- **WHEN** the running JVM reports no vector support for a node's lane type
- **THEN** the node's class is the same as on a JVM with vector support

#### Scenario: Not fusable
- **WHEN** a node's operation has no kernel definition, or its descriptor states a reason that it is not fusable
- **THEN** the node is classified `UNSUPPORTED`, and the reason is recorded

#### Scenario: Deterministic classification
- **WHEN** the same stage IR is classified twice
- **THEN** both classifications are identical

### Requirement: Generated classes own no state
A generated class SHALL contain no mutable static state, no worker or query state, no buffer, lease, segment, raw address, or storage object in any field. It SHALL be defined as a hidden class whose constant pool references only the permitted runtime packages and the definition classes it calls.

#### Scenario: Class field audit
- **WHEN** every generated class of the benchmark plans is inspected by reflection
- **THEN** every static field is a final primitive constant, and no field of any kind has a memory, lease, storage, or buffer type

#### Scenario: Forbidden reference
- **WHEN** an emitter change makes a generated class reference a storage or memory-adapter internal class
- **THEN** the constant-pool audit rejects the class before it is defined, and the region falls back to scalar with the reason recorded

### Requirement: Borrowing stage ABI
A compiled stage SHALL borrow the worker's chunks, vectors, and selections for one call. It MUST NOT close, retain beyond the call, or publish ownership of any argument. Its output and scratch buffers SHALL be owned by the worker-local stage state and released exactly once when that state closes.

#### Scenario: Borrow only
- **WHEN** a generated stage runs over a batch and the worker state is then closed
- **THEN** every lease count equals the count before the stage first ran, and the scope reports no leak

### Requirement: Semantic equivalence with scalar
For every batch, a generated stage SHALL produce the same values, validity, selected positions, selection form, flat results, and per-operator row counts as the scalar evaluators of the same region, which run the build-time kernels.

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
A generated stage SHALL apply each kernel's null rule and the three-valued `AND` and `OR`. A filter SHALL keep only rows whose predicate is valid and true. Values of null inputs MUST NOT influence any result.

#### Scenario: Null is not true
- **WHEN** a filter predicate evaluates to null at a selected row
- **THEN** the row is not selected

#### Scenario: Three-valued AND
- **WHEN** `AND` combines false with null, and true with null
- **THEN** the results are false and null respectively

#### Scenario: Three-valued OR
- **WHEN** `OR` combines true with null, and false with null
- **THEN** the results are true and null respectively

#### Scenario: Garbage under null
- **WHEN** a null input row holds an arbitrary data value
- **THEN** the result does not depend on that value

### Requirement: Evaluation order and first error
A generated stage SHALL fail exactly when the row reference evaluator fails on the same input, with the same error, failing node and failing row (expression/scalar-engine, requirement "Short-circuit evaluation and first error"), and it SHALL report that error through the deferred first-error protocol. Each fallible node SHALL raise only at the rows where the three-valued short-circuit of that requirement needs it: the right operand of `AND` only where the left is true or null, the right operand of `OR` only where the left is false or null, and a `CASE` branch only on its own rows. A stage MAY compute any node at every selected row, guarded or as a dense loop that records failing lanes, provided results and failures at unneeded rows are discarded. A failed batch MUST publish no result and leave the input selection unchanged.

#### Scenario: First failing row
- **WHEN** a date conversion fails at several selected rows of a batch
- **THEN** the error carries the native message, source span, and position of the lowest failing selected row, as the row reference evaluator reports

#### Scenario: Short-circuit in a fused region
- **WHEN** a fused filter `x = 0 OR 10 / x > 1` runs over a batch holding `x` = 0
- **THEN** no error is raised, and the selection equals the row reference evaluator's

#### Scenario: Later filter sees refined selection
- **WHEN** a region filters `c.length > 1000` and then filters a date conversion that would fail only on rows the first filter rejected
- **THEN** no error is raised, as on the scalar path

#### Scenario: No partial publication
- **WHEN** a batch fails at a row after earlier rows of the same run refined the working mask and wrote projected values
- **THEN** the chunk's published selection and projected vectors are unchanged

### Requirement: Selection forms, tails, and slices
A generated stage SHALL accept `ALL`, `INDEXED`, and `BITMASK` selections, sliced and unaligned buffers, and any row count up to the vector capacity. It SHALL produce results for exactly the selected positions, in ascending order, through counted loops chosen once per batch from exact batch facts. It MAY read unselected fixed-width positions within the batch only for operations whose definitions cannot fail, discarding those results; it SHALL NOT read unselected variable-width or offset data, raise an error for an unselected row, or form an address outside the batch.

#### Scenario: Tails
- **WHEN** a batch has a row count that is not a multiple of 64
- **THEN** the tail rows are evaluated, no out-of-range address is formed, and the result equals scalar

#### Scenario: Sparse selection
- **WHEN** the input selection is `INDEXED` or a sparse bitmask
- **THEN** the stage evaluates only the selected positions, and the profile counts exactly those rows as generated rows

#### Scenario: Sliced buffers
- **WHEN** input vectors are views at a nonzero, unaligned base offset
- **THEN** results equal scalar

#### Scenario: Dense evaluation over a bitmask
- **WHEN** a fused region with a total comparison runs over a `BITMASK` selection whose unselected lanes hold arbitrary fixed-width values
- **THEN** the refined selection equals scalar's, and no unselected lane affects the result or raises an error

#### Scenario: Fallible node over a bitmask
- **WHEN** a fused region with a conversion that fails on the value of an unselected lane runs over a `BITMASK` selection
- **THEN** no error is raised for that lane, and the result equals scalar's

### Requirement: String predicates use the byte-string kernels
String equality, inequality, ordering, and containment in generated stages SHALL run the same definitions as the scalar evaluators, which use the stage-08 scalar byte-string semantics. Neither backend SHALL choose between string kernel paths.

#### Scenario: ASCII equality path
- **WHEN** a filter `t.name = "Jamaica"` runs generated over an ASCII column
- **THEN** the result equals scalar, and the region runs the same equality definition as the interpreted kernel

#### Scenario: Non-ASCII input
- **WHEN** a containment filter runs over values containing bytes above `0x7F`
- **THEN** the result equals scalar

### Requirement: Canonical cache key
A compiled stage SHALL be cached under a canonical key covering the canonical stage IR, input and output physical schemas and nullability, the emitter and kernel ABI versions, kernel versions, the definition body fingerprint, the JDK feature release, and the verification (debug) and fault-injection modes. A change to an operation's semantics SHALL reach the key through its kernel version and the definition body fingerprint; the key has no separate semantic settings. Options that do not change the generated code, such as the execution mode and the adaptive threshold, MUST NOT be part of the key, and literal values MUST NOT be part of it.

#### Scenario: Version change misses
- **WHEN** a kernel descriptor's version changes
- **THEN** a stage using that kernel gets a different key and is compiled again

#### Scenario: Inputs that change the code change the key
- **WHEN** two stages differ only in an input's nullability, an input's physical type, the verification mode, or the fault-injection mode
- **THEN** they get different keys

#### Scenario: Settings that do not change the code share a key
- **WHEN** two stages differ only in the execution mode, the adaptive threshold, or a literal value
- **THEN** they get the same key

#### Scenario: Collision safety
- **WHEN** two different keys share a hash value
- **THEN** each lookup returns only the stage compiled for its own full key

### Requirement: Bounded reclaimable cache
The stage cache SHALL be bounded and owned by the database. It SHALL hold only compiled stage factories, never execution buffers or worker state. A compiled stage SHALL be defined as a hidden class, without a class loader of its own, when the compiler yields exactly one class; otherwise it SHALL be loaded by a class loader of its own and the explain report SHALL name that form. An evicted stage's class SHALL become unreachable once no execution uses it.

#### Scenario: Eviction
- **WHEN** more distinct stages are compiled than the cache capacity
- **THEN** the cache size stays at its bound, and neither the cache nor any structure it keeps holds a reference to an evicted stage's factory or class

#### Scenario: Evicted class is collected
- **WHEN** the garbage-collection checks run and a stage evicted while unused is followed by a garbage collection
- **THEN** a weak reference to its class is cleared

#### Scenario: Hidden class
- **WHEN** an eligible filter region is compiled
- **THEN** its stage class is a hidden class, no class loader is created for it, and the explain report shows the class form `HIDDEN`

#### Scenario: Shared across connections
- **WHEN** two connections of one database prepare the same query
- **THEN** the second preparation reports a cache hit

### Requirement: Compilation modes
The database SHALL support interpreted, eager, tiered, and adaptive compilation modes, and interpreted mode SHALL be the default. Interpreted mode SHALL never compile. Eager mode SHALL compile at prepare. Tiered mode SHALL run scalar until a prepared statement reaches an execution-count threshold, then compile. Adaptive mode SHALL compile in the background on its batch trigger. Eager, tiered, adaptive, and verification modes SHALL stay selectable by explicit configuration.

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

#### Scenario: Explicit adaptive mode
- **WHEN** a database is opened with adaptive mode and an adaptive time budget of zero, and a statement whose region evaluates 64 batches over several morsels is executed with one worker
- **THEN** the region requests compilation during the execution, the result equals the interpreted result, and the next execution runs the region generated

### Requirement: One stable stage binding per execution
In interpreted, eager, and tiered modes, one execution SHALL use one fixed choice of compiled or scalar stage per region for all of its workers and batches, and a compilation that completes during an execution MUST NOT affect that execution. In adaptive mode the choice SHALL be fixed per worker and morsel, and SHALL change only as the morsel-boundary switch allows.

#### Scenario: Concurrent compilation
- **WHEN** a tiered statement is executed concurrently from two connections at the threshold
- **THEN** each execution uses one backend for every batch of a region, and both results equal scalar

#### Scenario: Adaptive binding per morsel
- **WHEN** an adaptive execution's region switches on some workers
- **THEN** every morsel of that region is evaluated by one path only, and the region's generated batches plus interpreted batches equal its evaluated batches

### Requirement: Visible compilation failure
A compilation failure SHALL fall back to the scalar evaluators for that region, record the failure reason and compile time, and appear in the explain report and the execution profile. It MUST NOT fail the query.

#### Scenario: Injected compile failure
- **WHEN** the emitter or the class definition is forced to fail for a region
- **THEN** the query returns the scalar result, the explain report shows the region as fallback with the compile failure reason and its compile time, and the execution profile records the same status and compile time under the region's first operator

#### Scenario: Bounded wait for a compilation
- **WHEN** an execution, a status request, or an explain report needs a statement whose compilation holds its lock for longer than the compile timeout
- **THEN** the execution runs on the bindings published so far, and the status request and report fail with a deterministic error instead of waiting longer

### Requirement: Code generation explain report
A prepared statement SHALL render a code generation report showing, for each pipeline and region: the operators covered, the runs with their row domain and nodes, selection handling, materialized values, barriers, fallback reasons, cache status, class size in bytes, and compile time.

#### Scenario: Benchmark explain
- **WHEN** the code generation report of a benchmark query with a string filter and a date filter is rendered
- **THEN** it lists the region's operators, each run with its nodes, the cache status, and a nonzero class size

#### Scenario: Deterministic report
- **WHEN** the same statement is prepared twice with a warm cache
- **THEN** both reports are identical except for timing fields

### Requirement: Generated stage profile counters
The execution profile SHALL report, per region, the selected input rows its generated loops evaluated and the batches it evaluated, and whether the region ran generated or scalar. For an adaptive region it SHALL also report its batches on the build-time kernels, the number of workers that switched, its compile status, its compile time, and its queue wait, as known when production ends.

#### Scenario: Counters match work
- **WHEN** a generated filter region processes a known number of selected rows
- **THEN** its generated-row counter equals the number of selected input rows, for 1 and 4 workers

#### Scenario: Adaptive counters
- **WHEN** an adaptive region switches during an execution with 4 workers
- **THEN** its generated batches plus interpreted batches equal the batches its input produced, its switched-worker count is between 1 and 4, and its compile status is `GENERATED` with a nonzero compile time and a recorded queue wait

#### Scenario: Compile still running at the end
- **WHEN** an adaptive execution ends while its region's compilation is queued or running
- **THEN** the profile reports the region's compile status as `REQUESTED` or `COMPILING`, and its generated-batch counter is zero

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
- **THEN** per-thread allocated bytes per batch are within the steady-state budget of `common/vector-memory`, and the governor records no allocation after the first batch

### Requirement: Differential coverage
Every kernel definition SHALL be differentially tested through the build-time kernels, the fused stages, and the row reference evaluator over seeded inputs covering nulls, empty and multibyte strings, dates, extreme values, floating NaNs, signed zeros and infinities, all selection forms, tails, slices, flat and unflat inputs, errors, and multi-worker execution. Floating values SHALL be compared by bit pattern.

#### Scenario: Seeded differential run
- **WHEN** the seeded differential suite runs every definition over its input matrix
- **THEN** values, validity, selections, and first errors are identical across fused, build-time kernel, and row reference results

#### Scenario: Verification mode
- **WHEN** a query runs in verification mode
- **THEN** each batch is evaluated by both the generated and scalar paths into separate outputs, and a mismatch fails the query with a diagnostic naming the region and row

#### Scenario: Verification compares floating bit patterns
- **WHEN** a region with a `DOUBLE` result runs in verification mode over rows producing NaN, -0.0 and 0.0
- **THEN** the generated and scalar outputs are compared by bit pattern, so equal NaNs match and -0.0 does not match 0.0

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

### Requirement: Generated regions undo selection refinement before the next pull
A generated region that publishes a refined selection SHALL restore each refined group's selection to the one its input published before it pulls the input again, exactly as the scalar filter does. Over a re-emitted unflat batch, every generated mode SHALL return the scalar result.

#### Scenario: Flattened sibling group in every mode
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a.id < b.id RETURN count(*)` runs over the `csr-scan/csr-deletes-db` fixture in interpreted, eager, and tiered modes
- **THEN** every mode returns `17`

#### Scenario: Region over a re-emitted batch
- **WHEN** a generated filter region receives the same unflat batch under several flat tuples
- **THEN** each published selection equals the scalar filter's for that tuple, and the input selection is intact before each pull

### Requirement: Runs share buffers
A generated stage SHALL partition its nodes into runs, one fused row loop per run, that read and write the same chunk buffers and stage-owned scratch. A new run SHALL start only at a row-domain change, at a flat node that must follow a refinement, or at the per-run node cap. A run boundary MUST NOT convert to or from Arrow vectors, compact the selection, or copy a column.

#### Scenario: One run for one domain
- **WHEN** a stage evaluates an `INT64` comparison, a string ordering comparison, a date conversion, and a `DATE` comparison combined by `AND` over one unflat domain
- **THEN** the explain report shows one run containing every node, and the copy and compaction counters for the execution are zero

#### Scenario: Domain change starts a run
- **WHEN** a region filters two different unflat row domains
- **THEN** the explain report shows one run per domain, and the results equal the scalar evaluators'

### Requirement: Background compile service
Each database SHALL own one compile service with a bounded worker pool separate from query workers, a bounded request queue, and a finite per-compile timeout. Requests for one stage cache key SHALL share one compilation. A queued request SHALL be cancelled when every execution waiting for it was cancelled, and every request when the database closes. A full queue, a timeout, or a failure MUST leave the region interpreted and MUST NOT fail the query.

#### Scenario: Deduplicated requests
- **WHEN** two executions of different statements request the same stage cache key while it is queued or compiling
- **THEN** one compilation runs, and both regions are bound to its result

#### Scenario: Compile finishes after the query ends
- **WHEN** an execution that requested a compilation ends before the compilation finishes
- **THEN** the compilation completes and is cached, the ended execution's result equals the interpreted result, and the statement's next execution runs the region generated from its first batch

#### Scenario: Compile timeout
- **WHEN** a compilation runs longer than the compile timeout
- **THEN** the region stays interpreted with the fallback reason `COMPILE_TIMEOUT`, the query returns the interpreted result, and no later execution of the statement waits for that compilation

#### Scenario: Pool saturation
- **WHEN** more regions request compilation than the pool's threads and queue can hold
- **THEN** each rejected region stays interpreted with the status `QUEUE_FULL` in the profile, every query returns the interpreted result, and a later execution of a rejected statement may request again

#### Scenario: Cancellation during compile
- **WHEN** the only execution waiting for a queued compilation is cancelled
- **THEN** the request leaves the queue without compiling, the execution reports cancellation, and native bytes, leases, and scopes return to their baselines

#### Scenario: Database close
- **WHEN** a database is closed while compilations are queued and one is running
- **THEN** queued requests are cancelled, close waits at most the join timeout for the running one, and no compile thread remains alive afterwards

### Requirement: Morsel-boundary switch
When a region's compiled stage is published during an execution in adaptive mode, each worker running that region on the build-time kernels SHALL switch to the compiled stage before the first batch of its next morsel. Every batch of one morsel SHALL run on one path, a worker SHALL switch at most once per region and only from interpreted to generated, and the results SHALL equal a run without a switch.

#### Scenario: Switch in multi-worker execution
- **WHEN** a long adaptive query with an eligible filter and projection region runs with 4 workers and the compiled stage is published while the scan has morsels left
- **THEN** the result multiset equals the interpreted result, at least one worker evaluates batches on both paths, and no morsel has batches on both paths

#### Scenario: Published binding observed once per morsel
- **WHEN** a compiled stage is published while a worker is inside a morsel
- **THEN** the worker finishes that morsel interpreted and runs every batch of its next morsel generated

#### Scenario: Single-morsel pipeline
- **WHEN** a region's pipeline has one morsel and its compilation finishes during the execution
- **THEN** the execution stays interpreted for that region, and the statement's next execution runs it generated

#### Scenario: Verification across a switch
- **WHEN** an adaptive query runs in verification mode and its region switches
- **THEN** every batch after the switch is evaluated by both the generated and scalar paths and compared, and an injected wrong result fails the query with a diagnostic naming the region and row

#### Scenario: Cleanup after a switch
- **WHEN** an execution whose region switched ends by success, error, or cancellation
- **THEN** the interpreted and generated worker states each release every buffer they own exactly once, and no leak is reported

### Requirement: Generated stages write every fixed-width result type
A generated stage SHALL write each fixed-width result and scratch value at its own physical width. An `INT64` result SHALL be written as a 64-bit value, never truncated.

#### Scenario: Projected INT64 arithmetic
- **WHEN** a projection computes `x + 4294967296` over `INT64` values near both 64-bit limits, eagerly and interpreted
- **THEN** every projected value equals the interpreted result

#### Scenario: Arithmetic inside a filter
- **WHEN** a filter `x * 3 > y` is fused
- **THEN** its selection equals the scalar evaluators', and an overflow is raised at the same row

### Requirement: Fused CASE regions
A `CASE` whose result is `BOOL`, `DATE`, `SERIAL`, an integer type from `INT8` to `UINT64`, `DOUBLE` or `FLOAT` SHALL be fusable. When every node of every alternative and of the ELSE is infallible, it SHALL be fused as a branch-free select over computed branch values. Otherwise each per-row branch SHALL run only for the rows that select it, and the stage SHALL report the row reference evaluator's error for the `CASE` (expression/scalar-engine, requirement "CASE errors follow the row reference").

#### Scenario: Branch-free select
- **WHEN** `CASE WHEN x > 0 THEN x ELSE 0 END` is fused
- **THEN** its rendered stage computes every branch value unguarded and selects the result per row without a guarded block per alternative, and its results equal the scalar evaluators'

#### Scenario: Guarded fallible branch
- **WHEN** `CASE WHEN x = 0 THEN 0 ELSE 10 / x END` is fused and run over rows with `x` = 0
- **THEN** no error is raised, and the results equal the scalar evaluators'

#### Scenario: Fused CASE error order
- **WHEN** a fused `CASE` fails in its first alternative's THEN at row 9 and in its ELSE at row 2
- **THEN** it reports the same error, failing node and failing row as the row reference evaluator and the scalar evaluators, the first alternative's error at row 9

#### Scenario: Coverage
- **WHEN** one-node regions for `OR`, `IS NULL`, each implemented arithmetic overload, `^`, each integer and floating cast and a fixed-width `CASE` of every fusable result type are compiled with flat and unflat inputs
- **THEN** each region compiles, runs generated, and returns the scalar evaluators' result

### Requirement: CASE forms that stay scalar
A `CASE` whose result is not `BOOL`, `DATE`, `SERIAL`, an integer type from `INT8` to `UINT64`, `DOUBLE` or `FLOAT` SHALL run on the scalar evaluators with a stated reason; an `INTERNAL_ID` result has its own reason, because generated stages do not write internal IDs. A `CASE` with a fallible flat node in a branch after its first WHEN SHALL also stay scalar, because a flat node runs once per batch, outside the rows of its branch; the first WHEN runs over every row of the `CASE`, so its flat nodes MAY fail in a fused stage. An `AND` or `OR` whose right operand may raise SHALL be fused as the guarded `CASE` `CASE WHEN NOT l THEN false ELSE l AND r END` (`CASE WHEN l THEN true ELSE l OR r END`) whose ELSE reads the left operand's nodes from the first WHEN (change 135.15); a flat right operand that may raise therefore keeps the region scalar with the same reason. A malformed `CASE` node SHALL fail stage IR validation.

#### Scenario: String result falls back
- **WHEN** a `CASE` with a `STRING` result is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, and the explain report names the node and the reason

#### Scenario: Internal-ID result falls back
- **WHEN** a `CASE` with an `INTERNAL_ID` result is lowered
- **THEN** its node is unsupported with the reason `CASE result is an internal ID, which generated stages do not write`

#### Scenario: Fallible flat branch falls back
- **WHEN** a `CASE` over an unflat column has the flat THEN `10 / 0`
- **THEN** its node is unsupported with the reason `CASE branch can fail outside the rows it produces`

#### Scenario: Malformed CASE node
- **WHEN** a stage IR holds a `CASE` node with an even input count, a non-`BOOL` condition, a recorded nullability that differs from its results', or branches whose nodes are not in `CASE` order
- **THEN** validation fails naming the node and the violated invariant

#### Scenario: Fallible flat right operand of a short-circuit falls back
- **WHEN** a filter `DATE(a) < d AND DATE(f) < d` over an unflat `a` and a flat `f` is prepared in eager mode
- **THEN** the region runs on the scalar evaluators with the reason `CASE branch can fail outside the rows it produces`, and a batch whose left operand is false at every row raises no error although `f` is not a date

#### Scenario: Fallible flat left operand of a short-circuit is fused
- **WHEN** a filter `DATE(f) < d AND DATE(a) < d` over a flat `f` and an unflat `a` is prepared in eager mode
- **THEN** the region is generated, and it reports the row reference evaluator's error whether `f` or `a` fails

### Requirement: Parameters are execution constants
A query parameter in a generated region SHALL read its value from a typed constant slot filled for each execution. The cache key SHALL contain the parameter's slot type and never its value, and a parameter node SHALL NOT be merged with a literal or another parameter. Parameter values MUST NOT appear in a generated class.

#### Scenario: Values share a class across executions
- **WHEN** a prepared statement whose fused filter compares a column with `$id` runs with `id` = 1 and then `id` = 2, both `INT64`
- **THEN** both executions use the same generated class with no second compilation, and each returns the rows for its own value

#### Scenario: Hostile string parameter
- **WHEN** a string parameter's value contains quotes, backslashes, `*/` and Java source text
- **THEN** the generated class does not contain the value, and the result equals the scalar evaluator's

#### Scenario: Parameter type is part of the key
- **WHEN** the same query text runs once with an `INT64` parameter and once with a `STRING` parameter in a fusable position
- **THEN** the two regions have different cache keys

### Requirement: Integer widths in generated stages
Generated stages SHALL read, compute and write every integer type from `INT8` to `UINT64` and `SERIAL` in its own width, with slot types for 1-, 2-, 4- and 8-byte integers. Signedness SHALL be part of the node's operation, not of its slot type, and SHALL be part of the stage cache key through the operation. Literal and parameter slots of these types SHALL hold their values in the same-width primitive.

#### Scenario: Narrow filter and projection
- **WHEN** `MATCH (n:T) WHERE n.u8 > CAST(100 AS UINT8) RETURN n.i16 * n.i16` is run in eager mode over values above 127 and with overflowing products
- **THEN** the filter and projection run generated, the filter compares unsigned, and values and errors equal the scalar evaluators'

#### Scenario: Signedness separates cache keys
- **WHEN** the same expression shape is compiled over `INT8` and over `UINT8` columns
- **THEN** the two regions have different stage cache keys and are compiled separately

### Requirement: Floating types in generated stages
Generated stages SHALL read, compute and write `FLOAT` and `DOUBLE` values as Java `float` and `double` in their own width, with a slot type for each, so a `FLOAT` value is never widened to `double` between two `FLOAT` operations. Literal and parameter slots of these types SHALL hold the value's exact bit pattern. The slot type SHALL be part of the stage cache key.

#### Scenario: Floating filter and projection
- **WHEN** `MATCH (n:T) WHERE n.d < 0.5 RETURN n.f * n.f, n.d / n.i64` is run in eager mode over rows holding NaN, -0.0, infinities and zero divisors
- **THEN** the filter and projection run generated, the filter drops NaN rows as the IEEE `<` of expression/scalar-engine requirement "Floating comparisons are IEEE" does, where native's `<` selects them, and result bit patterns equal the scalar evaluators'

#### Scenario: Floating type separates cache keys
- **WHEN** the same expression shape is compiled over `FLOAT` and over `DOUBLE` columns
- **THEN** the two regions have different stage cache keys and are compiled separately

#### Scenario: Floating constants keep their bits
- **WHEN** a region with the `DOUBLE` parameter -0.0 and the literal `1e400` is compiled
- **THEN** the constant slots hold -0.0 and +inf exactly, and the generated class contains neither value in its constant pool or code

### Requirement: Exact numeric types in generated stages
Generated stages SHALL compute `DECIMAL` values in the Java primitive of their physical type, and `INT128` and `UINT128` values as pairs of `long` words in a slot type of their own. A `DECIMAL` with precision 18 or less SHALL never be widened to 128 bits unless its operation's bound result type is 128-bit. A decimal's precision bound and rescaling factor, and the operand factors of an exact comparison of mismatched exact types, SHALL be compile-time constants of the stage, and the logical type, precision and scale SHALL be part of the stage cache key.

#### Scenario: Decimal filter and projection
- **WHEN** `MATCH (n:T) WHERE n.d > n.e RETURN n.d + n.e, -n.d` is run in eager mode with `d` a `DECIMAL(9, 2)` and `e` a `DECIMAL(9, 4)`
- **THEN** the filter and projection run generated over `DECIMAL(11, 4)` and `DECIMAL(12, 4)` operands, native's comparison type and the sum type of binder/query-binding requirement "Decimal arithmetic result types", the comparison's rescaling of `d` is a multiplication by the constant 100, no 128-bit slot is used, and results and errors equal the scalar evaluators'

#### Scenario: 128-bit arithmetic generated
- **WHEN** `MATCH (n:T) WHERE n.big > 0 RETURN n.big * 3, n.big + n.i64` is run in eager mode over values with carries between words and an overflowing row
- **THEN** the filter and projection run generated, results equal the scalar evaluators', and the overflow is raised at the same row

#### Scenario: Precision and scale separate cache keys
- **WHEN** the same expression shape is compiled over `DECIMAL(9, 2)` and over `DECIMAL(9, 3)` columns
- **THEN** the two regions have different stage cache keys and different constants

#### Scenario: Exact numeric constants
- **WHEN** a region with an `INT128` parameter of 2^100 and a folded `DECIMAL(5, 2)` constant is compiled
- **THEN** the constant slots hold the exact words and scaled integer, and the generated class contains neither value in its constant pool or code

#### Scenario: Mixed exact comparisons generated
- **WHEN** an `INT128` column is compared with a `UINT128` column and a `DECIMAL(38, 2)` column with a `DECIMAL(38, 20)` column, as a filter and as a projection in eager mode
- **THEN** the comparisons run generated, and results equal the scalar evaluators' and the exact comparison of the values

### Requirement: Timestamp types in generated stages
Generated stages SHALL compute timestamp values in `long` slots and `DATE` values in `int` slots, and SHALL call the unit-conversion definitions of their casts in the fused run. The logical type, and so the unit, SHALL be part of the stage cache key. A timestamp constant SHALL be held in a typed constant slot.

#### Scenario: Mixed-unit filter
- **WHEN** `MATCH (n:T) WHERE n.d < n.ts AND n.ns >= n.ts RETURN CAST(n.ns AS DATE)` is run in eager mode with `d` a `DATE`, `ts` a `TIMESTAMP` and `ns` a `TIMESTAMP_NS`
- **THEN** the filter and projection run generated over native's common types, with the casts of `d` and `ns` fused into the run, and results and errors equal the scalar evaluators'

#### Scenario: Units separate cache keys
- **WHEN** the same expression shape is compiled over `TIMESTAMP_MS` and over `TIMESTAMP_SEC` columns
- **THEN** the two regions have different stage cache keys

#### Scenario: Timestamp constants
- **WHEN** a region comparing a column with `timestamp('2024-06-01 00:00:00')` and with a `TIMESTAMP_TZ` parameter is compiled
- **THEN** the constant slots hold the stored values, and the generated class contains neither value in its constant pool or code

### Requirement: Interval values in generated stages
Generated stages SHALL carry an `INTERVAL` as its two words through columns, constant slots, run locals, batch slots and scratch, and SHALL agree with the interpreter on values, spelling, nulls, selections and errors. A `CASE` with an `INTERVAL` result SHALL stay on the scalar evaluators under "CASE forms that stay scalar", with the reason visible.

#### Scenario: Generated and interpreted agreement
- **WHEN** a filter and projection using every interval operator run with generated and interpreted execution over flat, unflat, sliced and selected inputs
- **THEN** both produce the same values, the same two words for each result, the same nulls and the same first error

#### Scenario: Parameter in a fused stage
- **WHEN** a fused stage reads an `INTERVAL` parameter
- **THEN** it reads both words from its constant slot, and a second execution with another value returns that value's results

#### Scenario: CASE result falls back
- **WHEN** a `CASE` with an `INTERVAL` result is lowered
- **THEN** its node is unsupported, the region runs on the scalar evaluators, and the explain report names the node and the `INTERVAL` result

### Requirement: Trusted generated bytecode
Generated stage classes SHALL be emitted only by the kernel emitter, as bytecode through the JDK ClassFile API, from validated stage IR, the emitter's loop skeletons, and calls of committed definition methods. Query text, identifiers, string values, literal values, paths and object text MUST NOT appear in a generated class. Literals, UTF-8 constants, source references and kernel contexts SHALL live in typed constant slots. No source compiler SHALL be on the runtime path.

#### Scenario: Hostile literal
- **WHEN** a filter compares a column with the string literal `"\"); System.exit(1); //"`
- **THEN** the class bytes do not contain the literal's bytes or text, the literal is in a constant slot, and the stage returns the scalar result

#### Scenario: Literal values share a class
- **WHEN** two queries differ only in an `INT64` literal value
- **THEN** both use the same generated class with different constant slots

#### Scenario: Only the emitter emits classes
- **WHEN** the codegen module's main sources are listed
- **THEN** no class other than the emitter builds generated class bytes, no hand-written template class remains, and no runtime dependency compiles Java source

### Requirement: Eligibility, bytecode budget and scalar fallback
A region SHALL run as a generated stage only when every node has a supported class and the stage fits the bytecode budget: no method of its class over 8,000 bytes of code, the size above which C2 does not compile a method. Any other region SHALL run on the scalar evaluators unchanged, with a recorded fallback reason. Fallback MUST never change results or fail the query.

#### Scenario: Unsupported node
- **WHEN** a region contains a node classified `UNSUPPORTED`
- **THEN** the region runs on the scalar evaluators, and the explain report names the node and the fallback reason

#### Scenario: Bytecode budget exceeded
- **WHEN** a run method of a region's stage exceeds the bytecode budget even with its set-bit loop only
- **THEN** the region runs on the scalar evaluators with the fallback reason `BYTECODE_BUDGET`

#### Scenario: Region without expressions
- **WHEN** a region evaluates no expression, such as a projection that only passes references through
- **THEN** nothing is compiled, its operators run unchanged, and it reports the status `EMPTY`

### Requirement: Adaptive compile trigger by measured time
In adaptive mode a region or operator stage SHALL start on the build-time kernels or the interpreted operator and SHALL request its compilation once the measured time its own scalar operators or its own per-batch operator work spent on interpreted batches, without the input they pulled, summed over every execution of its prepared statement, reaches the adaptive time budget (default 200 ms). A cached stage SHALL start generated. Adaptive mode MUST NOT compile at prepare or make an execution wait.

#### Scenario: Short query never compiles
- **WHEN** a statement whose eligible region spends less interpreted time than the budget is executed once in adaptive mode
- **THEN** no compilation is requested, every batch runs on the build-time kernels, and the result equals the interpreted result

#### Scenario: Long execution requests compilation
- **WHEN** an execution's eligible region spends more interpreted time than the budget in adaptive mode
- **THEN** exactly one compilation is requested for the region during that execution, and the execution does not wait for it

#### Scenario: Time accumulates over executions
- **WHEN** a prepared statement whose region spends 40 % of the budget per execution under a deterministic test clock is executed three times in adaptive mode
- **THEN** the third execution requests the compilation, and the first two request none

#### Scenario: Stage already cached
- **WHEN** a statement is prepared in adaptive mode while the stage cache holds a successfully compiled stage for its region's key
- **THEN** the region runs generated from its first batch, and no compilation is requested

#### Scenario: Prepare does not compile
- **WHEN** a statement with an eligible region is prepared in adaptive mode on a cold cache
- **THEN** no source is rendered or compiled at prepare, and the explain report shows the region eligible with cache status `NOT_COMPILED`, its measured time and its budget

#### Scenario: Operator stage measures only its own work
- **WHEN** a hash-join probe whose input pipeline is slow and whose own probe work is below the budget runs in adaptive mode under a test clock
- **THEN** no compilation is requested for the probe's stage, and the profile shows only the probe's own measured time

### Requirement: Measured time without per-row cost
The measured time SHALL be taken with one clock read pair per interpreted batch around the region's scalar operators and one per input pull, accumulated in worker-local primitives, and added to the region's shared total at most once per morsel or per 1 024 batches. The profile SHALL report each adaptive region's measured time.

#### Scenario: Measured time in the profile
- **WHEN** an adaptive region runs interpreted batches under a test clock
- **THEN** the profile reports the same measured time for every execution of the statement, and the region line shows it as `interpretedTime`

#### Scenario: Steady-state allocation
- **WHEN** a warmed adaptive region evaluates further interpreted batches
- **THEN** the batches allocate no heap beyond the allocation tolerance

### Requirement: Operator stages for hash, aggregate and top-k operators
The hash aggregate and distinct sinks, the simple aggregate sink, the hash-join build sink, the hash-join probe of every join mode, and the top-k sink SHALL each be able to run their per-type row work as a generated operator stage, lowered after pipeline cutting from the operator's key, aggregate and order schema. The operator SHALL stay a visible physical operator, and the physical plan explain text SHALL be identical in every compilation mode.

#### Scenario: Each operator gets a stage
- **WHEN** a grouped aggregate, a `DISTINCT`, an ungrouped aggregate over a computed argument, an inner, left, mark and count hash join, and an `ORDER BY ... LIMIT` are prepared in eager mode over supported types, with the optimizer rule `GeneratedTopK` enabled
- **THEN** the code generation report lists an operator stage for each aggregate, distinct, build, probe and top-k sink with status `GENERATED`, and the physical plan explain text equals the interpreted mode's

#### Scenario: Full sort keeps its interpreted path
- **WHEN** an `ORDER BY` without a limit, or one whose window overflows, is prepared in eager mode
- **THEN** no operator stage is built for its sink, and the report shows no stage line for it

### Requirement: Ungrouped aggregates update interpreted unless fused
An ungrouped aggregate SHALL update its aggregates through the interpreted one-entry paths unless its argument is fused (requirement "Fused aggregate arguments"); its `DISTINCT` arguments SHALL still be hashed by a stage.

#### Scenario: Ungrouped aggregate over columns keeps its interpreted update
- **WHEN** `MATCH (n:T) RETURN min(n.x), max(n.x), sum(n.x)`, whose arguments are plain columns, is prepared in eager mode
- **THEN** no operator stage is built for its sink, and the report shows no stage line for it

### Requirement: Top-k stage is opt-in
The top-k sink SHALL get a generated stage only when its order-by carries the mark of the opt-in optimizer rule `GeneratedTopK`; an unmarked top-k sink SHALL run its interpreted pre-filter and encode in every compilation mode.

#### Scenario: Top-k stage needs the rule
- **WHEN** an `ORDER BY ... LIMIT` is prepared in eager mode without `GeneratedTopK`, and again with it
- **THEN** without the rule no operator stage is built for its sink and the report shows no stage line for it; with the rule the report shows `TOPK` with status `GENERATED`; both return the same rows

### Requirement: Operator stages borrow the operator's worker state
An operator stage SHALL read and write the operator's own worker-local state (hash-table partitions, aggregate state areas, key and row buffers, top-k runs) in the layout the interpreted operator uses, and SHALL own no state of its own beyond scratch arrays sized at worker setup. Table mechanics with no per-type work SHALL run the one shared implementation on both paths.

#### Scenario: Same state after the same batches
- **WHEN** the same batches are consumed by one worker's sink once interpreted and once generated
- **THEN** both workers hold byte-identical entry hashes, key buffers and aggregate state areas, and the same top-k run rows in the same order

#### Scenario: Borrow only
- **WHEN** an execution whose sinks and probe run generated ends by success, error or cancellation
- **THEN** every lease count equals the count before the stages first ran, and the scope reports no leak

### Requirement: Fused aggregate arguments
When the expression region that directly feeds a hash or simple aggregate computes a column used only as the argument of non-`DISTINCT` aggregates, the argument's chunk is the sink's only unflat input chunk, and no filter of the region follows the projection, the aggregate's operator stage SHALL include that region and SHALL compute the argument inside its update loop without writing it to a vector. A column that fails one of these conditions SHALL stay written.

#### Scenario: Argument is not materialized
- **WHEN** `MATCH (t:T) RETURN t.g, sum(t.amount * $fx), sum(CASE WHEN t.x > 0 THEN t.x ELSE 0 END)` runs in eager mode
- **THEN** the report shows both argument expressions inside the aggregate's stage, the projected argument columns are never written, and the results equal the interpreted results

#### Scenario: Shared column stays materialized
- **WHEN** a projected column is both a group key and an aggregate argument
- **THEN** the region writes the column, and the aggregate stage reads the written column

### Requirement: Fused unit
The region and the aggregate stage of fused arguments SHALL be compiled, bound and switched as one unit: a worker's sink SHALL update fused exactly on the batches its region evaluates generated, and a region that falls back SHALL make the unit interpreted.

#### Scenario: Adaptive switch keeps results
- **WHEN** a grouped aggregate with fused arguments runs in adaptive mode with a zero time budget until its region runs generated
- **THEN** every execution, before and after the switch, returns the interpreted rows

#### Scenario: Region fallback covers the sink
- **WHEN** a fused argument contains a node without a generated form
- **THEN** the region and the aggregate both run interpreted, and the report shows the region's fallback reason on both lines

### Requirement: Operator stage error order
A generated operator stage SHALL fail exactly when the interpreted operator fails on the same input, with the same error. An error of a fused aggregate argument SHALL outrank an aggregate overflow of the same batch, as the interpreted projection raises before the update runs, and among overflows the first in state-area order SHALL be reported.

#### Scenario: Argument error outranks an overflow
- **WHEN** a batch overflows `SUM` at row 10 and its fused argument `10 / x` fails at row 50
- **THEN** the generated stage reports the division error of row 50, as the interpreted path does

#### Scenario: Overflow order
- **WHEN** several entries of one batch overflow in a generated grouped `SUM` and `COUNT`
- **THEN** the overflow reported equals the interpreted path's, the first in area order and sums before counts within an area

### Requirement: Operator stages follow the compilation modes
Operator stages SHALL follow the interpreted, eager, tiered and adaptive modes of regions. In adaptive mode an operator stage SHALL be requested by the measured-time trigger over the operator's own per-batch work, and SHALL be adopted by a worker only at a morsel boundary. Compilation never happens in interpreted mode, and a fallback MUST NOT change results or fail the query.

#### Scenario: Short query never compiles an operator stage
- **WHEN** a grouped aggregate whose sink spends less time than the adaptive budget runs once in adaptive mode
- **THEN** no compilation is requested and every batch runs the interpreted sink

#### Scenario: Switch at a morsel boundary
- **WHEN** an aggregate sink's stage is published while 4 workers consume a scan with morsels left in adaptive mode
- **THEN** each worker adopts it at a morsel boundary into the same worker state, no morsel runs on both paths, and the result equals the interpreted result

#### Scenario: Unsupported schema falls back
- **WHEN** an aggregate's key or argument type, or a fused argument node, has no generated form
- **THEN** the operator runs interpreted, and the report names the operator and the fallback reason

### Requirement: Operator stage verification
In verification mode each generated operator stage SHALL be checked against the interpreted operator on every batch: key hashes per tuple, the top-k pre-filter's kept rows and encoded records, and the aggregate update by running both updates from the same entry state and comparing every entry's resulting state and any overflow, keeping the interpreted result. A mismatch SHALL fail the query with a diagnostic naming the operator.

#### Scenario: Injected wrong aggregate result
- **WHEN** a grouped aggregate runs in verification mode with the wrong-result fault injected into its stage
- **THEN** the query fails with a verification error naming the aggregate operator

#### Scenario: Clean verification run
- **WHEN** the LDBC regression plan fragments and the aggregate, distinct, join and top-k native-oracle queries run in eager and verification modes
- **THEN** every result multiset equals the interpreted and native results, and no verification error is raised

### Requirement: Operator stage cache key, report and profile
An operator stage's cache key SHALL cover the operator kind, its key, argument and order schema with types and nullability, the aggregate functions with their `DISTINCT` flags, sort directions and null placement, fused argument nodes, and every input of the region cache key. The report and the profile SHALL show each operator stage's status, cache status, class size, compile time and generated rows.

#### Scenario: Schema separates keys
- **WHEN** the same grouped query is compiled with `min(x)` and with `max(x)`, and a top-k ascending and descending
- **THEN** each pair has different cache keys

#### Scenario: Generated rows counted
- **WHEN** a generated aggregate sink consumes 10,000 selected rows with 1 and with 4 workers
- **THEN** the profile reports 10,000 generated rows for the operator stage

### Requirement: Operator stage allocation
A generated operator stage SHALL allocate no Java object per row and no heap array or native buffer per steady-state batch; allocation SHALL happen only where the interpreted operator allocates, at chunk, directory, run and string-store growth.

#### Scenario: Sink and probe budgets
- **WHEN** warmed generated aggregate, distinct, build, probe and top-k stages process further same-shape batches
- **THEN** per-thread allocated heap bytes per batch stay within the shell budget of the interpreted operator's allocation test
