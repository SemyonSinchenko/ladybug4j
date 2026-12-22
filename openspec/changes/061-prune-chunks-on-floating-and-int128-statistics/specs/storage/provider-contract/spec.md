## ADDED Requirements

### Requirement: Zone maps over floating and 128-bit statistics
A pushed comparison SHALL skip a segment or a chunked group only when the persisted bounds of its own value domain prove that no row satisfies it under the engine's comparison: signed 64-bit bounds for integer, `DATE`, timestamp and decimal columns of at most 18 digits (the unscaled value); IEEE double bounds for `FLOAT` and `DOUBLE` columns; signed 128-bit bounds for `INT128` and wider decimal columns. Floating bounds cover the non-null, non-NaN values only, so a floating `<>` SHALL never skip, and neither SHALL a NaN bound or a NaN constant; `-0.0` and `0.0` compare equal. `UINT128` and `INTERVAL` statistics are native placeholders and SHALL never skip.

#### Scenario: Floating bounds skip groups without dropping rows
- **WHEN** a scan of every `FLOAT` and `DOUBLE` column of the `floats-db` fixture carries one comparison against each segment bound and its neighbours, `0.0`, `-0.0`, the infinities, NaN and sampled values
- **THEN** it returns every row the IEEE comparison accepts, NaN rows included for `<>`, and some segments are skipped

#### Scenario: 128-bit and decimal bounds skip groups without dropping rows
- **WHEN** a scan of every `INT128` and `DECIMAL` column of the `exact-db` fixture carries one comparison against each extreme value, its neighbours, zero and sampled values, in the column's unscaled domain
- **THEN** it returns every row the comparison accepts, and some segments are skipped

#### Scenario: Placeholder statistics never skip
- **WHEN** a scan of a `UINT128` column carries a 128-bit comparison that its placeholder maximum would refute
- **THEN** no segment or group is skipped
