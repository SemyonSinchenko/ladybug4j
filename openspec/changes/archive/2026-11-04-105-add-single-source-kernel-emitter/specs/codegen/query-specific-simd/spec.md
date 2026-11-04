# Spec Delta

## ADDED Requirements

### Requirement: Runs share buffers
A generated stage SHALL partition its nodes into runs, one fused row loop per run, that read and write the same chunk buffers and stage-owned scratch. A new run SHALL start only at a row-domain change, at a flat node that must follow a refinement, or at the per-run node cap. A run boundary MUST NOT convert to or from Arrow vectors, compact the selection, or copy a column.

#### Scenario: One run for one domain
- **WHEN** a stage evaluates an `INT64` comparison, a string ordering comparison, a date conversion, and a `DATE` comparison combined by `AND` over one unflat domain
- **THEN** the explain report shows one run containing every node, and the copy and compaction counters for the execution are zero

#### Scenario: Domain change starts a run
- **WHEN** a region filters two different unflat row domains
- **THEN** the explain report shows one run per domain, and the results equal the scalar evaluators'

## MODIFIED Requirements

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

### Requirement: Trusted generated source
Generated source SHALL be rendered only by the kernel emitter, from validated stage IR, the emitter's loop skeletons, and definition bodies extracted from the committed definition sources. Query text, identifiers, string values, literal values, paths, and arbitrary object text MUST NOT appear in source. Literals, UTF-8 constants, source references, and kernel contexts SHALL live in typed constant slots.

#### Scenario: Hostile literal
- **WHEN** a filter compares a column with the string literal `"\"); System.exit(1); //"`
- **THEN** the rendered source does not contain the literal's bytes or text, the literal is in a constant slot, and the stage returns the scalar result

#### Scenario: Literal values share a class
- **WHEN** two queries differ only in an `INT64` literal value
- **THEN** both use the same generated class with different constant slots

#### Scenario: Only the emitter renders source
- **WHEN** the codegen module's main sources are listed
- **THEN** no class other than the emitter renders generated Java source, and no hand-written template class remains

### Requirement: Generated classes own no state
A generated class SHALL contain no mutable static state, no worker or query state, no buffer, lease, segment, raw address, or storage object in any field. It SHALL be loaded by a class loader that exposes only the permitted runtime packages and the classes the definition bodies import.

#### Scenario: Class field audit
- **WHEN** every generated class of the benchmark plans is inspected by reflection
- **THEN** every static field is a final primitive constant, and no field of any kind has a memory, lease, storage, or buffer type

#### Scenario: Forbidden reference
- **WHEN** a template change makes generated source reference a storage or memory-adapter internal class
- **THEN** compilation fails at class loading, and the region falls back to scalar with the reason recorded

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

### Requirement: Evaluation order and first error
A generated stage SHALL report the same first error as the scalar evaluators through the deferred first-error protocol: each fallible node runs over the rows the scalar path would give it, the reported node is the lowest-numbered failing node in scalar evaluation order, and the row is its lowest failing selected position. A failed batch MUST publish no result and leave the input selection unchanged.

#### Scenario: First failing row
- **WHEN** a date conversion fails at several selected rows of a batch
- **THEN** the error carries the native message, source span, and position of the lowest failing selected row

#### Scenario: Later filter sees refined selection
- **WHEN** a region filters `c.length > 1000` and then filters a date conversion that would fail only on rows the first filter rejected
- **THEN** no error is raised, as on the scalar path

#### Scenario: No partial publication
- **WHEN** a batch fails at a row after earlier rows of the same run refined the working mask and wrote projected values
- **THEN** the chunk's published selection and projected vectors are unchanged

### Requirement: Selection forms, tails, and slices
A generated stage SHALL accept `ALL`, `INDEXED`, and `BITMASK` selections, sliced and unaligned buffers, and any row count up to the vector capacity. It SHALL evaluate exactly the selected positions, in ascending order, through one loop shape for every selection form, and SHALL NOT read an unselected position or form an address outside the batch.

