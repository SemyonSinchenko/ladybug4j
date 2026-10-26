# Spec Delta

## MODIFIED Requirements

### Requirement: Selection, validity, and cancellation integration
String kernels SHALL integrate with the execution selection and validity model: contiguous and bitmap selections MAY take the vector path, ordered indexed selections SHALL dispatch scalar per row, null validity SHALL yield null outputs, and kernel entries SHALL be bounded per morsel so callers can interleave cancellation checks. Vector and scalar paths MUST agree on values, validity, selection, and error order. Outputs SHALL stay in the input row domain.

#### Scenario: Selection-form equivalence
- **WHEN** the same predicate evaluates over `ALL`, `BITMASK`, and `INDEXED` selections of the same rows
- **THEN** outputs carry identical values and validity at identical input row positions

#### Scenario: Cancellation between morsels
- **WHEN** a caller cancels between per-morsel kernel entries
- **THEN** the caller stops without further kernel invocations and no partial output is published

### Requirement: SIMD enablement policy
A checked-in policy SHALL decide vector versus scalar dispatch from the baseline machine and the benchmark matrix — input-length buckets, selection and null density, warmup and sample counts — and SHALL enable a vector path only where the measured median improvement meets a recorded minimum margin, otherwise selecting scalar and recording the reason. Rows still marked unmeasured SHALL be justified or revised from the focused hot-path measurement suite, recorded with its exact scope.

#### Scenario: Policy is checked in and deterministic
- **WHEN** the policy is consulted with the same machine facts and input shape
- **THEN** it returns the same path decision and the decision records the matching matrix row

#### Scenario: Scalar fallback reports its reason
- **WHEN** a shape falls below the margin or has no measured matrix entry
- **THEN** dispatch selects scalar and reports the reason in the kernel counters

#### Scenario: Performance never gates correctness
- **WHEN** the policy selects the scalar path for every shape
- **THEN** all acceptance correctness results still hold with vector paths unused

#### Scenario: Matrix rows trace to measurements
- **WHEN** a policy row is enabled, disabled, or left unmeasured after this change
- **THEN** the design records the focused measurement or the reason no measurement applies, with machine, JDK, and parameters

## ADDED Requirements

### Requirement: Position-preserving string projections
A string kernel that produces a per-row value SHALL write each result at the input row's position in an output vector sharing the input row domain, and SHALL publish the input selection unchanged for that output. Rows outside the selection MUST NOT become logically visible.

#### Scenario: Sparse selection projection
- **WHEN** an equality projection evaluates a `BITMASK` selection of rows 3, 700, and 2,047
- **THEN** results are written at rows 3, 700, and 2,047 of the output, the output's selection equals the input selection, and the compaction counter is zero

#### Scenario: Null rows in projection
- **WHEN** a selected input row is null
- **THEN** the output row at the same position is null

### Requirement: Selection-refining string predicates
A string kernel used as a filter SHALL refine the chunk's selection in the input row domain through the selection writer, keeping exactly the selected rows whose predicate is true and non-null, without copying or compacting column data.

#### Scenario: Filter refines in place
- **WHEN** a `CONTAINS` filter evaluates an `INDEXED` selection
- **THEN** the published selection holds the matching input positions in ascending order and no column bytes are copied

#### Scenario: Filter on all-null or empty input
- **WHEN** every selected row is null or the selection is empty
- **THEN** the published selection is empty and no byte range is examined

### Requirement: Explicit counted compaction
A consumer that requires results compacted into a dense row domain SHALL request compaction explicitly. Every compaction SHALL be recorded with the `COMPACT` reason, its row count, and its copied bytes. String kernels MUST NOT compact implicitly.

#### Scenario: Requested compaction is counted
- **WHEN** a consumer compacts a sparse string-kernel output into a dense vector
- **THEN** the compaction counter records the rows and bytes under the `COMPACT` reason and the dense values equal the selected sparse values in order

#### Scenario: Kernels never compact
- **WHEN** any string projection or filter runs over any selection form
- **THEN** the `COMPACT` counters are unchanged

### Requirement: Single-pass allocation-free kernel dispatch
A string kernel entry SHALL decide its path from batch-level facts available without a separate pass over row bytes, and SHALL NOT rescan the whole vector per batch to confirm encoding. When no producer or cached fact establishes `ASCII`, dispatch SHALL be scalar. Recording a decision MUST NOT build a string per morsel.

#### Scenario: No full-vector rescan
- **WHEN** a predicate evaluates many morsels of one batch whose encoding fact is `UNKNOWN`
- **THEN** no row byte is examined outside the selected rows' predicate evaluation and dispatch is scalar

#### Scenario: Producer-declared ASCII fact
- **WHEN** a producer declares the batch `ASCII` and the policy enables the vector path for the shape
- **THEN** the vector path runs without a confirmation rescan

#### Scenario: Kernel loop allocation budget
- **WHEN** a warmed string projection or filter evaluates many morsels
- **THEN** measured heap allocation per morsel does not grow with row count and includes no `String`
