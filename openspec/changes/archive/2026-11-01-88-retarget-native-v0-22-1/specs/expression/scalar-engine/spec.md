# Spec Delta

## MODIFIED Requirements

### Requirement: Native evaluator families
Expression evaluation SHALL be organized by the native `v0.22.1` evaluator families: literal, reference, function, case, path, node/rel pattern, lambda parameter, and list lambda. Literal, reference, and function evaluators are implemented. Every other family SHALL exist as a placeholder that fails with a stable unsupported-feature diagnostic when an evaluator is created, before any buffer is allocated.

#### Scenario: Implemented families evaluate
- **WHEN** an expression tree of literals, column references, and implemented functions is evaluated
- **THEN** each node is evaluated by the evaluator of its native family and produces the native result

#### Scenario: Placeholder family fails before allocation
- **WHEN** an evaluator is requested for a case, path, pattern, or lambda expression
- **THEN** creation fails with the stable unsupported-feature diagnostic of that family, and the memory governor records no reservation

### Requirement: Implemented scalar functions
Vector evaluation SHALL implement every overload with a scalar implementation: the six comparisons over `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID`; three-valued `AND`; `IS NOT NULL`; `CONTAINS`; and string-to-date conversion. Results SHALL equal native `v0.22.1` results for the same values.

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

### Requirement: Error messages and context
An evaluation error SHALL carry the native `v0.22.1` message text, unchanged. It SHALL also expose the failing expression's source span and rendered text, and the failing row position, as structured fields. Building the message and context MUST happen only on the failure path.

#### Scenario: Conversion error
- **WHEN** string-to-date conversion fails on `"1990-13-01"`
- **THEN** the message equals the native conversion message for that input, and the error names the expression's source span and rendered text

#### Scenario: No partial publication
- **WHEN** evaluation of a batch fails
- **THEN** no result of that batch is published, the input selection is unchanged, and the evaluator can still be closed without leaks

### Requirement: Aggregate inputs: key hashing
Key hashes SHALL use the native `v0.22.1` hash functions for `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID`, selected by the key's physical type. A key of any other physical type MUST be rejected, even when its layout has the same width as a supported type. A null key hashes to the native null hash. Hashes of several keys SHALL combine left to right with the native combine function.

#### Scenario: Native hash values
- **WHEN** keys of each supported type, including null, negative integers, and strings of one to 25 bytes, are hashed
- **THEN** every hash equals the native hash for that key

#### Scenario: Multi-key combine
- **WHEN** two key vectors are hashed together
- **THEN** each row's hash equals the native combine of the first key's hash with the second key's hash
