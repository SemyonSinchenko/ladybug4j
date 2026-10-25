# Binder

The binder turns one parsed `QUERY` statement into an immutable, fully typed, catalog-resolved
bound statement. It reproduces the binder of Ladybug `v0.21.1` for the benchmark subset: scoping,
label and property resolution, expression unique names, function resolution, constant folding,
aggregate analysis, result columns, and error text. Logical planning (stage 13) consumes the bound
statement and never sees a parser node or an unresolved name.

Every `cypher` example below is checked by `BinderDocExamplesTest` against the benchmark schema
catalog fixture. The HTML comment after an example states the outcome: `bound` with the result
columns, `binder-error` with the exact native message, or `unsupported` with the stable
diagnostic.

## Entry point

```java
CatalogSnapshot snapshot = CatalogReader.readSnapshot(pageFile, header);
FunctionRegistry functions = FunctionRegistry.builtIn();
BoundStatement bound = Binder.bind(Parser.parseQuery(text).get(0), snapshot, functions);
bound.dependencies().requireCompatible(snapshot, functions); // before execution
```

- `Binder.bind(Statement, CatalogSnapshot, FunctionRegistry)` reads its inputs and never mutates
  them; it performs no storage access and allocates no native memory. Each call owns its
  expression-ID counter, scope, and UTF-8 constant pool, so concurrent binds share nothing mutable
  and repeated binds produce equal results.
- `CatalogReader.readSnapshot` pairs the decoded catalog with its `CatalogVersion`: the header
  database ID and the SHA-256 of the exact consumed catalog section bytes.
- `BindingDependencies.requireCompatible` throws `StaleBindingException`
  (`LBJ-binder-stale-binding`) when the catalog version or the registry version differs.
  Rebinding against a mutated catalog stays behind the catalog DDL placeholder.

## Supported subset

A single-part `MATCH ... [WHERE] RETURN` query (the parser rejects `WITH`, `UNION`,
`OPTIONAL MATCH`, parameters, arithmetic, and similar constructs). Consecutive `MATCH` clauses
merge into one, as the native rewriter does.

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

## Bound model

`BoundRegularQuery` (the only `BoundStatement`) holds one `NormalizedSingleQuery` with one
`NormalizedQueryPart`: the merged `BoundMatchClause` and the `BoundProjectionBody` of `RETURN`, plus
the `BoundStatementResult` and the `BindingDependencies`.

- `BoundMatchClause`: a `QueryGraphCollection` of connected `QueryGraph`s and one `BOOL`
  predicate. The predicate ANDs, in native order, the internal-ID equalities of rewritten
  self-loops, then one `EQUALS` per inline property, then `WHERE`; each new predicate is the left
  operand.
- `BoundProjectionBody`: projected expressions with their aliases, grouping keys (every
  non-aggregate item when the projection aggregates, extended by pattern internal IDs), aggregates,
  order keys with directions, and the evaluated `SKIP`/`LIMIT` counts.
- `BoundStatementResult`: one column per item, named by its alias or the native rendering of the
  bound expression (`p.firstName`, `EQUALS(p.ID,1)`, `TO_DATE(1990-01-01)`, `COUNT(p._ID)`,
  `COUNT_STAR()`), with logical type and nullability. Duplicate names are allowed, as in native.

`BoundExpression` variants: `NodeExpression`, `RelExpression` (pattern expressions with sorted
table entries, properties, and `_ID`), `PropertyExpression`, `LiteralExpression` (a `BoundValue`),
`ScalarFunctionExpression` (comparisons, `AND`, `IS_NOT_NULL`, functions), and
`AggregateFunctionExpression`. Every expression carries its native unique name, logical type,
nullability, source span, and optional alias; equality and hashing follow the unique name.

Unique names follow native `Binder::getUniqueExpressionName` (`_<id>_<name>`) in the native call
order of `v0.21.1`: nodes and relationships consume one ID for their name and one for their label
literal (undirected relationships one more for `_DIRECTION`), literals one each, `forceCast` one
for its type-name literal even when the cast is static, and folding one for the folded literal.
Properties are `<variable unique name>.<property>`, functions `NAME(child unique names)`, and
`COUNT_STAR` takes a counter prefix. The benchmark goldens in
`main/src/test/resources/golden/binder/benchmark` pin this order.

After binding, the native `BoundStatementRewriter` steps run: label pruning by relationship
connectivity (a pattern may end with no tables, which plans to an empty result) and the
`ANY`-to-`STRING` resolution of projected untyped `NULL`s.

## Types and nullability

