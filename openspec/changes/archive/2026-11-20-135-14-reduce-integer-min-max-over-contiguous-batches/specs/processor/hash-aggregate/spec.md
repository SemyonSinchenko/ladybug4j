## MODIFIED Requirements

### Requirement: One-entry updates touch the entry once per batch
When every row of a batch updates one entry (an aggregate without grouping), `MIN`, `MAX`, and `SUM` and `AVG` over `FLOAT` and `DOUBLE` SHALL read the entry's state once, apply to every selected valid row, in row order, the same step a single-row update applies, and write the state once; `MIN` and `MAX` of a null-free batch of an integer type, temporal types included, whose order is total, SHALL instead apply that step once to the batch's extreme. The resulting state SHALL equal the state that updating the rows one at a time leaves, for every value type, including `MIN` and `MAX` over NaN and signed zeros, whose order is not transitive. The argument's segments SHALL be read through local copies for the batch, so the per-row loop reads no vector or entry field.

#### Scenario: Batches against single-row updates
- **WHEN** several batches of sparse, ordered positions update one entry with `MIN` and `MAX` over `DOUBLE` with and without NaN, `FLOAT`, `INT32`, `UINT8`, `BOOL` and `STRING` values, including nulls, signed zeros, ties, empty strings and strings longer than 12 bytes
- **THEN** after every batch the entry's result equals that of an entry updated with the same rows one at a time

#### Scenario: Integer batch extremes
- **WHEN** null-free batches, contiguous and gapped, update one entry with `MIN` and `MAX` over every integer width, signed and unsigned, with random values, each width's extremes, and ascending values whose maximum is a batch's last row
- **THEN** after every batch the entry's result equals that of an entry updated with the same rows one at a time

#### Scenario: Floating sums with a multiplicity
- **WHEN** the same batches update one entry with `SUM` and `AVG` over `DOUBLE` and `FLOAT` with a multiplicity of 3
- **THEN** after every batch the result equals that of single-row updates with the same multiplicity, bit for bit
