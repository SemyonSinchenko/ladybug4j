## MODIFIED Requirements

### Requirement: Batch production allocates bounded memory
Producing each exported batch SHALL allocate no native memory other than the packed bitmap of each `BOOL` column, and a bounded number of Java objects that depends on the column count and not on the batch's row count.

#### Scenario: Allocation per batch
- **WHEN** fixed-width batches of 1,024 and of 16,384 rows of the same columns are exported
- **THEN** the per-thread allocated heap bytes per batch, under the steady-state allocation measurement, are equal within a documented constant and under the documented per-column budget, and no native allocation is made

### Requirement: Nested export allocation bound
After schema setup and warmup, nested batch export SHALL allocate only a documented constant number of metadata shells per schema node and existing scalar-leaf copy buffers. Allocation SHALL not scale with parent rows or child values, and repeated child traversal SHALL allocate no heap arrays.

#### Scenario: Parent and child size scaling
- **WHEN** the same nested schema exports batches with 1024 and 16384 parents and independently varied child lengths
- **THEN** heap allocations under the steady-state allocation measurement stay within the documented schema-node allowance, and native allocation counters show no nested-specific batch allocation
