## MODIFIED Requirements

### Requirement: Steady-state allocation budget
A generated stage SHALL allocate no Java object per row and no heap array or native buffer per steady-state batch.

#### Scenario: Allocation budget
- **WHEN** a generated filter and a generated projection run repeatedly over warmed batches
- **THEN** per-thread allocated bytes per batch are within the steady-state budget of `common/vector-memory`, and the governor records no allocation after the first batch

### Requirement: Bounded reclaimable cache
The stage cache SHALL be bounded and owned by the database. It SHALL hold only compiled stage factories, never execution buffers or worker state. A compiled stage SHALL be defined as a hidden class, without a class loader of its own, when the compiler yields exactly one class; otherwise it SHALL be loaded by a class loader of its own and the explain report SHALL name that form. An evicted stage's class SHALL become unreachable once no execution uses it.

#### Scenario: Eviction
- **WHEN** more distinct stages are compiled than the cache capacity
- **THEN** the cache size stays at its bound, and neither the cache nor any structure it keeps holds a reference to an evicted stage's factory or class

#### Scenario: Evicted class is collected
- **WHEN** the garbage-collection checks run and a stage evicted while unused is followed by a garbage collection
- **THEN** a weak reference to its class is cleared

#### Scenario: Hidden class
- **WHEN** an eligible filter region is compiled
- **THEN** its stage class is a hidden class, no class loader is created for it, and the explain report shows the class form `HIDDEN`

#### Scenario: Shared across connections
- **WHEN** two connections of one database prepare the same query
- **THEN** the second preparation reports a cache hit
