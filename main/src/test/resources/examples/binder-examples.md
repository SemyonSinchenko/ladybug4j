<!-- Checked examples for openspec/specs/binder/query-binding/spec.md. Each cypher block is followed by its expectation. -->

```cypher
MATCH (p:Person)-[:studyAt]->(o:Organisation), (p)-[:hasInterest]->(t:Tag)
WHERE o.name = "Indian_Institute_of_Science"
RETURN t.name, COUNT(*) AS tag_count ORDER BY tag_count DESC LIMIT 1
```
<!-- expect: bound t.name:STRING, tag_count:INT64 -->

```cypher
MATCH (p:Person) WHERE p.birthday > DATE("1990-01-01") RETURN DISTINCT p.ID
```
<!-- expect: bound p.ID:INT64 -->

```cypher
MATCH (p:Person) RETURN COUNT(p.ID) > 0 AS liked, COUNT(*)
```
<!-- expect: bound liked:BOOL, COUNT_STAR():INT64 -->

```cypher
RETURN "abc" CONTAINS "b" AS found, 1 < 2, true AND NULL
```
<!-- expect: bound found:BOOL, LESS_THAN(1,2):BOOL, :BOOL -->

```cypher
MATCH (p:Person) RETURN q.ID
```
<!-- expect: binder-error Binder exception: Variable q is not in scope. -->

```cypher
MATCH (p:Foo) RETURN p.ID
```
<!-- expect: binder-error Binder exception: Table Foo does not exist. -->

```cypher
MATCH (p:Person) RETURN dummy(p.ID)
```
<!-- expect: binder-error Catalog exception: function DUMMY does not exist. -->

```cypher
MATCH (p:Person) RETURN id(p)
```
<!-- expect: bound p._ID:INTERNAL_ID -->

```cypher
RETURN DATE("1990-13-01")
```
<!-- expect: binder-error Conversion exception: Error occurred during parsing date. Given: "1990-13-01". Expected format: (YYYY-MM-DD) -->

```cypher
MATCH (p:Person) RETURN p.ID LIMIT -1
```
<!-- expect: binder-error Runtime exception: The number of rows to skip/limit must be a non-negative integer. -->

```cypher
MATCH (p:Person) WHERE COUNT(p.ID) > 0 RETURN p.ID
```
<!-- expect: binder-error Cannot evaluate expression with type AGGREGATE_FUNCTION. -->

```cypher
MATCH (p:Person) RETURN all(x IN [1] WHERE p.ID > 1)
```
<!-- expect: unsupported LBJ-binder-unsupported-expressions -->

```cypher
MATCH (c:Comment) WHERE c.length > 1.5 RETURN c.ID
```
<!-- expect: bound c.ID:INT64 -->

```cypher
RETURN 170141183460469231731687303715884105728
```
<!-- expect: bound 170141183460469231731687303715884105728:UINT128 -->

```cypher
MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID
```
<!-- expect: unsupported LBJ-binder-unsupported-casts -->

```cypher
MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN count(e)
```
<!-- expect: unsupported LBJ-binder-unsupported-types -->

```cypher
MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID
```
<!-- expect: unsupported LBJ-binder-unsupported-patterns -->

```cypher
MATCH (p:Person) RETURN collect(p.firstName)
```
<!-- expect: bound COLLECT(p.firstName):STRING[] -->

```cypher
MATCH (p:Person) RETURN properties(p)
```
<!-- expect: unsupported LBJ-function-unsupported-builtin -->
