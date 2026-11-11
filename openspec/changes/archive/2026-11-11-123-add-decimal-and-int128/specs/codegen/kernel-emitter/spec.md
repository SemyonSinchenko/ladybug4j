# Spec Delta

## MODIFIED Requirements

### Requirement: Value-semantic row operations are definitions
The key hash of every scalar leaf key type, the combine step, the IEEE equality of `FLOAT` and `DOUBLE`, and the order-key value normalization SHALL be per-value kernel definitions with the checked definition shape. Their bodies SHALL be extracted with every other definition and covered by the body fingerprint, so a generated stage can inline them. Key equality of the other key types SHALL reuse the existing comparison definitions, and no existing definition body SHALL change. Nested key traversal SHALL compose those leaf definitions and the combine definition through one shared structural implementation; traversal itself is buffer orchestration, not a new scalar overload.

#### Scenario: Row-operation bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for the hash of every scalar leaf key type, `INT128` and `UINT128` included, for the combine step, for `FLOAT` and `DOUBLE` equality, and for the order-key normalization of `BOOL`, every signed integer width (`INT8`, `INT16`, `INT32`, `INT64`), every unsigned integer width (`UINT8`, `UINT16`, `UINT32`, `UINT64`), each word of `INT128` and `UINT128`, `FLOAT` and `DOUBLE`

#### Scenario: Descriptor versions unchanged
- **WHEN** the version pin is compared after this change
- **THEN** the version line and body of every definition that existed before this change are unchanged, because structural traversal adds no scalar definition; the integer-width, floating and exact numeric definitions added since have their own new lines

#### Scenario: Composite hashing reuses leaf definitions
- **WHEN** a nested key is hashed through scalar-position access, selected-vector hashing and a hash-table probe
- **THEN** all paths call the same structural traversal, leaf hashes and combine definition, without reimplementing scalar semantics or adding a nested expression backend

### Requirement: Arithmetic definitions are checked and non-throwing
Each implemented integer arithmetic overload SHALL have one per-value definition over the Java primitive of its type's width (`byte`, `short`, `int` or `long`, with unsigned types held in the same-width primitive, and a 128-bit type as two `long` words) that detects overflow and zero divisors with plain arithmetic, reports a failure through the error sink, and never throws. Its companion failure method SHALL return the native error for the same operands, choosing between the overflow and the zero-divisor message. Integer, 128-bit and decimal casts, decimal arithmetic, and casts from a floating type to an integer type SHALL follow the same shape. Floating arithmetic overloads and the other floating casts SHALL be infallible definitions over `float` or `double` without an error sink.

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

#### Scenario: Decimal cast companion
- **WHEN** the companion of the `DECIMAL(5, 1)`-to-`DECIMAL(4, 1)` cast is called with the scaled integer 10000
- **THEN** it returns `Decimal Cast Failed: input 1000.0 is not in range of DECIMAL(4, 1)` with native's exception prefix, formatted only on the failure path

## ADDED Requirements

### Requirement: 128-bit definitions are word-split
Every operation whose result is `INT128` or `UINT128` SHALL be defined as two per-value definitions over the operands' `long` words: one returning the result's low word and one returning its high word, the latter taking the error sink when the operation can fail. Both SHALL be pure functions of the operand words, so a kernel or fused stage may evaluate them in either order. Shared 128-bit steps SHALL be qualified calls to one static helper class that allocates nothing.

#### Scenario: Words agree with the reference
- **WHEN** every 128-bit arithmetic and cast definition pair is evaluated over seeded operands with carries, borrows and both signs
- **THEN** the low and high words equal the `BigInteger` result's two's-complement words, and the failure rows equal the reference's

#### Scenario: No allocation per value
- **WHEN** the allocation-budget test runs a steady-state `INT128` addition, multiplication and division kernel over batches
- **THEN** no bytes are allocated per batch

### Requirement: One definition per exact numeric operation and type
Every comparison, arithmetic operator and cast over `INT128`, `UINT128` and `DECIMAL` SHALL be one definition per operation and physical type, read by the build-time interpreter kernels and the fused stages. A decimal definition SHALL take its precision bound and rescaling factor as arguments; it SHALL NOT read the precision or scale per value from the vector. Every exact numeric operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented exact numeric overloads and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's results and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: Decimal definitions are scale-generic
- **WHEN** the definitions of decimal `+` over `INT64` and a decimal-to-decimal cast are listed
- **THEN** one definition serves every precision and scale of that physical type, taking the bound and factor as arguments
