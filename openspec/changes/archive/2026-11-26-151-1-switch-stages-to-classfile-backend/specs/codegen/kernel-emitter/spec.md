## ADDED Requirements

### Requirement: Fused stages call the definition methods
A fused query stage SHALL compute each node by an `invokestatic` of the node's definition method, the same static method the build-time kernels call. It SHALL contain no per-operation code other than those calls and the emitter's loop, null-rule and error skeleton, and SHALL NOT copy a definition's body.

#### Scenario: Operation comes from the definition
- **WHEN** a fused stage for `p.id < 100` is emitted
- **THEN** its run method calls the `INT64` less-than definition method, and contains no comparison instruction of its own for that operation

### Requirement: Definition methods resolve exactly
The emitter SHALL resolve each definition method by its owner class, its name, and the parameter and return types of the node's physical types. A definition that does not resolve to exactly one public static method SHALL fail the region with the fallback reason `EMIT_FAILED`.

#### Scenario: Unresolvable definition fails the region
- **WHEN** a descriptor names a definition method that does not exist with the node's parameter types
- **THEN** the region runs on the scalar evaluators with the reason `EMIT_FAILED`, and the result equals interpreted mode

### Requirement: Plain Java generated stage classes
Fused stages and build-time kernels SHALL be plain Java: no Vector API type, species, or mask SHALL appear in the build-time kernels' source or in the constant pool of a fused stage's class. A generated stage SHALL be one class per region. A Vector API kernel SHALL be added only as a separate hand-written kernel with a decision record.

#### Scenario: No Vector API in generated code
- **WHEN** the class bytes of the fused stages of the codegen test regions and every build-time kernel source are scanned
- **THEN** none references `jdk.incubator.vector`

### Requirement: Loop flavours from exact batch facts
A generated stage's loop flavour SHALL be chosen once per batch from exact facts of that batch: the flatness of each input, whether each input may hold nulls, the selection form, and the selection's exact count or density over the batch. A flavour SHALL NOT be chosen per row. A choice made from an estimate rather than from an exact batch fact SHALL exist only with a decision record in `docs/not-for-humans/kernel-decisions.md` that shows its measured win over the exact-fact choice.

#### Scenario: One form per region
- **WHEN** a fused filter region runs over a dense `ALL` batch and then over a sparse `BITMASK` batch
- **THEN** both batches run loops of the same generated region class, each chosen from the batch's exact facts, which may include its exact selected count, and the results equal the scalar evaluators'

## MODIFIED Requirements

### Requirement: Structural fusion limits are explicit
A list, struct, map or union region requiring child traversal, output growth or lambda row-domain changes beyond the fused ABI SHALL run through its complete generated interpreter with a specific non-empty unfusable reason in EXPLAIN and profiling. Other eligible scalar regions SHALL remain compilable. Structural contexts SHALL never be stored in generated classes or global caches.

#### Scenario: Eager list fallback
- **WHEN** eager execution prepares a LIST_FILTER region requiring a separate child domain
- **THEN** it returns the same result as interpreted mode, reports the child-domain fusion boundary and still compiles independent eligible scalar regions

#### Scenario: Eager struct fallback
- **WHEN** eager execution prepares `STRUCT_PACK` and `MAP_EXTRACT` regions next to an INT64 comparison
- **THEN** results equal interpreted mode, each structural region reports its specific fusion boundary, and the comparison region still compiles

#### Scenario: No unsafe captured state
- **WHEN** generated classes and cache metadata for a query containing nested operands are inspected
- **THEN** classes contain no retained views, segments, raw addresses or structural contexts, type-dependent keys distinguish child types and array sizes, and struct field names and union members are resolved per evaluator, so no generated class or cache key depends on them

## REMOVED Requirements

### Requirement: Fused stages inline the definition bodies
**Reason**: Fused stages are emitted as bytecode and call the definition methods instead of inlining their bodies (change 151.1).
**Migration**: Replaced by the added requirements "Fused stages call the definition methods" and "Definition methods resolve exactly".

### Requirement: Plain Java generated stages
**Reason**: Generated stages have no source text; the Vector API rule applies to their class bytes (change 151.1).
**Migration**: Replaced by the added requirements "Plain Java generated stage classes" and "Loop flavours from exact batch facts".
