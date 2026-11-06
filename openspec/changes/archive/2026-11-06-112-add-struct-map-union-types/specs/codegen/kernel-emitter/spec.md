# Spec Delta

## MODIFIED Requirements

### Requirement: One per-value definition per scalar overload
Each implemented scalar overload SHALL have exactly one definition: a public static per-value method over the overload's physical input types. Fixed-width values SHALL be primitives, internal IDs a (table ID, offset) pair of longs, and strings a (segment, offset, length) triple. LIST, ARRAY, STRUCT, MAP and UNION operands and outputs SHALL use bounded borrowed structural access plus primitive positions, resolved from complete types before the loop. A fallible definition SHALL take an error sink as its last argument and SHALL NOT throw for a value error.

#### Scenario: Every overload has its definition
- **WHEN** the kernel descriptors of all implemented scalar overloads are listed
- **THEN** each one names exactly one definition method, and that method exists with the parameter list its physical input types prescribe

#### Scenario: Strings are byte ranges
- **WHEN** the definition of `CONTAINS(STRING, STRING)` is inspected
- **THEN** its parameters are two (segment, offset, length) triples, and no parameter is a `String` or a byte array

#### Scenario: Fallible definitions use the error sink
- **WHEN** the `TO_DATE` definition is evaluated on `"1990-13-01"`
- **THEN** it returns without throwing and the error sink reports one failure

#### Scenario: Structural definition has no ownership
- **WHEN** the definition parameters of a list, struct, map or union operation are inspected
- **THEN** they contain only primitive values and positions, bounded borrowed structural access, existing byte-range arguments and an optional error sink, with no owning vector or per-row Java value object

### Requirement: Structural operations remain single source
Implemented list, struct, map and union operations SHALL have checked per-value definitions and build-time generated selected-row loops. Structural traversal and byte movement SHALL compose existing shared nested operations and scalar leaf definitions. Lambda child expressions SHALL use the same generated kernels as ordinary expressions. A handwritten nested expression interpreter or duplicate leaf semantics SHALL not be introduced.

#### Scenario: Extract definition coverage
- **WHEN** list extraction, struct field extraction or map extraction runs in a generated batch loop and in the independent row reference evaluator
- **THEN** both call the one definition of that operation, including its validation, while their row/null loop handling remains independent

#### Scenario: Shared comparison
- **WHEN** lists, structs, maps or unions are compared in an expression and used as grouping keys
- **THEN** their structural helpers compose the existing shared nested comparison/equality/hash operations and scalar definitions, without a second implementation of leaf semantics

### Requirement: Structural fusion limits are explicit
A list, struct, map or union region requiring child traversal, output growth or lambda row-domain changes beyond the fused ABI SHALL run through its complete generated interpreter with a specific non-empty unfusable reason in EXPLAIN and profiling. Other eligible scalar regions SHALL remain compilable. Structural contexts SHALL never be stored in generated classes or global caches.

#### Scenario: Eager list fallback
- **WHEN** eager execution prepares a LIST_FILTER region requiring a separate child domain
- **THEN** it returns the same result as interpreted mode, reports the child-domain fusion boundary and still compiles independent eligible scalar regions

#### Scenario: Eager struct fallback
- **WHEN** eager execution prepares `STRUCT_PACK` and `MAP_EXTRACT` regions next to an INT64 comparison
- **THEN** results equal interpreted mode, each structural region reports its specific fusion boundary, and the comparison region still compiles

#### Scenario: No unsafe captured state
- **WHEN** generated source and cache metadata for a query containing nested operands are inspected
- **THEN** classes contain no retained views, segments, raw addresses or structural contexts, type-dependent keys distinguish child types and array sizes, and struct field names and union members are resolved per evaluator, so no generated class or cache key depends on them
