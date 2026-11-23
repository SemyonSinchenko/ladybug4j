## MODIFIED Requirements

### Requirement: One definition per floating operation and type
Every comparison, arithmetic operator, `^` and cast over `FLOAT` and `DOUBLE` SHALL be one per-value definition per operation and type, read by the build-time interpreter kernels, the fused stages and, through the row reference evaluator's independent implementation, the differential tests. The IEEE `FLOAT` and `DOUBLE` equality definitions SHALL serve the `=` overloads and join key equality, and the grouping equality definitions SHALL serve only grouping key equality. Every floating operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented floating overloads and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's result bit patterns and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: Equality definitions are reused
- **WHEN** the version pin is read
- **THEN** it holds one IEEE equality body and one grouping equality body for each of `FLOAT` and `DOUBLE`, the `=` descriptors of both types name the IEEE bodies, and no descriptor names a grouping body

## REMOVED Requirements

### Requirement: Value-semantic row operations are definitions
**Reason**: Its clause "no existing definition body SHALL change" and its scenario "Descriptor versions unchanged" were the promise of the change that introduced these definitions; definition bodies now change under requirement "Definition bodies are versioned" when a recorded divergence from native needs it.
**Migration**: Replaced by "Value-semantic row operations are kernel definitions", which keeps every other rule and adds the grouping equality of `FLOAT` and `DOUBLE`.

## ADDED Requirements

### Requirement: Value-semantic row operations are kernel definitions
The key hash of every scalar leaf key type, the combine step, the IEEE and grouping equality of `FLOAT` and `DOUBLE`, and the order-key value normalization SHALL be per-value kernel definitions with the checked definition shape, extracted with every other body and covered by the body fingerprint. Key equality of the other key types SHALL reuse the comparison definitions. Nested key traversal SHALL compose the leaf and combine definitions through one shared structural implementation.

#### Scenario: Row-operation bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for the hash of every scalar leaf key type, `INT128` and `UINT128` included, for the combine step, for `FLOAT` and `DOUBLE` IEEE equality and grouping equality, and for the order-key normalization of `BOOL`, every signed integer width (`INT8`, `INT16`, `INT32`, `INT64`), every unsigned integer width (`UINT8`, `UINT16`, `UINT32`, `UINT64`), each word of `INT128` and `UINT128`, `FLOAT` and `DOUBLE`

#### Scenario: No version line for traversal
- **WHEN** the version pin is read
- **THEN** it holds no line for structural traversal, which adds no scalar definition, and each integer-width, floating and exact numeric definition has its own line

#### Scenario: Composite hashing reuses leaf definitions
- **WHEN** a nested key is hashed through scalar-position access, selected-vector hashing and a hash-table probe
- **THEN** all paths call the same structural traversal, leaf hashes and combine definition, without reimplementing scalar semantics or adding a nested expression backend
