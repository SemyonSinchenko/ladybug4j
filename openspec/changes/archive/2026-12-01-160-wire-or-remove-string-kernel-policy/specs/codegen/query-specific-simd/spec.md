## MODIFIED Requirements

### Requirement: String predicates use the byte-string kernels
String equality, inequality, ordering, and containment in generated stages SHALL run the same definitions as the scalar evaluators, which use the stage-08 scalar byte-string semantics. Neither backend SHALL choose between string kernel paths.

#### Scenario: ASCII equality path
- **WHEN** a filter `t.name = "Jamaica"` runs generated over an ASCII column
- **THEN** the result equals scalar, and the region runs the same equality definition as the interpreted kernel

#### Scenario: Non-ASCII input
- **WHEN** a containment filter runs over values containing bytes above `0x7F`
- **THEN** the result equals scalar
