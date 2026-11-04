# Spec Delta

## MODIFIED Requirements

### Requirement: Kernel descriptors
Each implemented kernel SHALL have one immutable, versioned descriptor that states its per-value definition method, its physical input and output types, null rule, error behavior, side effect, whether it is fusable and if not why, relative per-row cost, kernel ABI version, and native source location. Descriptors SHALL be the single place the kernel emitter reads these facts from.

#### Scenario: Descriptor coverage
- **WHEN** the descriptor registry is compared with the implemented function overloads
- **THEN** every implemented overload has exactly one descriptor for its physical types, and every descriptor's null rule, error behavior, and side effect equal the overload's

#### Scenario: Version change is visible
- **WHEN** a kernel's semantics change
- **THEN** its descriptor version changes, and a test pins every current descriptor version together with the definition body fingerprint

#### Scenario: Definition named
- **WHEN** the descriptor of `LESS_THAN(INT64, INT64)` is looked up
- **THEN** it names the `INT64` less-than definition method, and states no reason against fusion

### Requirement: Row reference evaluator
An independent row reference evaluator SHALL evaluate a bound expression on one row of values using per-value function semantics. It SHALL compute each function by calling that overload's per-value definition, and MUST NOT use the vector evaluators, the build-time kernels, the fused stages, or any selection, null, and loop handling of the kernel emitter. It is test infrastructure, not an execution path.

#### Scenario: Differential agreement
- **WHEN** seeded random batches covering nulls, all selection forms, flat and unflat inputs, empty strings, multibyte strings, and dates are evaluated by both the vector evaluators and the row reference evaluator
- **THEN** results, validity, filter selections, and first errors are identical

#### Scenario: Oracle independence
- **WHEN** the row reference evaluator's compiled references are inspected
- **THEN** it references definition classes and their leaf helpers, and no build-time kernel, evaluator, emitter, or generated-stage class

### Requirement: Steady-state allocation budget
Evaluating a steady-state batch through the build-time kernels SHALL allocate no Java object per row and no heap array or native buffer per batch. Result buffers, scratch selections, error sinks, and evaluation state SHALL be reused across batches.

#### Scenario: Allocation budget
- **WHEN** each implemented function and a filter over a conjunction are evaluated repeatedly over warmed batches
- **THEN** per-thread allocated bytes per batch are within the stage-15 steady-state budget, and the governor records no allocation after the first batch
