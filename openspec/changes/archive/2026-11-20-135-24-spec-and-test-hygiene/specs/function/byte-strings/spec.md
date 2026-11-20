## MODIFIED Requirements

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
- **WHEN** a policy row is enabled, disabled, or left unmeasured
- **THEN** the design of the change that set it records the focused measurement or the reason no measurement applies, with machine, JDK, and parameters

#### Scenario: Enabled vector rows allocate nothing per row
- **WHEN** warmed vector projections and filters run over `ALL`, `BITMASK` and `INDEXED` selections of values longer than one 512-bit vector
- **THEN** each morsel allocates at most the per-morsel constant of the scalar loops, independent of the row count
