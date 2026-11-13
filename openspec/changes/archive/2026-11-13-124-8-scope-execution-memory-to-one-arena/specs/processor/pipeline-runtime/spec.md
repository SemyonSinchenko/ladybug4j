# Spec Delta

## MODIFIED Requirements

### Requirement: Per-execution allocation of a prepared statement
After warm-up, one execution of a prepared statement SHALL allocate heap only within a documented constant per operator, independent of the batch capacity and of the worker scratch sizes; scratch MUST be grown to the largest batch it served, not allocated at full capacity up front. One execution SHALL create native memory owners only within a documented constant per operator, independent of the batch capacity and of the number of partitions or chunks a small input touches. In the owner segment lifetime mode the owners are counted by their segment scopes; in the execution-region mode they are counted by owner allocations, and the execution creates one segment scope plus one per owner excluded from the region.

#### Scenario: Short query allocation
- **WHEN** an allocation-budget test executes a warm prepared two-hop query returning a few rows many times
- **THEN** the heap bytes per execution stay within the documented per-operator constant times the operator count

#### Scenario: Scratch follows the rows served
- **WHEN** a relationship scan serves batches of at most a few rows
- **THEN** its scratch arrays stay within the size of the largest batch served, not the batch capacity

#### Scenario: Owners per execution
- **WHEN** an allocation-budget test executes a warm prepared two-hop query returning a few rows, and a warm prepared grouped aggregate over a few groups, many times each
- **THEN** the owners created per execution stay within the documented per-operator owner constant times the operator count, counted by segment scopes in the owner mode and by owner allocations in the execution-region mode

#### Scenario: One segment scope per region execution
- **WHEN** the same allocation-budget queries run in the execution-region mode
- **THEN** the segment scopes created per execution are one plus the owners excluded from the region
