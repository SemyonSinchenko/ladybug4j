## MODIFIED Requirements

### Requirement: List scan memory and cancellation bounds
List scans SHALL reserve all data-sized scratch and descendants through the existing database budget, reuse warmed capacity and allocate no object per parent or child and no heap array or native buffer per stable-capacity batch. Long child traversals SHALL check cancellation at bounded child-batch intervals and release all scratch and pins on failure.

#### Scenario: Allocation depends on schema not values
- **WHEN** the steady-state allocation measurement measures warmed scans of one schema with independently varied parent and child counts inside reserved capacity
- **THEN** allocation stays within a documented schema-sized shell allowance, no new native allocation occurs and all memory returns on close

#### Scenario: Denial or cancellation
- **WHEN** descendant growth is denied or a long child traversal is cancelled
- **THEN** a managed error occurs, no partial morsel escapes and memory and pin counts return to baseline after cleanup

### Requirement: Struct, map and union scan memory bounds
Scans of STRUCT, MAP and UNION columns, and of lists containing them, SHALL reserve data-sized scratch and descendants through the database budget, reuse warmed capacity, and allocate no object per row, field, entry or member value and no heap array or native buffer per stable-capacity batch. Failures SHALL release all scratch and pins.

#### Scenario: Allocation depends on schema not values
- **WHEN** the steady-state allocation measurement measures warmed scans of struct, map and union columns with independently varied row and entry counts inside reserved capacity
- **THEN** allocation stays within a documented schema-sized shell allowance, no new native allocation occurs, and all memory returns on close

#### Scenario: Denial during descendant growth
- **WHEN** memory growth is denied while a map or struct-of-string column is decoded
- **THEN** a managed memory error occurs, no partial morsel escapes, and memory and pin counts return to baseline
