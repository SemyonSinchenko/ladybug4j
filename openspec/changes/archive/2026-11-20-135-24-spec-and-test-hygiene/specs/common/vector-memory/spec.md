## MODIFIED Requirements

### Requirement: Steady-state allocation budgets
Steady-state batch processing SHALL allocate no heap object per row, no native memory, and no arena per batch. Per-batch heap allocation SHALL be bounded by a documented per-borrow shell constant independent of row count. Budgets SHALL be enforced by allocation tests under the steady-state allocation measurement of `project/baseline`: the growth of per-thread allocated heap bytes per extra batch, row, or bound node between two run sizes after a fixed warm-up, beyond a tolerance counted in objects. These tests run in the serial allocation-test task.

#### Scenario: Pooled fixed-width scan budget
- **WHEN** a warmed pooled fixed-width scan loop processes many batches through validated views
- **THEN** measured heap allocation per batch is within the documented shell constant, does not grow with row count, and arena creation per batch is zero

#### Scenario: Selection refinement budget
- **WHEN** a warmed filter refines selections through the writer across many batches
- **THEN** measured heap allocation, native allocation, and arena creation per batch are zero

#### Scenario: Packed-slice reuse budget
- **WHEN** a warmed packed-extend-shaped loop publishes packed child slices across many batches of the same chunk
- **THEN** measured native allocation and arena creation per batch are zero and heap allocation stays within the documented shell constant

### Requirement: Nested lifetime and pool reuse
Closing, retaining, publishing and resetting nested vectors SHALL cover the entire child tree under the common owner/lease model. Pool generations SHALL guard child views as well as parents. Retained descendant authority SHALL prevent reuse of its slot. Stable-shape batches SHALL allocate no native memory or heap arrays after warmup, with only a documented schema-sized shell allowance.

#### Scenario: Escaped child prevents reuse
- **WHEN** a child slice or publication survives return of a pooled parent batch
- **THEN** the slot is discarded, the retained child stays readable, and a later borrow cannot overwrite it

#### Scenario: Reset every level
- **WHEN** repeated same-shape nested batches alternate large, small, empty and null values
- **THEN** counts, offsets, union tags and child cursors expose only the new batch, saved stale child views fail, and steady-state allocation measurements stay within a documented constant per schema node

#### Scenario: Failure cleanup
- **WHEN** allocation, cancellation or publication fails after some descendants have been acquired
- **THEN** every untransferred owner and lease closes exactly once and managed bytes return to baseline
