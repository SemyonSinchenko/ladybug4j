## ADDED Requirements

### Requirement: Kernel loops read operands through local copies
The per-row loops of the generated interpreter kernels SHALL read every operand's values, validity, UTF-8 offsets and internal-ID components, and write fixed-width results, only through final local copies of the segments and bases taken once per batch. Fused stages and generated kernels SHALL load a string value's two UTF-8 offsets once per value. A per-value UTF-8 range check against the data region SHALL stay in those loops while some producer writes interior offsets without validating them.

#### Scenario: Per-row kernel loops read local copies
- **WHEN** the generated kernel of a string, internal-ID or fixed-width-output operation is inspected
- **THEN** its per-row evaluation receives the operands' segments, bases and flags and the output's segment and base as parameters read once per batch, and reads no operand or view field per row

#### Scenario: Per-row loops over sliced inputs
- **WHEN** string equality and `CONTAINS`, internal-ID equality, a fallible `INT64 +` with nulls and an `INT128 +` run over input windows at bases 0, 3, 64 and 71 with a partial last word, under `ALL`, `INDEXED` and `BITMASK` selections, in result and filter modes
- **THEN** every selected result and survivor equals the hand-computed value

#### Scenario: One offsets read per string value
- **WHEN** a fused stage with a string column argument is generated
- **THEN** each string argument reads its range once per value, and the range check runs once per value

#### Scenario: Corrupt offsets of a selected row still fail
- **WHEN** a selected string row's offsets leave the data region
- **THEN** evaluation fails with the row's position and publishes no result

#### Scenario: Rewritten loops stay stable under the JIT guards
- **WHEN** the kernel JIT guard warms the per-row kernels (an `INDEXED` selection, a string kernel, an internal-ID kernel and a fallible `+`) and the hot-loop guard runs grouped `COUNT`, `SUM` and `AVG` queries
- **THEN** no guarded method is deoptimized more than twice after warm-up, and every C2 version of a watched grouped loop stays within 16 KB
