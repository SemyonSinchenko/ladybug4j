# Spec Delta

## ADDED Requirements

### Requirement: No object per bound node in extend
Steady-state extend SHALL allocate no heap object per bound node and at most a documented constant per output batch, equal for full and one-row batches.

#### Scenario: Low-degree expansion budget
- **WHEN** an allocation-budget test extends many warmed bound batches whose nodes have out-degree one
- **THEN** allocated heap bytes per bound node are zero and per batch stay within the documented constant
