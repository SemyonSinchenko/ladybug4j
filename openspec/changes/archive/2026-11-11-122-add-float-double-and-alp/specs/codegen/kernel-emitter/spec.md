# Spec Delta

## MODIFIED Requirements

### Requirement: Value-semantic row operations are definitions
The key hash of every scalar leaf key type, the combine step, the IEEE equality of `FLOAT` and `DOUBLE`, and the order-key value normalization SHALL be per-value kernel definitions with the checked definition shape. Their bodies SHALL be extracted with every other definition and covered by the body fingerprint, so a generated stage can inline them. Key equality of the other key types SHALL reuse the existing comparison definitions, and no existing definition body SHALL change. Nested key traversal SHALL compose those leaf definitions and the combine definition through one shared structural implementation; traversal itself is buffer orchestration, not a new scalar overload.

#### Scenario: Row-operation bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for the hash of every scalar leaf key type, for the combine step, for `FLOAT` and `DOUBLE` equality, and for the order-key normalization of `BOOL`, every signed integer width (`INT8`, `INT16`, `INT32`, `INT64`), every unsigned integer width (`UINT8`, `UINT16`, `UINT32`, `UINT64`), `FLOAT` and `DOUBLE`

#### Scenario: Descriptor versions unchanged
- **WHEN** the version pin is compared after this change
- **THEN** the version line and body of every definition that existed before this change are unchanged, because structural traversal adds no scalar definition; the integer-width and floating definitions added since have their own new lines

#### Scenario: Composite hashing reuses leaf definitions
- **WHEN** a nested key is hashed through scalar-position access, selected-vector hashing and a hash-table probe
- **THEN** all paths call the same structural traversal, leaf hashes and combine definition, without reimplementing scalar semantics or adding a nested expression backend

### Requirement: Arithmetic definitions are checked and non-throwing
Each implemented integer arithmetic overload SHALL have one per-value definition over the Java primitive of its type's width (`byte`, `short`, `int` or `long`, with unsigned types held in the same-width primitive) that detects overflow and zero divisors with plain arithmetic, reports a failure through the error sink, and never throws. Its companion failure method SHALL return the native error for the same operands, choosing between the overflow and the zero-divisor message. Integer casts and casts from a floating type to an integer type SHALL follow the same shape. Floating arithmetic overloads and the other floating casts SHALL be infallible definitions over `float` or `double` without an error sink.

#### Scenario: Definition shape
- **WHEN** the arithmetic definitions are checked by the build
- **THEN** each fallible definition passes the checked definition shape, takes an error sink as its last argument, and calls no method that throws, and each infallible floating definition passes the checked definition shape without an error sink

#### Scenario: Companion chooses the message
- **WHEN** the division companion is called with divisor zero and with `INT64` minimum over `-1`
- **THEN** it returns the zero-divisor runtime error and the overflow error respectively, with native's messages

#### Scenario: Both outputs agree on failures
- **WHEN** a build-time kernel and a fused stage evaluate the same overflowing and zero-divisor rows
- **THEN** both raise the same error at the same row

#### Scenario: Unsigned definitions
- **WHEN** the `UINT64` addition, multiplication, division and comparison definitions are evaluated on operands at and above 2^63
- **THEN** they use unsigned semantics, detect `UINT64` overflow, and agree with the row reference evaluator

#### Scenario: Floating-to-integer cast companion
- **WHEN** the companion of the `DOUBLE`-to-`INT8` cast is called with 300.5 and with NaN
- **THEN** it returns native's overflow messages for those values, with the value in `%f` text, and the message is formatted only on the failure path

## ADDED Requirements

### Requirement: One definition per floating operation and type
Every comparison, arithmetic operator, `^` and cast over `FLOAT` and `DOUBLE` SHALL be one per-value definition per operation and type, read by the build-time interpreter kernels, the fused stages and, through the row reference evaluator's independent implementation, the differential tests. The existing `FLOAT` and `DOUBLE` equality definitions SHALL serve the `=` overloads unchanged. Every floating operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented floating overloads and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's result bit patterns and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: Equality definitions are reused
- **WHEN** the version pin is compared after this change
- **THEN** the `FLOAT` and `DOUBLE` equality bodies are unchanged, and the `=` descriptors of both types name them
