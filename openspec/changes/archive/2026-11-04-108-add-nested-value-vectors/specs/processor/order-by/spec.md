# Spec Delta

## ADDED Requirements

### Requirement: Nested sort payloads
Full sort and top-k SHALL store and emit nested payload columns through the shared nested value operations while preserving existing factorization and multiplicity rules. SQL order-key admission SHALL remain BOOL, INT64, DATE and STRING; nested payload support SHALL not admit nested order keys.

#### Scenario: Full sort and top-k carry children
- **WHEN** internal operator tests sort scalar keys carrying list, fixed-list, struct and dense-union payloads, including null parents and children
- **THEN** full sort and top-k emit the matching nested payload for every retained row, and their windows agree up to the existing tie contract

#### Scenario: Nested key stays unsupported
- **WHEN** a nested ORDER BY key is mapped
- **THEN** it fails through the existing unsupported-order-key diagnostic before sort state is allocated

#### Scenario: Factorized nested payload
- **WHEN** a selected unflat payload group containing nested values and multiplicity is sorted on a supported scalar key
- **THEN** the group remains factorized through sort, its nested child domains remain intact, and only the existing result collector performs counted flattening

### Requirement: Nested sort cleanup and allocation
Nested sort storage SHALL use the database-governed execution pool and reusable child buffers. Growth, top-k reduction, failure and cancellation SHALL release discarded descendants and preserve retained payloads without per-row objects or per-batch arrays.

#### Scenario: Top-k reduction releases children
- **WHEN** repeated top-k reductions discard rows with large nested payloads
- **THEN** only retained rows remain logically visible, discarded child stores are reclaimed or bounded by pool policy, and ThreadMXBean confirms the documented steady-state shell budget

#### Scenario: Sort memory denial
- **WHEN** child-store growth exceeds the execution memory limit
- **THEN** the managed memory diagnostic is raised and parent, child and scratch bytes return to baseline after cleanup
