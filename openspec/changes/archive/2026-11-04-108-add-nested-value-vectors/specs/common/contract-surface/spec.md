# Spec Delta

## ADDED Requirements

### Requirement: Maximum execution nesting depth
The human-owned engine limits SHALL include MAX_NESTING_DEPTH with value 32. Scalar leaves SHALL have depth zero and each parent-to-child edge SHALL add one level. Execution shapes deeper than this limit SHALL fail before allocating buffers; every nested execution consumer SHALL use the same constant.

#### Scenario: Depth boundary
- **WHEN** execution layouts with maximum root-to-leaf depths 32 and 33 are requested
- **THEN** depth 32 is accepted and depth 33 fails deterministically before reserving memory

#### Scenario: Approved contract update is isolated
- **WHEN** the contract hash guard runs after adding the approved nesting constant
- **THEN** its committed hashes match, no other contract constant or type-support row changes, and no duplicate execution depth limit exists outside the contract
