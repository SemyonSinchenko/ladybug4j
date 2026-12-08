# Spec Delta

## ADDED Requirements

### Requirement: Aggregate state steps are kernel definitions
The per-value steps of `COUNT_STAR`, `COUNT`, `SUM` and `AVG` (the count steps, a signed and an unsigned integer sum step over the value widened to 64 bits, word-split into the 128-bit state, the floating sum step and the `INT128` and `UINT128` sum steps) SHALL be per-value kernel definitions with the checked definition shape, each with an overflow test definition that the caller evaluates before the step. The interpreted update loops and the generated operator stages SHALL both call them.

#### Scenario: Step bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for each count step, for the signed and unsigned integer sum steps, which serve every integer width, for the floating, `INT128` and `UINT128` sum steps, and for each step's overflow test, each covered by the body fingerprint, as the key hash and order-key normalization bodies are

#### Scenario: Both paths call the step
- **WHEN** the interpreted grouped and one-entry `SUM` loops and a generated aggregate stage over `INT32` are inspected
- **THEN** each calls the same signed sum-step and overflow-test definitions, and no other method adds a value into a sum state

#### Scenario: Overflow test
- **WHEN** the signed sum step's overflow test adds 1 to a state holding the largest `INT128` value
- **THEN** it reports an overflow, and the loop raises native's `INT128` add overflow message

### Requirement: Operator stages call the definition methods
A generated operator stage SHALL compute each key hash, combine, order-key normalization and aggregate step by an `invokestatic` of its definition method, and `MIN` and `MAX` by the comparison definitions, with no per-operation code besides the emitter's loop, null-rule and error skeleton.

#### Scenario: No copied bodies
- **WHEN** the constant pools of the operator stage classes of the benchmark plans are inspected
- **THEN** every hash, normalization, comparison and aggregate step is a call of a definition method, and no class references a processor or storage type
