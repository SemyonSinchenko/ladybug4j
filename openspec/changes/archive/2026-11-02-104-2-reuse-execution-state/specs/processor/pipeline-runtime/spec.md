# Spec Delta

## ADDED Requirements

### Requirement: Per-execution allocation of a prepared statement
After warm-up, one execution of a prepared statement SHALL allocate heap only within a documented constant per operator, independent of the batch capacity and of the worker scratch sizes; scratch MUST be grown to the largest batch it served, not allocated at full capacity up front.

#### Scenario: Short query allocation
- **WHEN** an allocation-budget test executes a warm prepared two-hop query returning a few rows many times
- **THEN** the heap bytes per execution stay within the documented per-operator constant times the operator count

#### Scenario: Scratch follows the rows served
- **WHEN** a relationship scan serves batches of at most a few rows
- **THEN** its scratch arrays stay within the size of the largest batch served, not the batch capacity
