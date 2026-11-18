# Spec Delta

## ADDED Requirements

### Requirement: Hot operator loops compile to bounded code
A per-row or per-entry loop of a hash-table, sort, aggregate or column-decode operator SHALL live in a method whose C2-compiled size stays within a recorded bound for every input profile, with its rare paths in separate methods, so that a fork's steady state does not depend on the profile seen during warm-up.

#### Scenario: Compiled size guard
- **WHEN** the guard test runs the restructured methods until C2 compiles them, with each of the recorded input profiles
- **THEN** every compiled version stays within the recorded size bound and is not an OSR compilation of the enclosing operator method
