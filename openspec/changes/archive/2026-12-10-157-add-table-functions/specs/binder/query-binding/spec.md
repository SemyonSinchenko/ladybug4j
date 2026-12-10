## MODIFIED Requirements

### Requirement: Function registry descriptors
The function registry SHALL expose scalar, aggregate, table, and rewrite descriptor families by upper-cased native name. Each resolved scalar or aggregate overload SHALL declare parameter and return types, null rule, determinism, side effects, error behavior, a scalar implementation identity, vector capability, and a codegen ABI version. A rewrite function set SHALL declare its native overloads as parameter-type lists in native order and nothing else, because native rewrite functions have no return type and no kernel. The table functions of the requirement "In-query CALL binding" SHALL be implemented; every other table function SHALL fail with the stable unsupported-feature diagnostic `LBJ-function-table-functions` naming it. A native rewrite function without a registered rewrite set SHALL fail with `LBJ-function-unsupported-builtin` after its arguments are bound.

#### Scenario: Resolved overload metadata
- **WHEN** `CONTAINS(STRING, STRING)` is resolved
- **THEN** the overload reports return `BOOLEAN`, null-propagating, deterministic, side-effect free, and its scalar implementation identity and ABI version

#### Scenario: Table function placeholder
- **WHEN** a table function is requested
- **THEN** the registry fails with the stable unsupported-feature diagnostic

#### Scenario: Rewrite function set
- **WHEN** the rewrite set for `id` is looked up
- **THEN** the registry returns `ID` with the overloads `(NODE)`, `(REL)`, `(STRUCT)` in that order

#### Scenario: Unregistered rewrite function
- **WHEN** `MATCH (a:Person)-[r:knows]->(b:Person) RETURN label(a)` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin`

## ADDED Requirements

### Requirement: In-query CALL binding
An in-query `CALL` SHALL bind native `v0.22.1`'s `show_tables`, `table_info`, `show_connection`, `show_sequences`, `show_macros`, `show_indexes`, `db_version`, `storage_version`, `show_official_extensions`, `show_attached_databases`, `show_warnings`, `show_loaded_extensions` and `show_projected_graphs` with native's column names and types, computing their rows at binding from the catalog snapshot and constant arguments, in catalog ID order. The binding SHALL follow native's rules and messages:
- an unknown name fails with `Catalog exception: function <name> does not exist.`; a scalar or aggregate name with `Binder exception: <name> is not a table or algorithm function.`; a standalone or unimplemented table function with `LBJ-function-table-functions`;
- a wrong argument count fails with native's `Function <name> did not receive correct arguments:` message; an argument that is not a constant after folding fails with `Binder exception: <expression> has type <type> but LITERAL,PARAMETER,PATTERN was expected.`, and a parameter argument is unsupported;
- a missing table fails with `Catalog exception: <name> does not exist in catalog.`, table names matching case-insensitively; `show_connection` over a node table fails with `Binder exception: Show connection can only be called on a rel table!`;
- `YIELD` names every output column exactly once, optionally renamed, or binding fails with `Binder exception: Output variables must all appear in the yield clause.`; each output becomes a new variable, and a name already in scope fails;
- the clause's `WHERE` filters its rows.

#### Scenario: Native rows of the benchmark schema
- **WHEN** `CALL table_info('Person') RETURN *` runs over the decoded benchmark catalog
- **THEN** it returns native's rows: property IDs 0 to 7 with their names, type renderings, `NULL` default expressions, and `primary key` true only for `ID`

#### Scenario: Rel table information
- **WHEN** `CALL table_info('knows') RETURN *` and `CALL show_connection('knows') RETURN *` run
- **THEN** they return `[1, creationDate, TIMESTAMP, NULL, both]` and `[Person, Person, ID, ID]`

#### Scenario: Yield and where
- **WHEN** `CALL show_tables() WHERE type = 'NODE' RETURN name` runs, and `CALL show_tables() YIELD name RETURN name` is bound
- **THEN** the first returns the eight node table names, and the second fails with native's yield message

#### Scenario: Unimplemented table function
- **WHEN** `CALL current_setting('threads') RETURN *` is bound
- **THEN** it fails with `LBJ-function-table-functions` naming `CURRENT_SETTING`
