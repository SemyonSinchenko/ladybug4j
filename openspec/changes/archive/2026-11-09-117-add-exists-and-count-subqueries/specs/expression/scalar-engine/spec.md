# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID`; three-valued `AND`; three-valued `NOT`; `IS NOT NULL`; `CONTAINS`; and string-to-date conversion. Results SHALL equal native `v0.22.1` results for the same values.

#### Scenario: Native fixture equivalence
- **WHEN** each implemented function is evaluated over the native expression fixture values
- **THEN** every value and null equals the captured native result

#### Scenario: String ordering
- **WHEN** strings are compared where one is a byte prefix of the other, or where bytes differ above `0x7F`
- **THEN** the order is unsigned byte order, and a proper prefix is less than the longer string

#### Scenario: Internal-ID ordering
- **WHEN** internal IDs with different table IDs and offsets are compared
- **THEN** the order is by table ID first, then offset, both unsigned

#### Scenario: Containment with edge needles
- **WHEN** `CONTAINS` evaluates an empty needle or a needle longer than the value
- **THEN** the results follow the stage-08 byte-string semantics

### Requirement: Three-valued Boolean logic
`AND` SHALL follow the native truth table: false when any operand is a valid false, otherwise null when any operand is null, otherwise true. `NOT` SHALL follow native `Not`: null for a null operand, otherwise the negation. Validity SHALL use Arrow polarity, where a set bit means valid.

#### Scenario: Truth table
- **WHEN** `AND` evaluates all nine combinations of true, false, and null
- **THEN** each result equals the native truth table

#### Scenario: NOT truth table
- **WHEN** `NOT` evaluates true, false, and null
- **THEN** the results are false, true, and null

#### Scenario: NOT as a filter
- **WHEN** a filter evaluates `NOT` over a column holding true, false, and null on different rows
- **THEN** only the false rows remain selected, in their original order

#### Scenario: NOT on every tier
- **WHEN** an expression containing `NOT` runs in interpreted, eager and adaptive execution over all, indexed and bitmask selections, flat and unflat inputs, and sliced buffers
- **THEN** every value, null and selection equals the row reference evaluator's
