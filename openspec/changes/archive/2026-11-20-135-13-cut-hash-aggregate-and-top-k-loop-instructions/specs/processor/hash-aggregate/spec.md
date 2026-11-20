## ADDED Requirements

### Requirement: Grouped updates per state area
For a grouped batch, `MIN` and `MAX` over the fixed-width integer and floating types SHALL group the batch's entries by the state area they live in once per batch, shared by the batch's aggregates, and update each area's entries in a loop whose state area and argument segments are read through local copies, so the per-row loop reads no entry slot or vector field. Every entry SHALL see its rows in row order, so the resulting state equals the state that updating the rows one at a time leaves, also for NaN and signed zeros. A grouping SHALL be redone when any entry or slot of the batch changes.

#### Scenario: Several areas against single-row updates
- **WHEN** batches of 48 tuples over three state areas with repeated groups update `MIN` and `MAX` over every fixed-width integer type, `FLOAT` and `DOUBLE`, with and without NaN and with nulls, the slots defined once and the entries re-pointed per batch
- **THEN** after every batch each group's result equals that of a group updated with the same rows one at a time
