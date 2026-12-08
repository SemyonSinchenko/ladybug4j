## MODIFIED Requirements

### Requirement: Execution region exclusions and cap
In the execution region, buffers that outlive the execution, first allocations at or above a size threshold, spillable state, allocations whose new region chunk does not fit the query's limit, and every first allocation made after the execution's closed-but-unreleased bytes reach a cap SHALL use an owner arena, counted by reason. Execution-region members SHALL NOT be exported or transferred to a client result.

#### Scenario: Cap bounds pinned memory
- **WHEN** an execution repeatedly allocates and closes transient buffers until its closed-but-unreleased bytes reach the cap
- **THEN** later allocations use owner arenas, their bytes are released at once when closed, the closed-but-unreleased high-water stays at most the cap plus one chunk, and the fallback is counted with the cap reason

#### Scenario: Large first allocations stay outside
- **WHEN** an execution allocates a first buffer above the size threshold
- **THEN** it uses an owner arena, counted with the size reason, and its bytes are released at once when it closes

#### Scenario: A chunk over the limit falls back
- **WHEN** a query's remaining limit admits a small allocation but not a new region chunk
- **THEN** the allocation succeeds as an owner with an arena of its own, counted with the limit reason, as it would with one arena per owner

#### Scenario: Region member cannot be exported
- **WHEN** code attempts to export or transfer an execution-region member to a client result
- **THEN** the attempt fails deterministically before any export structure is created


#### Scenario: Spillable state stays outside
- **WHEN** an execution allocates spillable consumer state and then spills it
- **THEN** each spillable buffer uses an owner arena counted with the spillable reason, and its bytes return to the budget when the spill releases it, before the execution ends
