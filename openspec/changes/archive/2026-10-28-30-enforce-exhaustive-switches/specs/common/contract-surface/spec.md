# Spec Delta

## ADDED Requirements

### Requirement: No default over closed types
A `switch` in main code whose selector's static type is an enum or a sealed type SHALL have no `default` arm, including `case null, default`. Each constant or permitted subtype SHALL be handled by its own label, so adding one makes the build fail at every switch that must handle it.

#### Scenario: Default arm over an enum
- **WHEN** a main-code switch expression or statement over an enum selector, such as `LogicalTypeId` or `ScalarImplementation`, has a `default` arm
- **THEN** the exhaustiveness gate fails naming the source file, line, and selector type

#### Scenario: Default arm over a sealed type
- **WHEN** a main-code pattern switch over a sealed type, such as `LogicalOperator`, `BoundExpression`, or `WalRecord`, has a `default` arm, including one that a guarded case seems to require
- **THEN** the exhaustiveness gate fails naming the source file, line, and selector type

#### Scenario: A new contract constant
- **WHEN** a constant is added to a contract enum such as `PhysicalTypeId`
- **THEN** compilation or the exhaustiveness gate fails at every main-code switch over that enum that does not handle the new constant

### Requirement: Statement switches over enums cover every constant
A `switch` statement in main code over an enum selector SHALL name every constant of the enum in its labels. Constants that need no action SHALL be listed with an empty body.

#### Scenario: Statement switch missing a constant
- **WHEN** a main-code `switch` statement over an enum selector names only some constants and has no `default`
- **THEN** the exhaustiveness gate fails naming the source file, line, selector type, and the missing constants

#### Scenario: Statement switch listing every constant
- **WHEN** a main-code `switch` statement over an enum selector lists every constant, some with empty bodies
- **THEN** the exhaustiveness gate accepts it

### Requirement: Open-domain defaults are explicit
A `default` arm SHALL remain only in a switch over an open domain: a primitive, boxed primitive, `String`, or non-sealed class or interface selector. Such a `default` SHALL throw a deterministic exception or return a value that only means "unknown"; it SHALL NOT return or act as a member of the closed domain.

#### Scenario: Unknown fixed width in a join payload or row buffer
- **WHEN** a hash-join payload or row-buffer column declares a fixed width other than 1, 2, 4, or 8 bytes
- **THEN** the operation fails with a deterministic exception naming the width, instead of copying the value as one byte

#### Scenario: Open-domain switches are not flagged
- **WHEN** the exhaustiveness gate inspects a main-code switch over an `int`, `char`, `String`, or `Object` selector that has a `default` arm
- **THEN** it does not report that switch

#### Scenario: Unknown raw native code in a diagnostic rendering
- **WHEN** a format or WAL inspection report renders a raw native code that no table declares
- **THEN** it renders the same raw-code fallback text as before this change

### Requirement: Raw codes with a closed table are decoded first
A main-code switch over a raw native code whose domain a contract table or a local enum closes SHALL instead switch on that enum after decoding the code once at the read boundary. An unknown code SHALL fail at that boundary with the same error type and text as before this change.

#### Scenario: Storage decoders switch on decoded types
- **WHEN** the catalog, storage-metadata, column, index-key, and WAL payload decoders branch on a physical or logical type
- **THEN** they switch on the contract `PhysicalTypeId` or `LogicalTypeId` with no `default`, not on its native code

#### Scenario: Column predicate kinds
- **WHEN** a column predicate is created, evaluated, or rendered
- **THEN** its comparison kind is an enum carrying the native `ExpressionType` code, every switch over it has no `default`, and the predicate's rendered text and zone-map results are unchanged

#### Scenario: Unknown code at the boundary
- **WHEN** a serialized type, compression, or WAL payload carries a code that no table row declares
- **THEN** decoding fails with a format error and the same diagnostic text as before this change

### Requirement: Exhaustiveness gate
The rules on closed-type switches SHALL be checked by an architecture test that runs in `./gradlew check`, inspects the main sources of every Java subproject except generated sources, and uses only the JDK. The gate SHALL have no allowlist and SHALL add no build or test dependency.

#### Scenario: Gate runs in the standard build
- **WHEN** `./gradlew check` runs on a tree where a main-code switch over an enum or sealed type has a `default` arm
- **THEN** the build fails with the gate's report

#### Scenario: Gate detects its own canaries
- **WHEN** the gate's self-test analyzes in-memory sources containing a `default` over an enum, a `default` over a sealed interface, a statement switch missing a constant, and a `default` over an `int`
- **THEN** it reports exactly the first three, each with its line and selector type

#### Scenario: No new dependency
- **WHEN** the dependency lockfiles and verification metadata are compared with those before this change
- **THEN** they are identical, and no Error Prone or other static-analysis artifact appears
