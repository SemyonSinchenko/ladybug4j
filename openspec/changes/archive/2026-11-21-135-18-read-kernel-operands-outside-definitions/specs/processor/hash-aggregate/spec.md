## MODIFIED Requirements

### Requirement: Grouped updates per state area
For a grouped batch, `COUNT`, `COUNT_STAR`, `SUM` and `AVG` over every argument type, and `MIN` and `MAX` over the fixed-width integer and floating types, `BOOL`, `INT128`, `UINT128` and `STRING`, SHALL group the batch's entries by the state area they live in once per batch, shared by the batch's aggregates, and update each area's entries in a loop whose state area and argument segments are read through local copies, so the per-row loop reads no entry slot or vector field. Every entry SHALL see its rows in row order, so the resulting state equals the state that updating the rows one at a time leaves, also for NaN and signed zeros. A grouping SHALL be redone when any entry or slot of the batch changes. When several entries of one batch overflow, the overflow reported SHALL be the first in area order, sums before counts within an area.

#### Scenario: Several areas against single-row updates
- **WHEN** batches of 48 tuples over three state areas with repeated groups update `MIN` and `MAX` over every fixed-width integer type, `FLOAT` and `DOUBLE`, with and without NaN and with nulls, the slots defined once and the entries re-pointed per batch
- **THEN** after every batch each group's result equals that of a group updated with the same rows one at a time

#### Scenario: Grouped counts and sums against single-row updates
- **WHEN** batches over three state areas with repeated groups update `COUNT`, `COUNT_STAR`, `SUM` and `AVG` over every integer width, `FLOAT`, `DOUBLE` and `INT128`, and `MIN` and `MAX` over `BOOL`, `INT128`, `UINT128` and `STRING`, with nulls, an offset argument window and multiplicities 1 and 3
- **THEN** every entry's state equals the state single-row updates leave
