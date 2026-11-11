# Spec Delta

## MODIFIED Requirements

### Requirement: Type support read from the contract table
Every decision whether Ladybug4j supports a logical type SHALL read the support class of that type's row in the contract logical type table. No module SHALL keep its own set, switch, or range of supported or known type codes. The binder SHALL accept an operation over a type only when the class is `QUERY`, and the column decoder SHALL decode a column only when the class is `SCAN` or `QUERY`.

#### Scenario: Binder rejects a type the table does not mark QUERY
- **WHEN** a query compares, projects, or calls a function over a `UUID` property, whose class is `CATALOG`
- **THEN** binding fails with the stable `LBJ-binder-unsupported-types` diagnostic, with the same text as before this change

#### Scenario: Column decoder agrees with the table
- **WHEN** a column layout is requested for a catalog column of each logical type
- **THEN** a layout is returned for exactly the types whose class is `SCAN` or `QUERY`, and every other type fails with the same unsupported-feature diagnostic as before this change

#### Scenario: No second type vocabulary
- **WHEN** every definition site of the per-type rows (`TYPE-<logical type>`, `TYPE-PHYS-*`, `TYPE-WIDTH-*`) and of `TYPE-SUPPORT-EXPRESSION` and `TYPE-SUPPORT-VECTOR-LAYOUT` in change 25's `data/contract-facts.tsv` is inspected after this change
- **THEN** each site is deleted or reads the contract tables
- **AND** the only remaining width literals are native on-disk widths that differ from the table width, such as the 8-byte stored `INTERNAL_ID` offset, which stay next to their decoder and fixture tests
