## MODIFIED Requirements

### Requirement: Deferred first-error protocol in fused stages
A fused stage SHALL evaluate its rows without throwing. It SHALL evaluate each fallible node only at the rows where the three-valued short-circuit of expression/scalar-engine requirement "Short-circuit evaluation and first error" needs it, SHALL record, per fallible node, the lowest row where that node fails, and SHALL skip only the rest of a failing row. After its loop it SHALL raise exactly the error the row reference evaluator reports for the same input: the lowest-numbered failing node in the row reference evaluator's post order, at that node's lowest failing row, before any selection result.

#### Scenario: Earlier node wins over earlier row
- **WHEN** a filter `TO_DATE(a) < d AND TO_DATE(b) < d` fails for `a` only at row 9 and for `b` only at row 2, where `TO_DATE(a) < d` is true at row 2
- **THEN** the fused stage reports the conversion error of `TO_DATE(a)` at row 9, as the row reference evaluator does

#### Scenario: Short-circuited node records no error
- **WHEN** a filter `TO_DATE(a) < d AND TO_DATE(b) < d` fails for `b` only at a row where `TO_DATE(a) < d` is false
- **THEN** the fused stage records no error for that row, and the selection equals the row reference evaluator's

#### Scenario: Error before empty selection
- **WHEN** a filter's predicate fails at one selected row and is false at every other selected row
- **THEN** the batch fails with the conversion error, and the empty selection is not reported

#### Scenario: Error within one step
- **WHEN** a projection's date conversion fails at rows 4 and 7 of a batch
- **THEN** the error reports row 4

### Requirement: Plain Java generated stages
Fused stages and build-time kernels SHALL be plain Java: no Vector API type, species, or mask SHALL appear in their source. A generated stage SHALL be one class per region. Its loop flavour SHALL be chosen once per batch from exact facts of that batch: the flatness of each input, whether each input may hold nulls, the selection form, and the selection's exact count or density over the batch. A flavour SHALL NOT be chosen per row. A choice made from an estimate, such as a statistic or a predicted selectivity, rather than from an exact batch fact SHALL exist only with a decision record in `docs/not-for-humans/kernel-decisions.md` that shows its measured win over the exact-fact choice. A Vector API kernel SHALL be added only as a separate hand-written kernel with a decision record.

#### Scenario: No Vector API in generated source
- **WHEN** the fused stages of the codegen test regions and every build-time kernel source are scanned
- **THEN** none references `jdk.incubator.vector`

#### Scenario: One form per region
- **WHEN** a fused filter region runs over a dense `ALL` batch and then over a sparse `BITMASK` batch
- **THEN** both batches run loops of the same generated region class, each chosen from the batch's exact facts, which may include its exact selected count, and the results equal the scalar evaluators'
