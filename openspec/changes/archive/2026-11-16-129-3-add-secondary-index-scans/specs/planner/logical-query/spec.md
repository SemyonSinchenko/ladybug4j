# Spec Delta

## MODIFIED Requirements

### Requirement: Chosen primary-key scan
A node scan SHALL support native scan type `PRIMARY_KEY_SCAN` with a primary-key equality key, a constant. The key replaces the equality conjunct, which no filter applies. It records the index mode it was costed with, `NATIVE` or `REBUILT`. Its group is single-state. A node scan SHALL also support `SECONDARY_INDEX_SCAN` of one table, with an index name and an equality key, a constant, on a non-primary-key property that index covers; the key replaces its equality conjunct, and the scan's group is unflat. Range keys are not representable.

#### Scenario: Valid primary-key scan
- **WHEN** a test turns the `post` scan of benchmark query 3 into a primary-key scan on `962077547172`, removes the `post.ID` filter and the lookup candidate
- **THEN** the plan passes every checkpoint that admits rewrite shapes (its stripped form at flatten-free validation), the conjunct is counted as applied once, and the interpreter returns the reference result

#### Scenario: Key on a non-primary-key property
- **WHEN** a primary-key scan uses a non-key property, a multi-table node, or a non-constant value
- **THEN** every checkpoint rejects the plan

#### Scenario: Duplicate application
- **WHEN** a primary-key scan's equality is also applied by a filter
- **THEN** every checkpoint rejects the plan because the conjunct is applied twice

#### Scenario: Valid secondary index scan
- **WHEN** a test turns the `p` scan of a person-by-first-name query into a secondary index scan on `Person_firstName_art` with key `"Justine"` and removes that equality filter
- **THEN** every checkpoint admits the plan and the conjunct is counted as applied once
