# Spec Delta

## MODIFIED Requirements

### Requirement: Selection forms, tails, and slices
Evaluation SHALL support all, indexed, and bitmask selections, empty batches, partial final batches, and sliced inputs whose window starts at a non-zero base. Results SHALL be defined at every selected position, aligned with the input positions. Unselected positions of variable-width, offset, or nested inputs SHALL NOT be read. Unselected fixed-width positions within the batch MAY be read only by operations whose definitions cannot fail, and their results SHALL be discarded.

#### Scenario: Selection-form equivalence
- **WHEN** an expression is evaluated over the same selected rows as an all, an indexed, and a bitmask selection
- **THEN** the results at the selected positions are identical

#### Scenario: Unselected garbage is ignored
- **WHEN** unselected positions of an input hold invalid UTF-8 offsets or arbitrary bytes
- **THEN** evaluation reads none of them and succeeds

#### Scenario: Empty, tail, and sliced batches
- **WHEN** an expression is evaluated over an empty batch, a batch of one row, a batch one row short of capacity, and a slice with a non-zero base
- **THEN** each result equals the row reference result

#### Scenario: Unselected fixed-width lanes do not leak
- **WHEN** an `INT64` comparison is evaluated over a `BITMASK` selection whose unselected positions hold arbitrary values
- **THEN** the results at the selected positions equal the row reference results, and no unselected position appears in the output selection
