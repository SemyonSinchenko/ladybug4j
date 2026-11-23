## MODIFIED Requirements

### Requirement: Packed one-hop expansion
The system SHALL expand one selected bound internal-ID batch by direct CSR node-group arithmetic and contiguous adjacency ranges, visiting served parents in ascending node-offset order within each node group and preserving duplicate parents. An expansion batch MUST contain at most the execution vector capacity (2,048 by default) of children; when a list exceeds the remaining batch capacity, the cursor MUST resume at the next unserved relationship row on the following call.

#### Scenario: High-degree list spans batches
- **WHEN** a bound parent has a list longer than one output batch
- **THEN** consecutive batches return every child exactly once in adjacency order and the parent resumes before the next parent is served

#### Scenario: Multiple parents pack into one batch
- **WHEN** several bound parents have short lists that fit in one output batch
- **THEN** their children are packed into that batch with one ordered slice per served parent

#### Scenario: Zero-length parents are omitted
- **WHEN** a bound parent has no incident relationship in the requested direction
- **THEN** it appears in no parent slice and contributes zero children

#### Scenario: Duplicate bound nodes are preserved
- **WHEN** the same bound node ID appears at more than one selected position
- **THEN** its adjacency list is served once for each occurrence
