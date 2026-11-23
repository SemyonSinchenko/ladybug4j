## MODIFIED Requirements

### Requirement: Recorded parser divergences
The projection alias SHALL live on `ProjectionItem`, not on the expression. Non-`QUERY` statements SHALL be rejected as unsupported before native transformer checks. `CREATE USER`/`CREATE ROLE` SHALL fail with the native message `Failed parse the statement. Do you forget to load the extension?`. A number literal followed by a property lookup SHALL keep the lookup, which a minus sign negates; native `v0.22.1` drops it (a recorded divergence, corpus intent `beyond-native`).

#### Scenario: DDL without primary key
- **WHEN** `CREATE NODE TABLE` without a primary key is parsed
- **THEN** it fails as unsupported `CREATE_TABLE`, not with the native primary-key message

#### Scenario: Literal property lookup
- **WHEN** `RETURN 5.x` is parsed and bound
- **THEN** the projection is the property lookup `x` on the literal `5`, binding fails with `Binder exception: 5 has data type INT64 but (NODE,REL,STRUCT,ANY) was expected.`, the message native gives for `RETURN (5).x`, and the parser corpus records native's column `5` for the entry `variant-property-on-number-literal` as `beyond-native`
