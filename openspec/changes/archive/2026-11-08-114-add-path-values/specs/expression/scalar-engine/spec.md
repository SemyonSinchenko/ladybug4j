# Spec Delta

## MODIFIED Requirements

### Requirement: Native evaluator families
Expression evaluation SHALL be organized by the native `v0.22.1` evaluator families: literal, reference, function, case, path, node/rel pattern, lambda parameter, and list lambda. Literal, reference, function, path, node/rel pattern, lambda parameter and list lambda evaluators are implemented for the declared query subset. Every other family SHALL exist as a placeholder that fails with a stable unsupported-feature diagnostic when an evaluator is created, before any buffer is allocated.

#### Scenario: Implemented families evaluate
- **WHEN** an expression tree of literals, column references, implemented functions, node or relationship values and path values is evaluated
- **THEN** each node is evaluated by the evaluator of its native family and produces the native result

#### Scenario: Placeholder family fails before allocation
- **WHEN** an evaluator is requested for a case expression
- **THEN** creation fails with the stable unsupported-feature diagnostic of that family, and the memory governor records no reservation

## ADDED Requirements

### Requirement: Path value assembly
The path evaluator SHALL assemble a named path from its segments in pattern order, as native's path evaluator does: each node value, then each recursive relationship's `_NODES` between its endpoints, and each fixed relationship value or recursive relationship's `_RELS`. Fields SHALL be matched by name, with null for a field a segment lacks. A path with no relationship SHALL hold only its first node; otherwise every endpoint node SHALL be written, as native writes it.

#### Scenario: Path of a variable-length segment
- **WHEN** a path `p = (a)-[e*1..3]->(b)` is assembled for a row whose `e` has intermediate nodes `[n1]` and relationships `[r1, r2]`
- **THEN** `_NODES` is `[a, n1, b]` and `_RELS` is `[r1, r2]`, each element with the path's field order

#### Scenario: Zero-length path
- **WHEN** `p = (a)-[e*0..2]->(b)` is assembled for the length-0 row
- **THEN** `_NODES` is `[a]` and `_RELS` is empty, as native `v0.22.1` returns

#### Scenario: Missing fields
- **WHEN** a path over node tables `P` and `Q` is assembled and `name` is declared only by `P`
- **THEN** every `Q` element of `_NODES` has a null `name` field, and every other field equals the segment's value

### Requirement: Path function semantics
`nodes` and `rels` SHALL return the path's `_NODES` and `_RELS` lists. `is_trail` SHALL return true exactly when no relationship `_ID` repeats in `_RELS`, and `is_acyclic` exactly when no node `_ID` repeats in `_NODES`, as native's path function executor. A null path SHALL give a null result. Each SHALL have one definition used by the row reference evaluator and every tier.

#### Scenario: Trail and acyclic checks
- **WHEN** `is_trail` and `is_acyclic` are evaluated over walks `0 → 1 → 0` and `0 → 1 → 2`
- **THEN** the first walk gives true and false, the second true and true

#### Scenario: Null path
- **WHEN** `nodes`, `rels`, `is_trail` and `is_acyclic` are evaluated over a null path row
- **THEN** each result row is null

### Requirement: Property list semantics
`properties(list, key)` SHALL return, for each graph list, the list of the named field of every element, in element order, with null where the element's field is null. A null list SHALL give null and an empty list an empty list.

#### Scenario: Weights of a path
- **WHEN** `properties(rels(p), 'w')` is evaluated over a path whose relationships have `w` values 5, null and 7
- **THEN** the result is `[5, NULL, 7]`

### Requirement: Quantifier semantics
`ALL`, `ANY`, `NONE` and `SINGLE` SHALL count the elements whose predicate is true, with a null predicate counted as not true, and return true exactly when the count equals the list size, is at least one, is zero, or is exactly one. A null list SHALL give null. The result SHALL be two-valued, as native `v0.22.1` evaluates it, and SHALL use the list lambda child domains.

#### Scenario: Null elements and predicates
- **WHEN** `all(x IN [1, NULL] WHERE x > 0)`, `any(x IN [NULL] WHERE x > 0)`, `none(x IN [NULL] WHERE x > 0)` and `single(x IN [1, 2, NULL] WHERE x > 1)` are evaluated
- **THEN** the results are false, false, true and true

#### Scenario: Empty and null lists
- **WHEN** each quantifier is evaluated over `[]` and over a null list
- **THEN** `ALL` and `NONE` give true, `ANY` and `SINGLE` give false over `[]`, and each gives null over the null list

#### Scenario: Quantifier over long lists
- **WHEN** selected parents carry lists spanning several child batches and captured thresholds
- **THEN** each parent's result uses its own elements and threshold, and the row reference, interpreted, eager and adaptive tiers agree

### Requirement: Graph value field extraction
`STRUCT_EXTRACT` SHALL accept a NODE or REL operand and return the named field, with the same null rules as for a STRUCT. List extraction, slices, reverse, transform and filter over graph lists SHALL copy whole element values through the shared nested definitions.

#### Scenario: Element field
- **WHEN** `r.w` is evaluated over the relationship elements of a path inside `list_transform`
- **THEN** each result equals that element's `w` field, null where the field is null

### Requirement: Path evaluation allocation
After warmup, path assembly, the path functions, `properties` and the quantifiers SHALL allocate no Java object per row or element and no native memory per steady-state batch inside warmed capacity, and SHALL reuse result vectors and child vectors across batches.

#### Scenario: Warm path batches
- **WHEN** path values of lengths 0 to 3 with STRING and LIST properties are assembled and passed to `nodes`, `rels`, `properties` and `ALL` over warmed batches of varying row counts
- **THEN** the per-thread allocated bytes stay within the documented per-batch constant, independent of the row count and path length
