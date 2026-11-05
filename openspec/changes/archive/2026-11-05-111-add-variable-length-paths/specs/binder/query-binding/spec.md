## ADDED Requirements

### Requirement: Variable-length bounds
The binder SHALL bind a recursive relationship's bounds as native `bindVariableLengthRelBound` does: an empty upper bound becomes the maximum depth 30, and a lower bound of 0 is allowed. A lower bound above the upper bound and an upper bound above 30 MUST fail with the native messages. Bound texts that do not convert to an unsigned 32-bit integer MUST fail with the native conversion message.

#### Scenario: Default upper bound
- **WHEN** `MATCH (a:Person)-[:knows*]->(b:Person) RETURN count(*)` and `MATCH (a:Person)-[:knows*2..]->(b:Person) RETURN count(*)` are bound
- **THEN** their bounds are 1..30 and 2..30

#### Scenario: Inverted bounds
- **WHEN** `MATCH (a:Person)-[e:knows*3..2]->(b:Person) RETURN count(*)` is bound
- **THEN** binding fails with `Lower bound of rel e is greater than upperBound.`

#### Scenario: Upper bound above the maximum
- **WHEN** `MATCH (a:Person)-[e:knows*1..31]->(b:Person) RETURN count(*)` is bound
- **THEN** binding fails with `Upper bound of rel e exceeds maximum: 30.`

#### Scenario: Native messages are captured
- **WHEN** the binder compatibility corpus runs its variable-length entries, including an anonymous relationship with inverted bounds and a bound that overflows 32 bits
- **THEN** every message equals the one captured from native `v0.22.1`

### Requirement: Recursive relationship tables
A recursive relationship SHALL bind its relationship tables as a non-recursive one does: named types resolve in catalog order, and no type binds every relationship table. Its node tables SHALL be the union of every source and destination table of those relationship tables. The storage-direction rules for bwd-only and undirected patterns SHALL apply unchanged.

#### Scenario: Two relationship tables
- **WHEN** `MATCH (c:Comment)-[:replyOfComment|replyOfPost*1..3]->(m) RETURN count(*)` is bound
- **THEN** the recursive relationship holds both tables, and its node tables are `Comment` and `Post`

#### Scenario: Undirected over a single-direction table
- **WHEN** an undirected variable-length pattern matches a table stored in one direction only
- **THEN** binding fails with the native undirected storage-direction message

### Requirement: Path semantics come from the keyword
A recursive relationship without a type keyword SHALL bind as walk; `TRAIL` and `ACYCLIC` SHALL bind as trail and acyclic. No setting changes the default, as native's unused `recursive_pattern_semantic` does not.

#### Scenario: Keyword semantics
- **WHEN** the same pattern is bound without a keyword, with `TRAIL` and with `ACYCLIC`
- **THEN** the bound semantics are walk, trail and acyclic

### Requirement: Recursive comprehension predicates
The comprehension `(r, n | WHERE …)` SHALL bind with only `r` and `n` in scope. Its conjuncts SHALL be split into a relationship predicate over `r` and a node predicate over `n`. Inline properties `{k: v}` SHALL join the relationship predicate as equalities. A conjunct that uses both or neither variable MUST fail with the native message; a boolean literal conjunct is allowed.

#### Scenario: Split by variable
- **WHEN** `-[:R*1..2 (r, n | WHERE r.w > 1 AND n.x = 2)]->` is bound
- **THEN** the relationship predicate is `r.w > 1` and the node predicate is `n.x = 2`

#### Scenario: Conjunct over both variables
- **WHEN** a comprehension `WHERE` conjunct compares `r.x` with `n.y`
- **THEN** binding fails with the native `Cannot evaluate … because it depends on both r and n.` message

#### Scenario: Outer variables are not visible
- **WHEN** a comprehension `WHERE` refers to the pattern's source variable `a`
- **THEN** binding fails with `Variable a is not in scope.`

#### Scenario: Projection lists are a path-value placeholder
- **WHEN** a comprehension has projection lists `| {r.w}, {n.x}`
- **THEN** binding fails with `LBJ-binder-recursive-path`

### Requirement: Path variables bind for length
A named path SHALL bind its variable to a path over the element's nodes and relationships. A path variable and a recursive relationship variable SHALL be accepted only as the argument of `length`. `length` SHALL bind as native's rewrite: a recursive relationship gives its INT64 path length, and a path gives its fixed relationship count plus its recursive lengths.

#### Scenario: Length of a variable-length path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..3]->(b:Person) RETURN length(p), count(*)` is bound
- **THEN** `length(p)` binds to the recursive relationship's INT64 length and the column name equals the one native `v0.22.1` reports

#### Scenario: Length of a fixed path
- **WHEN** `MATCH p = (a:Person)-[:knows]->(b:Person) RETURN length(p)` is bound
- **THEN** `length(p)` binds to the INT64 literal 1

#### Scenario: Length that needs addition
- **WHEN** `length(p)` is bound for a path with one fixed and one recursive relationship
- **THEN** binding fails with `LBJ-binder-unsupported-expressions`, because integer addition is not implemented yet

#### Scenario: Length of something else
- **WHEN** `length(a.firstName)` is bound
- **THEN** binding fails with the native function-signature mismatch message captured from `v0.22.1` (`Function LENGTH did not receive correct arguments:` with actual `(STRING)` and expected `(RECURSIVE_REL)`), because native's only `LENGTH` overload takes `RECURSIVE_REL`

### Requirement: Path values are a placeholder
Any use of a path variable or a recursive relationship variable other than as the argument of `length` SHALL fail with `LBJ-binder-recursive-path` after its children are bound. This covers returning, comparing, grouping, ordering and passing it to any other function.

#### Scenario: Returning a path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN p` is bound
- **THEN** binding fails with `LBJ-binder-recursive-path`

#### Scenario: Path functions
- **WHEN** `nodes(p)`, `rels(p)`, `rels(e)` or `count(e)` is bound for a path `p` or a recursive relationship `e`
- **THEN** each fails with `LBJ-binder-recursive-path`, never with an unknown-function error

## MODIFIED Requirements

### Requirement: Unsupported binder categories
Unsupported constructs SHALL bind their children first, so that a native error inside them takes precedence, then fail with: `LBJ-binder-unsupported-expressions` (`OR`, `XOR`, `NOT`, `IS NULL`, `STARTS WITH`, `ENDS WITH`, `NULL` row count); `LBJ-binder-unsupported-literals` (DOUBLE, INT128, UINT128); `LBJ-binder-unsupported-casts` (implicit runtime casts, non-constant `DATE`); `LBJ-binder-unsupported-types` (`TIMESTAMP` operations, node and relationship projections); `LBJ-binder-unsupported-patterns` (several inline properties on one pattern, partitioned tables, attached-database relationship types); `LBJ-binder-recursive-path` (path values: path and recursive relationship variables outside `length`, and comprehension projection lists). A change that implements one of these constructs removes it from this list through its spec delta.

#### Scenario: Implicit cast
- **WHEN** `MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-casts`

#### Scenario: Two inline properties
- **WHEN** `MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive path value
- **WHEN** `MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e` is bound
- **THEN** it fails with `LBJ-binder-recursive-path`
