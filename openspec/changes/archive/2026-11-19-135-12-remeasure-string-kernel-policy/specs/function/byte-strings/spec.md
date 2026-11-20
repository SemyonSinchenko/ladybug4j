## MODIFIED Requirements

### Requirement: Selection, validity, and cancellation integration
String kernels SHALL integrate with the execution selection and validity model: every selection form (`ALL`, `BITMASK` and ordered `INDEXED`) MAY take the vector path where the policy's matrix row for that form chooses it, every path SHALL visit selected rows in ascending row order, null validity SHALL yield null outputs, and kernel entries SHALL be bounded per morsel so callers can interleave cancellation checks. Vector and scalar paths MUST agree on values, validity, selection, and error order. Outputs SHALL stay in the input row domain.

#### Scenario: Selection-form equivalence
- **WHEN** the same predicate evaluates over `ALL`, `BITMASK`, and `INDEXED` selections of the same rows
- **THEN** outputs carry identical values and validity at identical input row positions

#### Scenario: Indexed selections follow the matrix
- **WHEN** a morsel under an `INDEXED` selection is dispatched
- **THEN** the decision comes from the matrix row of its operation, length buckets, `INDEXED` form and null bucket, not from a rule that precedes the matrix

#### Scenario: Cancellation between morsels
- **WHEN** a caller cancels between per-morsel kernel entries
- **THEN** the caller stops without further kernel invocations and no partial output is published

### Requirement: SIMD enablement policy
A checked-in policy SHALL decide vector versus scalar dispatch from the baseline machine and the benchmark matrix — input-length buckets, selection form and density, null density, warmup and sample counts — and SHALL enable a vector path only where the measured median improvement meets a recorded minimum margin, no measured length of the bucket loses by more than that margin, and the vector loop allocates nothing per row; otherwise it selects scalar and records the reason. Rows still marked unmeasured SHALL be justified or revised from the focused hot-path measurement suite, recorded with its exact scope.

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

#### Scenario: Enabled vector rows allocate nothing per row
- **WHEN** warmed vector projections and filters run over `ALL`, `BITMASK` and `INDEXED` selections of values longer than one 512-bit vector
- **THEN** each morsel allocates at most the per-morsel constant of the scalar loops, independent of the row count
