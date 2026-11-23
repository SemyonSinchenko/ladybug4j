# Spec Delta

## ADDED Requirements

### Requirement: Interval values in generated stages
Generated stages SHALL carry an `INTERVAL` as its two words through columns, constant slots, run locals, batch slots and scratch, and SHALL agree with the interpreter on values, spelling, nulls, selections and errors. A `CASE` with an `INTERVAL` result SHALL stay on the scalar evaluators under "CASE forms that stay scalar", with the reason visible.

#### Scenario: Generated and interpreted agreement
- **WHEN** a filter and projection using every interval operator run with generated and interpreted execution over flat, unflat, sliced and selected inputs
- **THEN** both produce the same values, the same two words for each result, the same nulls and the same first error

#### Scenario: Parameter in a fused stage
- **WHEN** a fused stage reads an `INTERVAL` parameter
- **THEN** it reads both words from its constant slot, and a second execution with another value returns that value's results

#### Scenario: CASE result falls back
- **WHEN** a `CASE` with an `INTERVAL` result is lowered
- **THEN** its node is unsupported, the region runs on the scalar evaluators, and the explain report names the node and the `INTERVAL` result
