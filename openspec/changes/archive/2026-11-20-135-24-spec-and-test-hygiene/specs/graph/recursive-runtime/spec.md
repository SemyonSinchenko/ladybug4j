## MODIFIED Requirements

### Requirement: No per-node or per-edge objects
Expanding, recording and reporting entries SHALL allocate no Java object per node, entry or edge. The runtime's own code SHALL allocate no heap per neighbour batch. Per job it MAY allocate at most a documented constant. The relationship scan it borrows MAY allocate only the per-batch shell allowed by the storage `CSR steady-state allocation budget`, at most `DataChunkPool.borrowShellBudgetBytes` of the neighbour batch.

#### Scenario: Steady-state level allocation
- **WHEN** a warmed runtime executes the same run on a hub with 10 000 and with 100 000 edges, under the steady-state allocation measurement
- **THEN** allocated bytes are at most the per-job constant times the jobs, plus the neighbour batches times the per-batch shell allowance

#### Scenario: Batch size does not change per-batch allocation
- **WHEN** the same number of neighbour batches is produced once with 1 edge per batch and once with full 2048-edge batches
- **THEN** allocated bytes per batch with full batches exceed those with 1-edge batches by at most 64 bytes
