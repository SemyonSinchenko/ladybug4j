# Spec Delta

## MODIFIED Requirements

### Requirement: Value-semantic row operations are definitions
The key hash of every scalar leaf key type, the combine step, the IEEE equality of `FLOAT` and `DOUBLE`, and the order-key value normalization SHALL be per-value kernel definitions with the checked definition shape. Their bodies SHALL be extracted with every other definition and covered by the body fingerprint, so a generated stage can inline them. Key equality of the other key types SHALL reuse the existing comparison definitions, and no existing definition body SHALL change. Nested key traversal SHALL compose those leaf definitions and the combine definition through one shared structural implementation; traversal itself is buffer orchestration, not a new scalar overload.

#### Scenario: Row-operation bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for the hash of every scalar leaf key type, for the combine step, for `FLOAT` and `DOUBLE` equality, and for the order-key normalization of `BOOL`, `INT64` and `INT32`

#### Scenario: Descriptor versions unchanged
- **WHEN** the version pin is compared after this change
- **THEN** every descriptor version line and the body fingerprint are unchanged because structural traversal adds no scalar definition

#### Scenario: Composite hashing reuses leaf definitions
- **WHEN** a nested key is hashed through scalar-position access, selected-vector hashing and a hash-table probe
- **THEN** all paths call the same structural traversal, leaf hashes and combine definition, without reimplementing scalar semantics or adding a nested expression backend
