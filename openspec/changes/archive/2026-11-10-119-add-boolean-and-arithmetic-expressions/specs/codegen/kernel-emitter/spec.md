# Spec Delta

## MODIFIED Requirements

### Requirement: Null rules belong to the emitter
The emitter SHALL apply each descriptor's null rule identically in both outputs. Propagating rules SHALL skip the definition for a row with a null input and produce null. The three-valued `AND` and `OR` rules SHALL derive validity from both inputs' values and validity. The null-sensitive rule SHALL pass input validity to the definition and produce a valid result.

#### Scenario: Propagating rule skips the body
- **WHEN** `TO_DATE` receives a null input row holding the bytes `"x"`
- **THEN** the result row is null and no error is recorded, in both outputs

#### Scenario: Three-valued AND in both outputs
- **WHEN** `AND` combines false with null, and true with null, through a build-time kernel and a fused stage
- **THEN** both outputs give false and null respectively

#### Scenario: Three-valued OR in both outputs
- **WHEN** `OR` combines true with null, and false with null, through a build-time kernel and a fused stage
- **THEN** both outputs give true and null respectively

#### Scenario: Propagating rule skips a failing body
- **WHEN** `INT64` division receives a null dividend over a zero divisor
- **THEN** the result row is null and no error is recorded, in both outputs

## ADDED Requirements

### Requirement: Arithmetic definitions are checked and non-throwing
Each implemented arithmetic overload SHALL have one per-value definition over `long` operands that detects overflow and zero divisors with plain arithmetic, reports a failure through the error sink, and never throws. Its companion failure method SHALL return the native error for the same operands, choosing between the overflow and the zero-divisor message.

#### Scenario: Definition shape
- **WHEN** the arithmetic definitions are checked by the build
- **THEN** each passes the checked definition shape, takes an error sink as its last argument, and calls no method that throws

#### Scenario: Companion chooses the message
- **WHEN** the division companion is called with divisor zero and with `INT64` minimum over `-1`
- **THEN** it returns the zero-divisor runtime error and the overflow error respectively, with native's messages

#### Scenario: Both outputs agree on failures
- **WHEN** a build-time kernel and a fused stage evaluate the same overflowing and zero-divisor rows
- **THEN** both raise the same error at the same row
