# Spec Delta

## ADDED Requirements

### Requirement: Generated build and probe equal interpreted ones
A generated build stage SHALL store the same build tuples with the same hashes and multiplicity copies as the interpreted build, null keys skipped, and a generated probe stage SHALL produce, for every join mode, table variant and key flatness, the same matches, null-extended tuples, marks and counts as the interpreted probe, preserving factorization.

#### Scenario: Every join mode and variant
- **WHEN** inner, left, mark and count joins with one and two internal-ID keys, flat and unflat, run against the direct-address and the chained table with 1 and 4 workers, in eager and interpreted mode
- **THEN** the result multisets are equal, null-extended tuples, marks and counts included, and no copied or flattened rows are recorded for the probe

#### Scenario: Variant chosen per batch from the table
- **WHEN** one probe stage class serves an execution whose table finalizes as direct-address and another whose table finalizes as chained
- **THEN** both executions use the same class without recompiling, and both results equal the interpreted results
