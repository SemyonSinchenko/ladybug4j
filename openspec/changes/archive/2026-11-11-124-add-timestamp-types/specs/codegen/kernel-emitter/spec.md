# Spec Delta

## MODIFIED Requirements

### Requirement: Arithmetic definitions are checked and non-throwing
Each implemented integer arithmetic overload SHALL have one per-value definition over the Java primitive of its type's width (`byte`, `short`, `int` or `long`, with unsigned types held in the same-width primitive, and a 128-bit type as two `long` words) that detects overflow and zero divisors with plain arithmetic, reports a failure through the error sink, and never throws. Its companion failure method SHALL return the native error for the same operands, choosing between the overflow and the zero-divisor message. Integer, 128-bit and decimal casts, decimal arithmetic, casts from a floating type to an integer type, and the multiplying temporal unit conversions SHALL follow the same shape. Floating arithmetic overloads, the other floating casts and the dividing temporal unit conversions SHALL be infallible definitions without an error sink.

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

#### Scenario: Timestamp conversion companion
- **WHEN** the companion of the `TIMESTAMP_MS`-to-`TIMESTAMP` conversion is called with `Long.MAX_VALUE`
- **THEN** it returns `Value 9223372036854775807 * 1000 is not within INT64 range.` with native's overflow exception prefix, formatted only on the failure path; native wraps this value silently, so the failure is beyond native

## ADDED Requirements

### Requirement: One definition per timestamp operation and type
Every cast among `DATE` and the timestamp types SHALL be composed of per-value unit-conversion definitions over `long` and `int`, one per conversion step native uses, read by the build-time interpreter kernels and the fused stages. Timestamp comparisons, hashes and order-key normalization SHALL reuse the `INT64` definitions, because native compares, hashes and orders the stored `INT64` value. Every timestamp operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented timestamp comparisons and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's results and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: No timestamp-specific comparison body
- **WHEN** the definitions are listed
- **THEN** no comparison, hash or order-key definition exists for a timestamp type, and the timestamp comparison kernels resolve to the `INT64` definitions

#### Scenario: No allocation per value
- **WHEN** the allocation-budget test runs steady-state `TIMESTAMP_NS`-to-`TIMESTAMP` and `TIMESTAMP`-to-`DATE` cast kernels over batches
- **THEN** no bytes are allocated per batch
