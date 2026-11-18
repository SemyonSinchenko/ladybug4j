## ADDED Requirements

### Requirement: Predicate values compacted, not decoded again
When a stage of an extend's predicates drops rows, the rel scan SHALL move the values and validity of every fixed-width slot it has already decoded to the surviving rows in place, together with the rows, neighbor IDs and prefix offsets it compacts, and SHALL NOT decode those slots again for the batch; UTF-8 and other variable-width slots decode again at the survivors. The moved bytes SHALL be counted as `COMPACT` copies, and the validity bits freed by the move SHALL be zero.

#### Scenario: Two stages over a nullable property
- **WHEN** two predicate stages over a nullable INT64 relationship property each drop rows of a batch that spans parents with long and short lists
- **THEN** the emitted rows, values and nulls equal an unfiltered scan followed by the same predicates, and the scan reports a positive `COMPACT` byte count

#### Scenario: Null rows kept after a drop
- **WHEN** a stage keeps the null rows and some valid rows, and the next stage keeps every row
- **THEN** every kept null stays null and every kept value keeps its own value
