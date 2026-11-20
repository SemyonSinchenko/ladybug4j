## ADDED Requirements

### Requirement: Top-k boundary pre-filter on the leading key
When a top-k run has a boundary and its first order key is an 8-, 4-, 2- or 1-byte key of the rows' chunk, the sink SHALL drop, before encoding any key of a batch, every row whose first key orders strictly after the boundary's first key, and SHALL encode and compare with the boundary as before only the remaining rows. The comparison SHALL normalize each value with the same order-key definition as the encoding, nulls, direction, NaN and signed zeros included, so the rows it keeps are exactly those whose encoded first key is at most the boundary's; ties SHALL reach the record comparison. Rows it drops SHALL count as rows the boundary rejected.

#### Scenario: Pre-filter agrees with the encoded keys
- **WHEN** the pre-filter runs over 8-, 4-, 2- and 1-byte keys, signed, unsigned and floating, ascending and descending, with nulls, ties, NaN, signed zeros and extremes, over a sliced view and gapped positions
- **THEN** it keeps exactly the rows whose encoded first key is at most the boundary's encoded first key, in their order

#### Scenario: Top-k equals the sorted window
- **WHEN** a top-k whose first key is a `DOUBLE`, `DATE` or `INT64` runs over input long enough to reduce, with nulls, ties and a negative zero arriving after the first reduction
- **THEN** its rows equal the full sort's window under the tie contract, and the profile reports boundary-rejected rows
