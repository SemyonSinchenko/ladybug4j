# Spec Delta

## MODIFIED Requirements

### Requirement: Bounded result-set reuse
Each worker SHALL create one bounded set of result sets and vectors for its pipeline, when the worker starts, and SHALL reuse that set for every batch of the pipeline. Its storage SHALL be admitted by the memory governor and released when the worker ends. In steady state, operators SHALL allocate no Java object per row and no native buffer or heap array per batch. A pipeline whose operators need result states of several shapes MAY draw them from a bounded pool (the `common/vector-memory` reusable bounded buffer pools); taking a pooled set MUST NOT add a lock or other synchronization per batch on the worker's path.

#### Scenario: Steady-state allocation budget
- **WHEN** each implemented operator processes many same-shape batches
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records no allocation after warm-up

#### Scenario: One result set per worker and pipeline
- **WHEN** a pipeline runs to completion on several workers over many batches
- **THEN** each worker creates its result sets, chunks, and vectors once, before its first batch, reuses the same ones for every batch, and closes them exactly once when it ends
- **AND** after warm-up, once each chunk state's two reusable selection scratches have their buffers, the worker makes no further result-set allocation between batches
