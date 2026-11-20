## ADDED Requirements

### Requirement: Type support decisions read the contract table
Every decision whether Ladybug4j supports a logical type SHALL read the support class of that type's row in the contract logical type table. No module SHALL keep its own set, switch, or range of supported or known type codes. The binder SHALL accept an operation over a type only when the class is `QUERY`, and the column decoder SHALL decode a column only when the class is `SCAN` or `QUERY`.

#### Scenario: Binder rejects a type the table does not mark QUERY
- **WHEN** a query compares, projects, or calls a function over a `UUID` property, whose class is `CATALOG`
- **THEN** binding fails with the stable `LBJ-binder-unsupported-types` diagnostic

#### Scenario: Column decoder agrees with the table
- **WHEN** a column layout is requested for a catalog column of each logical type
- **THEN** a layout is returned for exactly the types whose class is `SCAN` or `QUERY`, and every other type fails with the unsupported-feature diagnostic

## REMOVED Requirements

### Requirement: Type support read from the contract table
**Reason**: Its scenario "No second type vocabulary" inspects the sites listed in change 25's `data/contract-facts.tsv`, which a fresh clone does not have; the contract table tests cover the rule.
**Migration**: Replaced by the added requirement "Type support decisions read the contract table".
