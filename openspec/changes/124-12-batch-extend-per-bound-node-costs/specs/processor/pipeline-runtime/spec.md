# Spec Delta

## ADDED Requirements

### Requirement: Extend serves an unflat bound batch per call
For an unflat bound chunk, extend SHALL pass every selected bound node to the relationship scan at once and SHALL let one output batch serve many bound nodes, each with its ordered parent slice. It SHALL group bound nodes by bound table with selections rather than copies, SHALL skip null bound IDs, and SHALL keep multiplicity, semi-mask, and row order equal to a row-by-row expansion of the same bound nodes in selection order. A flat bound chunk SHALL keep one parent per call.

#### Scenario: Degree-one bucket
- **WHEN** extend runs over 2,048 selected bound nodes of out-degree one
- **THEN** it emits one output batch of 2,048 children with 2,048 parent slices

#### Scenario: Flattened equivalence
- **WHEN** the packed output of an unflat bound batch is flattened through its parent slices
- **THEN** the rows equal a row-by-row expansion of the same bound nodes, in the same order

#### Scenario: Optional match
- **WHEN** a bound batch contains null bound IDs from an optional match
- **THEN** those positions serve no children and the other positions are expanded as before

### Requirement: No object per bound node in extend
Steady-state extend SHALL allocate no heap object per bound node and at most a documented constant per output batch, equal for full and one-row batches.

#### Scenario: Low-degree expansion budget
- **WHEN** an allocation-budget test extends many warmed bound batches whose nodes have out-degree one
- **THEN** allocated heap bytes per bound node are zero and per batch stay within the documented constant
