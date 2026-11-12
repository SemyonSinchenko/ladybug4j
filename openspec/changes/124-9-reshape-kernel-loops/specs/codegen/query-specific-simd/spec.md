# Spec Delta

## MODIFIED Requirements

### Requirement: Selection forms, tails, and slices
A generated stage SHALL accept `ALL`, `INDEXED`, and `BITMASK` selections, sliced and unaligned buffers, and any row count up to the vector capacity. It SHALL produce results for exactly the selected positions, in ascending order, through counted loops chosen once per batch from exact batch facts. It MAY read unselected fixed-width positions within the batch only for operations whose definitions cannot fail, discarding those results; it SHALL NOT read unselected variable-width or offset data, raise an error for an unselected row, or form an address outside the batch.

#### Scenario: Tails
- **WHEN** a batch has a row count that is not a multiple of 64
- **THEN** the tail rows are evaluated, no out-of-range address is formed, and the result equals scalar

#### Scenario: Sparse selection
- **WHEN** the input selection is `INDEXED` or a sparse bitmask
- **THEN** the stage evaluates only the selected positions, and the profile counts exactly those rows as generated rows

#### Scenario: Sliced buffers
- **WHEN** input vectors are views at a nonzero, unaligned base offset
- **THEN** results equal scalar

#### Scenario: Dense evaluation over a bitmask
- **WHEN** a fused region with a total comparison runs over a `BITMASK` selection whose unselected lanes hold arbitrary fixed-width values
- **THEN** the refined selection equals scalar's, and no unselected lane affects the result or raises an error

#### Scenario: Fallible node over a bitmask
- **WHEN** a fused region with a conversion that fails on the value of an unselected lane runs over a `BITMASK` selection
- **THEN** no error is raised for that lane, and the result equals scalar's
