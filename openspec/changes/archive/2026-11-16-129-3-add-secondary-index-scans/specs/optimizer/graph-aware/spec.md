# Spec Delta

## ADDED Requirements

### Requirement: Secondary index scan selection
For a single-table node scan that stays a plain scan after the primary-key choice, the optimizer SHALL rewrite it into a secondary index scan as native `v0.22.1` filter push-down does. The rewrite uses the first equality conjunct, in written order, between a non-primary-key property of the scanned node and a constant, when that property has a non-primary ART index that the statistics report as `NATIVE` or `REBUILT`. It removes that conjunct, keeps every other conjunct, and leaves the cardinality estimate unchanged. Otherwise the scan and its filter SHALL stay, and the trace states why.

#### Scenario: First name of LDBC query 29
- **WHEN** query 29 (`Person {firstName: "Justine"}` and `lastName`) is optimized with a native `Person_firstName_art` index
- **THEN** the `p` scan is a secondary index scan on that index with key `"Justine"`, and `lastName` stays a filter

#### Scenario: No index on the property
- **WHEN** a scan's equality property has no ART index, or the statistics report mode `SCAN`
- **THEN** the scan and its filter stay, and the trace says why
