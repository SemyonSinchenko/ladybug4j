# Spec Delta

## ADDED Requirements

### Requirement: Optional match clauses bind like match clauses
An `OPTIONAL_MATCH` clause SHALL bind through the same path as `MATCH`, as native `bindMatchClause` does: pattern, then WHERE, then the self-loop and inline-property rewrites ANDed into the clause's own predicate. Its new variables SHALL enter the scope, and names already in scope SHALL be reused. Native raises no binder error specific to optional matches, and Ladybug4j SHALL add none beyond its exclusions.

#### Scenario: Bound optional clause
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID` is bound
- **THEN** the final part holds two reading clauses in source order: the `MATCH` with no predicate, and the `OPTIONAL_MATCH` whose predicate is `b.ID > 3` and whose graph reuses `a`

#### Scenario: Inline property in an optional pattern
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person {ID: 3}) WHERE b.ID > 1 RETURN b.ID` is bound
- **THEN** the optional clause's predicate ANDs the inline `EQUALS` before the WHERE, as for `MATCH`

#### Scenario: Optional variable used later
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is bound
- **THEN** the third clause reuses the node `b` of the optional clause

#### Scenario: Unknown variable in an optional WHERE
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 RETURN a.ID` is bound
- **THEN** binding fails with `Variable z is not in scope.` and the span of `z`

### Requirement: Recursive patterns in optional matches are excluded
A recursive relationship or a named path inside an `OPTIONAL_MATCH` clause SHALL fail while binding with `LBJ-binder-unsupported-patterns`, after the clause's children bind so that a native error inside them takes precedence. Native plans such legs correlated and returns a non-null empty path for an unmatched named path; neither is specified for Ladybug4j yet.

#### Scenario: Optional variable-length relationship
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows*1..2]->(b:Person) RETURN a.ID, b.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Optional named path
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH p = (a)-[:knows]->(b:Person) RETURN a.ID` is bound
- **THEN** it fails with `LBJ-binder-unsupported-patterns`

#### Scenario: Recursive pattern in a plain match is unaffected
- **WHEN** a variable-length `MATCH` that binds before this change is followed by an `OPTIONAL MATCH` of one fixed-length relationship
- **THEN** it binds

## MODIFIED Requirements

### Requirement: Match normalization
Consecutive `MATCH` clauses SHALL merge into one only when every reading clause of the query part is a plain `MATCH`, as native `NormalizedQueryPartMatchRewriter` does. A part that contains an `OPTIONAL_MATCH` clause SHALL keep every reading clause separate, each with its own predicate. Merging never crosses a part. The match predicate SHALL AND, in order, internal-ID equalities of rewritten self-loops, one `EQUALS` per inline property, then `WHERE`, each new predicate as the left operand. When a projection aggregates, grouping keys SHALL be every non-aggregate item extended by pattern internal IDs. Duplicate result column names SHALL be allowed.

#### Scenario: Merged matches
- **WHEN** `MATCH (p:Person)-[:studyAt]->(o:Organisation), (p)-[:hasInterest]->(t:Tag) WHERE o.name = "Indian_Institute_of_Science" RETURN t.name, COUNT(*) AS tag_count ORDER BY tag_count DESC LIMIT 1` is bound
- **THEN** the columns are `t.name:STRING, tag_count:INT64`

#### Scenario: Optional clause blocks merging in its part
- **WHEN** `MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is bound
- **THEN** the final part holds three reading clauses, neither `MATCH` merged with the other

#### Scenario: Merging in another part is unaffected
- **WHEN** `MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) WITH b OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN c.ID` is bound
- **THEN** the first part holds one merged `MATCH`, and the final part holds the one `OPTIONAL_MATCH`

### Requirement: Post-binding rewrites
After binding, the native `BoundStatementRewriter` steps SHALL run: label pruning by relationship connectivity (a pattern left with no tables plans to an empty result) and `ANY`-to-`STRING` resolution of projected untyped `NULL`. Label pruning SHALL skip `OPTIONAL_MATCH` clauses, as native `MatchClausePatternLabelRewriter` does. Every node and relationship reference reachable from the bound statement MUST carry the final pattern state.

#### Scenario: Final pattern state
- **WHEN** a bound LDBC regression statement is audited
- **THEN** every reference reflects variable reuse, the self-loop rewrite, and label pruning

#### Scenario: Optional clause keeps its labels
- **WHEN** an `OPTIONAL MATCH` pattern names a node label set that label pruning would narrow in a `MATCH`
- **THEN** the optional clause's nodes keep every bound table

### Requirement: Nullability rules
Nullability SHALL never change native typing. Properties and null literals are nullable; pattern internal IDs, non-null literals, `IS_NOT_NULL`, `COUNT`, and `COUNT_STAR` are not; comparisons, `CONTAINS`, `TO_DATE`, and `AND` are nullable when an input is. A node or relationship first bound by an `OPTIONAL_MATCH` clause, its value, and its internal ID SHALL be nullable, and SHALL stay nullable in later clauses and parts that carry it.

#### Scenario: Count is non-null
- **WHEN** `MATCH (p:Person) RETURN COUNT(p.ID) > 0 AS liked, COUNT(*)` is bound
- **THEN** the columns are `liked:BOOL, COUNT_STAR():INT64` and `COUNT_STAR()` is non-nullable

#### Scenario: Optional variables are nullable
- **WHEN** `MATCH (a:Organisation) OPTIONAL MATCH (a)-[:organisationIsLocatedIn]->(b:Place) RETURN a, b` is bound
- **THEN** the column types are unchanged, the internal ID and value of `a` are non-nullable, and the internal ID and value of `b` are nullable

### Requirement: Unbound query shapes keep their stable codes
A parsed statement with more than one single query SHALL fail in the binder with the same `LBJ-parser-unsupported-syntax` diagnostic and syntax code that the parser uses for `UNION`. This covers statements built directly rather than parsed. The binder MUST NOT throw an untyped argument error for it. A statement with `WITH` query parts or `OPTIONAL_MATCH` clauses SHALL bind.

#### Scenario: Hand-built WITH part
- **WHEN** a parsed statement containing one query part is constructed directly and bound
- **THEN** it binds to two parts exactly as the parsed text of the same query does

#### Scenario: Hand-built optional clause
- **WHEN** a parsed statement whose match clause has type `OPTIONAL_MATCH` is constructed directly and bound
- **THEN** it binds exactly as the parsed text of the same query does

#### Scenario: Parsed rejections unchanged
- **WHEN** queries with `UNWIND`, `UNION`, or an `EXISTS` subquery are parsed
- **THEN** each fails in the parser with the same diagnostic and syntax code as before this change

#### Scenario: Hand-built union
- **WHEN** a parsed statement with two single queries is constructed directly and bound
- **THEN** binding fails with `LBJ-parser-unsupported-syntax` carrying the `UNION` syntax code, and no bound statement is observable
