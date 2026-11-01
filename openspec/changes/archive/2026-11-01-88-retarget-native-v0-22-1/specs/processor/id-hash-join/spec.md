# Spec Delta

## MODIFIED Requirements

### Requirement: LDBC regression hash-join fragment equivalence
Every maximal fragment of the optimized LDBC regression plans whose deferred operators are only hash joins and semi maskers SHALL execute through mapped pipelines. Its result multiset SHALL equal the reference interpreter's, with one and with several workers. Fixed benchmark-shaped hash-join queries SHALL equal captured native `v0.22.1` results.

#### Scenario: Hash-join fragment equals reference
- **WHEN** each such benchmark fragment runs with one and with four workers
- **THEN** its result multiset equals the reference interpreter's result

#### Scenario: Native oracle equality with joins
- **WHEN** each fixed hash-join query in the native pipeline fixture is executed
- **THEN** its result multiset equals the captured native result
