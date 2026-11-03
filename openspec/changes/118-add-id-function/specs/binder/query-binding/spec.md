# Spec Delta

## ADDED Requirements

### Requirement: The id function binds as native's rewrite
`id(x)` SHALL bind as native `v0.22.1` binds it: a node pattern argument becomes the node's internal ID, a relationship pattern argument the relationship's `_ID` property, and any other NODE, REL or STRUCT argument `struct_extract(x, "_ID")`. Other argument types SHALL fail with native's binder message.

#### Scenario: Node identities compared
- **WHEN** `MATCH (a:Tag)<-[:hasTag]-(m:Message)-[:hasTag]->(b:Tag) WHERE id(a) <> id(b) RETURN count(*)` runs on a fixture with repeated tags
- **THEN** it returns the count of pairs with different tags, equal to the native result

#### Scenario: Relationship identity
- **WHEN** a query returns `id(r)` for a relationship pattern `r`
- **THEN** each row holds the relationship's internal ID, as native returns it

#### Scenario: Unsupported argument type
- **WHEN** `id(1)` is bound
- **THEN** binding fails with native's message for the `ID` function's argument types