#### Scenario: Tails
- **WHEN** a batch has a row count that is not a multiple of 64
- **THEN** the tail rows are evaluated, no out-of-range address is formed, and the result equals scalar

#### Scenario: Sparse selection
- **WHEN** the input selection is `INDEXED` or a sparse bitmask
- **THEN** the stage evaluates only the selected positions, and the profile counts exactly those rows as generated rows

#### Scenario: Sliced buffers
- **WHEN** input vectors are views at a nonzero, unaligned base offset
- **THEN** results equal scalar

### Requirement: String predicates use the byte-string kernels
String equality, inequality, ordering, and containment in generated stages SHALL run the same definitions as the scalar evaluators, which use the stage-08 scalar byte-string semantics. Generated stages SHALL NOT select a string path per batch.

#### Scenario: ASCII equality path
- **WHEN** a filter `t.name = "Jamaica"` runs generated over an ASCII column
- **THEN** the result equals scalar, and no string kernel path decision is recorded for the region

#### Scenario: Non-ASCII input
- **WHEN** a containment filter runs over values containing bytes above `0x7F`
- **THEN** the result equals scalar

### Requirement: Canonical cache key
A compiled stage SHALL be cached under a canonical key covering the canonical stage IR, input and output physical schemas and nullability, the emitter and kernel ABI versions, kernel versions, the definition body fingerprint, the JDK version, semantic settings, and debug mode. Literal values MUST NOT be part of the key.

#### Scenario: Version change misses
- **WHEN** a kernel descriptor's version changes
- **THEN** a stage using that kernel gets a different key and is compiled again

#### Scenario: Collision safety
- **WHEN** two different keys share a hash value
- **THEN** each lookup returns only the stage compiled for its own full key

### Requirement: Code generation explain report
A prepared statement SHALL render a code generation report showing, for each pipeline and region: the operators covered, the runs with their row domain and nodes, selection handling, materialized values, barriers, fallback reasons, cache status, source size, and compile time.

#### Scenario: Benchmark explain
- **WHEN** the code generation report of a benchmark query with a string filter and a date filter is rendered
- **THEN** it lists the region's operators, each run with its nodes, the cache status, and a nonzero source size

#### Scenario: Deterministic report
- **WHEN** the same statement is prepared twice with a warm cache
- **THEN** both reports are identical except for timing fields

### Requirement: Generated stage profile counters
The execution profile SHALL report, per region, the selected input rows its generated loops evaluated and the batches it evaluated, and whether the region ran generated or scalar.

#### Scenario: Counters match work
- **WHEN** a generated filter region processes a known number of selected rows
- **THEN** its generated-row counter equals the number of selected input rows, for 1 and 4 workers

### Requirement: Differential coverage
Every kernel definition SHALL be differentially tested through the build-time kernels, the fused stages, and the row reference evaluator over seeded inputs covering nulls, empty and multibyte strings, dates, extreme values, all selection forms, tails, slices, flat and unflat inputs, errors, and multi-worker execution.

#### Scenario: Seeded differential run
- **WHEN** the seeded differential suite runs every definition over its input matrix
- **THEN** values, validity, selections, and first errors are identical across fused, build-time kernel, and row reference results

#### Scenario: Verification mode
- **WHEN** a query runs in verification mode
- **THEN** each batch is evaluated by both the generated and scalar paths into separate outputs, and a mismatch fails the query with a diagnostic naming the region and row

## REMOVED Requirements

### Requirement: SIMD blocks and scalar islands share buffers
**Reason**: Change 104 (K3) removed Vector API blocks from query-specific stages, so there are no vector blocks or scalar islands.
**Migration**: Replaced by `Runs share buffers`.

### Requirement: Explicit species policy
**Reason**: Generated stages contain no Vector API code (change 104, K3), so they need no species.
**Migration**: Replaced by `Plain Java generated stages` in `codegen/kernel-emitter`.

### Requirement: Generated-stage coverage freeze
**Reason**: The freeze held only until the single-source kernel emitter existed.
**Migration**: Replaced by `Generated-stage coverage rule` in `codegen/kernel-emitter`.