Expressions are typed with `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, and `DATE` (`INT32` days since
1970-01-01). `TIMESTAMP` properties bind and project with their type, but comparing, grouping,
ordering, deduplicating, or testing them is unsupported. Nullability is a Ladybug4j fact that never
changes native typing: properties and null literals are nullable; pattern internal IDs, non-null
literals, `IS_NOT_NULL`, `COUNT`, and `COUNT_STAR` are not; comparisons, `CONTAINS`, `TO_DATE`, and
`AND` are nullable when an input is.

String literals become pooled `Utf8Constant`s: two equal literals share one constant. Constant
expressions fold at bind time with `function.scalar`, and the folded literal keeps the original
rendering as its alias. `AND` with a boolean literal operand simplifies first, as native does.

```cypher
RETURN "abc" CONTAINS "b" AS found, 1 < 2, true AND NULL
```
<!-- expect: bound found:BOOL, LESS_THAN(1,2):BOOL, :BOOL -->

## Function registry

`FunctionRegistry.builtIn()` registers the comparisons, `AND`, `IS_NOT_NULL`, `CONTAINS`,
`TO_DATE` with its alias `DATE`, `COUNT` (every native type, with and without `DISTINCT`), and
`COUNT_STAR`. Each `FunctionOverload` declares parameter and return types, the `DISTINCT` flag,
`NullRule`, `Determinism`, `SideEffect`, `ErrorBehavior`, `ScalarImplementation`,
`VectorCapability`, and the code-generation ABI version. Comparisons and `COUNT` register every
native overload so matching and mismatch messages agree with native; overloads over types outside
the benchmark set are `UNIMPLEMENTED`. `native-function-names-v0.21.1.txt` (extracted by
`tools/extract-native-function-names.py`) separates a natively known function, which is
unsupported, from an unknown one, which fails with the native catalog message. Table functions are
a placeholder (`LBJ-function-table-functions`).

`FunctionRegistry.VERSION` is recorded in every bound statement. `FunctionRegistryTest` pins it
together with a SHA-256 fingerprint of every descriptor and the native name list, so any registry
change fails `./gradlew check` until the version is bumped. `extract-native-function-names.py
--check` compares the name list with `git show v0.21.1:` in the `ladybug/` checkout; the build must
not need that checkout, so the extractor check is run by hand whenever the list is regenerated.

## Errors

`BinderException` carries the exact native client message, including its prefix, and the span of
the offending parsed construct on the original query text.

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
RETURN DATE("1990-13-01")
```
<!-- expect: binder-error Conversion exception: Error occurred during parsing date. Given: "1990-13-01". Expected format: (YYYY-MM-DD) -->

Native raises two families of errors after binding; Ladybug4j raises them when binding finishes,
with the same text, so planning never sees them. Invalid `SKIP`/`LIMIT` values fail during native
planning:

```cypher
MATCH (p:Person) RETURN p.ID LIMIT -1
```
<!-- expect: binder-error Runtime exception: The number of rows to skip/limit must be a non-negative integer. -->

An aggregate outside the projection (in `WHERE`, an inline map, or `ORDER BY` without
aggregation) fails during native mapping with a message that has no exception prefix:

```cypher
MATCH (p:Person) WHERE COUNT(p.ID) > 0 RETURN p.ID
```
<!-- expect: binder-error Cannot evaluate expression with type AGGREGATE_FUNCTION. -->

## Unsupported features

Natively valid queries outside the subset fail with `UnsupportedFeatureException` and a stable
diagnostic, never with a fabricated binder message. A construct still binds its children first,
so a native error inside them keeps precedence.

| Diagnostic | Covers |
|---|---|
| `LBJ-binder-unsupported-expressions` | `OR`, `XOR`, `NOT`, `IS NULL`, `STARTS WITH`, `ENDS WITH`; `NULL` as a row count |
| `LBJ-binder-unsupported-literals` | `DOUBLE`, `INT128`, and `UINT128` literals |
| `LBJ-binder-unsupported-casts` | runtime casts native inserts for implicit conversions; `DATE` over a non-constant argument |
| `LBJ-binder-unsupported-types` | operations over `TIMESTAMP` and other non-benchmark types; node or relationship projections |
| `LBJ-binder-unsupported-patterns` | several inline properties on one pattern (native order depends on hash-map iteration); partitioned tables; attached-database relationship types |
| `LBJ-function-unsupported-builtin` | native built-in functions outside the registry, including `ROWID` and rewrite functions |
| `LBJ-binder-recursive-path` | recursive relationship patterns |

```cypher
MATCH (p:Person) WHERE p.ID = 1 OR p.ID = 2 RETURN p.ID
```
<!-- expect: unsupported LBJ-binder-unsupported-expressions -->

```cypher
MATCH (c:Comment) WHERE c.length > 1.5 RETURN c.ID
```
<!-- expect: unsupported LBJ-binder-unsupported-literals -->

```cypher
MATCH (p:Person) WHERE p.ID = "1" RETURN p.ID
```
<!-- expect: unsupported LBJ-binder-unsupported-casts -->

```cypher
MATCH (p:Person) WHERE p.creationDate > p.creationDate RETURN p.ID
```
<!-- expect: unsupported LBJ-binder-unsupported-types -->

```cypher
MATCH (p:Person {firstName: "Ann", lastName: "Lee"}) RETURN p.ID
```
<!-- expect: unsupported LBJ-binder-unsupported-patterns -->

```cypher
MATCH (p:Person) RETURN lower(p.firstName)
```
<!-- expect: unsupported LBJ-function-unsupported-builtin -->

## Validation

- `fixtures/native-v47/binder/corpus.yaml` and `expected.json` record the released `v0.21.1`
  library's outcome for every entry (columns, type IDs, folded values, or exact messages);
  `tools/generate-binder-fixtures.py --check` runs in `./gradlew check`, and
  `BinderOracleCorpusTest` binds every entry against the `bench-schema-only-db` catalog fixture.
- `BenchmarkBindingGoldenTest` pins unique names for the 30 benchmark queries;
  `BinderAuditAndDeterminismTest` proves no parser node or string constant is reachable and that
  repeated and concurrent binds agree.
- `BinderAuditAndDeterminismTest` also requires every node and relationship reference reachable
  from a bound statement to carry the final pattern state (entries after variable reuse, the
  self-loop rewrite, and label pruning).
- The catalog-backed binder tests live in `:main` because `:binder` may not depend on `:storage`.
