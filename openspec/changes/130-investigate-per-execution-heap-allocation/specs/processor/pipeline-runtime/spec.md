# Spec Delta

## ADDED Requirements

### Requirement: Per-execution heap independent of data size
The heap an execution allocates SHALL scale with the plan size and the worker count, not with the data: an execution of the same prepared plan SHALL allocate no more than the documented bound of heap bytes on a database ten times larger. Data-sized execution state, semi masks included, SHALL live in governed off-heap memory.

#### Scenario: Two scales
- **WHEN** the same prepared query runs on the SF0.1 and the SF1 fixture with one worker
- **THEN** the heap bytes per execution differ by at most the documented bound

#### Scenario: Semi mask
- **WHEN** a semi masker builds a mask over a node table
- **THEN** the mask's words are in a governed off-heap segment and no heap array is sized by the table
