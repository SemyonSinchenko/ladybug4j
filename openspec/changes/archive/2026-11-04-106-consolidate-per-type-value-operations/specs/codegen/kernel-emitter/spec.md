# Spec Delta

## ADDED Requirements

### Requirement: Value-semantic row operations are definitions
The key hash of every key type, the combine step, the IEEE equality of `FLOAT` and `DOUBLE`, and the order-key value normalization SHALL be per-value kernel definitions with the checked definition shape. Their bodies SHALL be extracted with every other definition and covered by the body fingerprint, so a generated stage can inline them. Key equality of the other key types SHALL reuse the existing comparison definitions, and no existing definition body SHALL change.

#### Scenario: Row-operation bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for the hash of every key type, for the combine step, for `FLOAT` and `DOUBLE` equality, and for the order-key normalization of `BOOL`, `INT64` and `INT32`

#### Scenario: Descriptor versions unchanged
- **WHEN** the version pin is compared after this change
- **THEN** every descriptor version line is unchanged, and only the body fingerprint differs
