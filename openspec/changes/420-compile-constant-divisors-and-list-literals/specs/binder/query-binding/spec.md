## ADDED Requirements

### Requirement: Short constant lists bind as comparisons
The binder SHALL bind `x IN [c1, ..., cn]` as `x = c1 OR ... OR x = cn`, left-deep and in list order, when `x` is a property or a cast of one, the list is a literal of 1 to 8 non-null constants of `x`'s type after the implicit casts, and that type is `BOOL`, an integer type, `SERIAL`, `DATE` or `STRING`. The bound expression SHALL keep the `LIST_CONTAINS` call's unique name and rendering, so column names, explain output and plan identity are those of the call. Any other `IN` SHALL stay a `LIST_CONTAINS` call. Both forms have function/nested `IN` semantics: null exactly when `x` is null, true exactly when a constant equals `x`.

#### Scenario: A short list binds as comparisons
- **WHEN** `MATCH (p:Person) WHERE p.ID IN [1, 2, 3] RETURN p.ID` is bound
- **THEN** the predicate is an `OR` of `OR` and `EQUALS` calls whose unique name starts with `LIST_CONTAINS(LIST_CREATION(`

#### Scenario: Null elements and long lists stay list calls
- **WHEN** `p.ID IN [1, NULL]` or `p.ID IN [1, 2, 3, 4, 5, 6, 7, 8, 9]` is bound
- **THEN** it is a `LIST_CONTAINS` call, and `p.n IN [1, NULL]` is false, not null, where `p.n` is not 1

#### Scenario: The column keeps its name
- **WHEN** `MATCH (p:Person) RETURN p.small IN [1, 2]` runs over an `INT32` property
- **THEN** the column is named `LIST_CONTAINS(LIST_CREATION(1,2),CAST(p.small, INT64))`
