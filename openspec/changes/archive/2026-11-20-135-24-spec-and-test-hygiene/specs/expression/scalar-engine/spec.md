## MODIFIED Requirements

### Requirement: Steady-state allocation budget
Evaluating a steady-state batch through the build-time kernels SHALL allocate no Java object per row and no heap array or native buffer per batch. Result buffers, scratch selections, error sinks, and evaluation state SHALL be reused across batches.

#### Scenario: Allocation budget
- **WHEN** each implemented function and a filter over a conjunction are evaluated repeatedly over warmed batches
- **THEN** per-thread allocated bytes per batch are within the steady-state budget of `common/vector-memory`, and the governor records no allocation after the first batch

### Requirement: List execution allocation and lifetime
List execution SHALL reuse governed output and traversal capacity, with no object per parent or element and no heap array or native allocation per warmed stable-capacity batch. Output size arithmetic SHALL be checked before allocation or writes. Child traversal SHALL observe cancellation between bounded child batches. Failure SHALL discard untransferred output and close all borrowed authority.

#### Scenario: Capacity is warm
- **WHEN** the steady-state allocation measurement measures small and full batches and long lists inside pre-reserved capacity for constructors, extraction, comparison, transform and filter
- **THEN** heap allocation is within a documented schema-sized constant and native allocation, scope-registration and arena counters do not increase per batch

#### Scenario: Excessive output or cancellation
- **WHEN** RANGE or a constructor exceeds representable offsets or budget, or a long lambda is cancelled
- **THEN** a deterministic managed error occurs before invalid access and no partial result, leaked lease or retained page escapes

### Requirement: Struct, map and union execution allocation and lifetime
Struct, map and union expression execution SHALL reuse governed output capacity, allocate no object per row, field, entry or member, and allocate no heap array or native buffer per warmed stable-capacity batch. Output size arithmetic SHALL be checked before writes, and failure SHALL discard untransferred output.

#### Scenario: Capacity is warm
- **WHEN** the steady-state allocation measurement measures warmed batches of `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`, `UNION_VALUE` and struct comparison inside reserved capacity
- **THEN** heap allocation stays within a documented schema-sized constant and native allocation, scope-registration and arena counters do not increase per batch
