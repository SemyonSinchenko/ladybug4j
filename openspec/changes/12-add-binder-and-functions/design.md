# Design

## Context

Stages 01-11 deliver the decoded catalog snapshot (`catalog.Catalog`, built by
`storage.CatalogReader.read(PageFile, DatabaseHeader)`), byte-string kernels with
`function.string.Utf8Constant`/`Utf8ConstantPool`, and the parser AST (`parser.Statement`,
`parser.query.*`, `parser.expression.*`) with native raw names and `SourceSpan`s. Parser rejects
`WITH`, `UNION`, `OPTIONAL MATCH`, named/recursive paths, `RETURN *`, arithmetic, `CASE`,
parameters, and similar constructs, so this stage binds a single-part `MATCH … [WHERE] RETURN`
query only. Constructs the parser still accepts but the benchmark does not need (`OR`, `XOR`,
`NOT`, `IS NULL`, `STARTS WITH`, `ENDS WITH`, `DOUBLE`/`INT128`/`UINT128` literals) must be
rejected here explicitly.

Current binder/function code is stage-02 marker contracts: `BoundStatement`, `BoundExpression`,
`QueryGraph` (empty interfaces, placeholder support entries), `RecursivePath` (placeholder),
`FunctionDescriptor` (marker), `FunctionKind`. `dependency-edges.json` already allows `binder →
common, parser, catalog, function` and `function → common, catalog`; `binder/build.gradle.kts`
declares only `:common`. There is no logical-type vocabulary outside the serialized frame records
(`common.compat.ser.SerializedLogicalType`, `catalog.LogicalTypeFrame`).

Native facts gathered from `ladybug/src` (the checkout is `v0.21.2-103`, so every fact must be
re-confirmed with `git -C ladybug show v0.21.1:<path>`; between the tag and HEAD the binder differs
in `bind_graph_pattern.cpp`, `bind_projection_clause.cpp` (scope checks by identity vs alias),
`bind_variable_expression.cpp` (comments), and `expression_binder.cpp` (HEAD adds arithmetic
simplification and `tryFoldExpression`)):

- Unique names: `Binder::getUniqueExpressionName` = `"_" + lastExpressionId++ + "_" + name`.
  Nodes/rels `_N_<var>` (anonymous: `_N_`), literals `_N_<value>`, properties
  `<uniqueVar>.<prop>`, scalar functions `NAME(child unique names joined by ",")`, aggregates
  `NAME(DISTINCT? …)`, zero-argument aggregates prefixed (`_N_COUNT_STAR()`). Equality and hash are
  by unique name. Node/rel internal ID is property `_ID` of type `INTERNAL_ID`.
- Column names come from the bound expression, not raw text: alias, else `toString()` —
  `rawVar.<catalog property spelling>`, variable name, literal `toString()`, `NAME(c1,c2)`,
  `COUNT(DISTINCT x)`, `COUNT_STAR()`. Folded constants keep the original rendering as alias.
- Scope: ordered expressions plus a case-insensitive name map; insert never overwrites.
- Labels: none → all node tables; several → union; sorted by table ID. Reused node variable binds
  the same expression (labels replace entries if the earlier pattern had none, else extend).
  Reused rel variable always fails. Rel types resolve to rel-group entries; `<-` makes the right
  node the source; undirected requires `BOTH` storage and adds a `_DIRECTION` variable.
  Inline maps bind into property data (node: force cast, rel: implicit cast), then
  `rewriteMatchPattern` ANDs `EQUALS(prop, value)` into `WHERE`. Self-loops are rewritten with a
  fresh node and an internal-ID equality.
- Functions: names upper-cased; scalar overloads chosen by summed `getCastCost`, ties by
  `getBestMatch`; aggregates require exact types and matching `DISTINCT`; comparisons bypass cost
  matching via `tryCombineDataType` and force-cast both sides (STRING/ANY literals yield to the
  other side, so `DATE` vs string literal becomes `DATE`; `INT32` vs `INT64` becomes `INT64`).
  `AND` casts children to `BOOL`, three-valued. `DATE(...)` is an alias of `TO_DATE` (STRING →
  DATE), folded when constant. `COUNT` is registered for every type × DISTINCT, node/rel arguments
  rewritten to internal ID; `COUNT(*)` is `COUNT_STAR`.
- Projection: an item containing an aggregate contributes aggregates, other items become group
  keys, extended by node/rel internal IDs when both kinds exist. With aggregation or `DISTINCT`,
  `ORDER BY` scope is reset to projection items keyed by alias or raw parsed text; otherwise aliases
  are added to the existing scope. `SKIP`/`LIMIT` must be literal/parameter (binder), and their
  value is validated at mapping time (`Cannot evaluate {} as a valid {} number.`).
- Messages: `Binder exception: ` prefix for binder errors, `Catalog exception: ` for
  `function {NAME} does not exist.`; templates for unknown variable/property/table, label kind,
  reuse, argument mismatch, comparison mismatch, implicit cast, nested aggregation. An aggregate in
  `WHERE` has no binder check; native fails at physical mapping with
  `Cannot evaluate expression with type AGGREGATE_FUNCTION.`
- Physical forms: `DATE` = `int32` days since 1970-01-01; `TIMESTAMP` = `int64` microseconds;
  `INTERNAL_ID` = `(offset, tableID)`.

Corrections after re-reading every fact at `v0.21.1` (task 1.1; cited lines are listed in
`fixtures/native-v47/binder/binder-fixture-manifest.json` `nativeFacts`, behavior pinned by the
oracle corpus):

- Folding at the tag is `simplifyExpression` (boolean simplification: `AND`/`OR`/`NOT` with a
  `BOOL` literal child collapse to that child or literal) followed by
  `ConstantExpressionVisitor::needFold`; any non-literal expression whose leaves are all literals
  folds. `WHERE true AND x` therefore binds as `x`, and `RETURN true AND false` returns the
  `False` literal itself.
- Expression IDs: every node and relationship creation consumes two IDs (its unique name, then the
  label literal built by `LabelFunction::rewriteFunc`); an undirected relationship consumes one
  more for its `_DIRECTION` variable between them. `forceCast` always allocates a literal for the
  target type name, so node inline maps and casted comparison operands consume IDs even when the
  cast is static. Folding allocates a fresh literal ID after its inputs.
- Comparisons: a STRING literal never allows a type change; STRING yields to the other side
  through `canAlwaysCast`, so `p.ID = "1"` casts the string to `INT64` and `p.firstName = 1`
  casts the property to `INT64` at runtime (both unsupported here). Two NULL literals combine to
  `INT8`. `DATE` vs `INT64`/`BOOL` is a type mismatch.
- `Binder::bind` ends with `BoundStatementRewriter`: consecutive `MATCH` clauses merge into one
  (collections merged, predicates `AND`ed), `QueryGraphLabelAnalyzer::pruneLabel` prunes node and
  relationship entries by connectivity with `throwOnViolate = false` (pruning to no entries binds),
  and `DefaultTypeSolver` turns `ANY` projection and order-by expressions into `STRING`.
- Query-graph merging prepends the new pattern part: the merged graph lists the new part's nodes
  and rels before those of the graph it absorbed.
- Column names: an unaliased expression uses its bound rendering (`EQUALS(p.ID,1)`,
  `TO_DATE(1990-01-01)`, `COUNT(p._ID)` for a node argument); string literals render unquoted,
  booleans as `True`/`False`, NULL as the empty string. `RETURN` does not reject duplicate column
  names.
- Aggregates in `WHERE` or inline maps fail at execution with the unprefixed message
  `Cannot evaluate expression with type AGGREGATE_FUNCTION.`; invalid `SKIP`/`LIMIT` values fail
  during prepare with `Runtime exception: The number of rows to skip/limit must be a non-negative
  integer.` (`LIMIT NULL` hits a native assertion and is excluded from the corpus).
- `MATCH (a:L1), (a:L2)` binds natively but crashes at execution (`unordered_map::at`); it is not
  an oracle entry.

Implementation notes (decisions refined while coding; the decisions below stay authoritative
otherwise):

- `LogicalTypeId` lists the whole native enumeration (D1): the native `COUNT` mismatch message
  renders every registered overload type. `LogicalType` represents types without extra type
  information plus id-only `NODE`/`REL` for pattern expressions.
- Comparisons and `COUNT` register every native overload in native order (D2); overloads over
  non-benchmark types carry `ScalarImplementation.UNIMPLEMENTED`, and binding to one is
  `LBJ-binder-unsupported-types`. `COUNT(NODE)`/`COUNT(REL)` are implemented through the
  internal-ID rewrite.
- `IS_NOT_NULL`, `AND`, and comparisons are `ScalarFunctionExpression`s with their native
  expression type, as native models them; there is no separate `NullOperatorExpression` (D3).
- The UTF-8 constant pool is binding-scoped: literals retain their immutable constants, so the
  statement needs no pool (D3).
- Several inline properties on one pattern are `LBJ-binder-unsupported-patterns`: native iterates
  them from a case-insensitive `unordered_map`, so their predicate order follows libstdc++ bucket
  order. Attached-database relationship types and partitioned node tables use the same feature.
- An aggregate in `ORDER BY` of a non-aggregating projection fails like one in `WHERE` (native
  mapping message), checked after the `SKIP`/`LIMIT` values (D7).
- The binder may not depend on `:storage`, so the catalog-backed acceptance tests (oracle corpus,
  goldens, audit, determinism, doc examples) live in `:main` and the goldens in
  `main/src/test/resources/golden/binder/benchmark` (D10).
- The oracle also records up to three result rows per bound entry, which pins folded constant
  values and date renderings (D10).

See `proposal.md` for motivation and `specs/binder/query-binding/spec.md` for the contract.

## Goals / Non-Goals

**Goals:**
- One immutable bound-statement model that stages 13-17 consume without re-resolving anything.
- Native-equal column names, types, accept/reject, and error text for the supported subset,
  proven by an oracle corpus on the released `v0.21.1` library.
- A function registry whose descriptors carry every semantic/effect fact later stages need for
  legality, folding, scalar evaluation, and code generation.

**Non-Goals:**
- Vectorized function evaluation, selection/validity handling, and expression evaluators (stage
  15); per-value scalar implementations here serve bind-time folding and as the semantic reference.
- `WITH`, multi-part queries, `UNION`, `OPTIONAL MATCH`, parameters, macros, rewrite functions,
  recursive patterns: still rejected by the parser or existing placeholders.
- Planning-time label pruning, filter pushdown, or join decisions (stages 13-14).
- Wiring `main.PreparedStatement`/`Connection` to the binder; the dependency check API is
  delivered here and consumed when the client API is implemented.

## Decisions

### D1. Logical types live in `common.types`

Add `common.types.LogicalTypeId` (enum, native `LogicalTypeID` codes as `StableCode`, only values
the binder needs plus `ANY`, `INT32`, `TIMESTAMP`, `DOUBLE`, `INT128`, `UINT128` for rejection and
cast-cost tables), `PhysicalTypeId` (native codes), and `LogicalType` (record: id plus derived
physical type; no extra-type info is needed for benchmark types). The native codes are the same
constants `SerializedLogicalType` already declares; `LogicalType.fromSerialized` maps a frame
identity and rejects unknown/nested identities, so there is still one native type vocabulary.

Nullability is a Ladybug4j analysis fact, not part of the native type: it is a `boolean nullable`
on each bound expression (properties nullable; non-null literals and `COUNT`/`COUNT_STAR`
non-null; null-propagating functions nullable when any child is). It never changes native typing
or naming.

*Alternative:* derive types from `LogicalTypeFrame` in `catalog` — rejected: `function` and later
`expression`/`codegen` modules need types without depending on catalog decoding records.

### D2. Function registry in `function`

- `FunctionDescriptor` becomes a record: upper-cased native name, `FunctionKind`, ordered list of
  `FunctionOverload`. `FunctionOverload` (record): parameter types, return type, `distinct` flag
  (aggregates), `NullRule` (`PROPAGATE`, `THREE_VALUED_AND`, `NEVER_NULL_INPUT_SENSITIVE` for
  `IS_NOT_NULL`, `IGNORE_NULLS` for `COUNT`), `Determinism`, `SideEffect`, `ErrorBehavior`
  (`NEVER`, `CONVERSION`), `ScalarImplementation` (enum identity of the per-value implementation),
  `VectorCapability` (`SCALAR_ONLY`, `BYTE_STRING_KERNEL`, `PRIMITIVE_LANES`), and
  `codegenAbiVersion` (int). All enums carry stable codes.
- `FunctionRegistry` (immutable, built by a static `builtIn()` factory over explicit registration
  code, no reflection or discovery; each call returns an equal, independent instance, so there is
  no hidden singleton) exposes `lookup(name)`, `version()` (a constant string bumped by any
  registry change, enforced by a test pinning it next to a fingerprint of every descriptor and the
  native name list), and the native name list (D4). Table-function lookup
  fails through the existing placeholder mechanism (`LBJ-function-table-functions`).
- `function.scalar` holds per-value implementations over primitives (`long`, `int` days, `boolean`
  plus explicit null flags, `Utf8Constant`/byte views via the existing `StringKernels`) with no
  boxing: comparisons per type, three-valued `AND`, `CONTAINS`, `IS_NOT_NULL`, and
  `DateParser` (a direct port of `v0.21.1` `Date::fromCString`/`tryConvertDate` with native
  conversion messages). `COUNT`/`COUNT_STAR` carry semantics metadata only; their accumulation
  belongs to the aggregate operators of stages 16/18.
- Matching (`FunctionMatcher`, package-private) ports `matchFunction`, `getCastCost` (only the
  rows reachable from the registered types, plus `ANY`), `getBestMatch`, aggregate matching, and
  the mismatch message format.

*Alternative:* register functions as `FunctionDescriptor` subclasses per family — rejected: deep
hierarchy for data that fits in records and enums.

### D3. Bound model: sealed records in `binder`, frozen after patterns

- `BoundExpression` becomes a sealed interface (unique name, `LogicalType`, nullability,
  `SourceSpan`, children, `toString()` = native rendering, equality by unique name) with records
  `NodeExpression`, `RelExpression` (source/destination node unique names, direction, rel-group
  entries), `PropertyExpression` (variable unique name, raw variable name, catalog property name,
  per-table property IDs), `LiteralExpression` (`BoundValue`: `Int64Value`, `BooleanValue`,
  `DateValue(int days)`, `StringValue(Utf8Constant)`, `NullValue`), `ScalarFunctionExpression`,
  `AggregateFunctionExpression` (both referencing their resolved `FunctionOverload`), and
  `NullOperatorExpression` (`IS_NOT_NULL`). Every bound expression carries an optional alias, as
  native `Expression::setAlias` does; equality ignores it.
- `QueryGraph` and `QueryGraphCollection` become records (nodes, rels in native order).
  `BoundMatchClause` (collection, optional predicate, `MatchClauseType`), `BoundProjectionBody`
  (distinct, projection items, group-by, aggregates, order-by with ascending flags, `OptionalLong`
  skip/limit), `NormalizedQueryPart`, `NormalizedSingleQuery`, `BoundRegularQuery implements
  BoundStatement`, and `BoundStatementResult` (columns: name, `LogicalType`, nullability,
  expression) mirror native names.
- Native mutates one shared `NodeExpression`/`RelExpression` on variable reuse, the self-loop
  rewrite, and label pruning (which runs after `RETURN` is bound). Ladybug4j keeps package-private
  mutable node/rel states for the whole bind and publishes immutable record snapshots; once
  merging and pruning are done, every node and relationship reference in the predicate and
  projection is replaced by its final snapshot, so the query graph and expressions agree. A reuse
  that would change labels after a dependent property was bound is rejected as unsupported if the
  oracle shows native output that the frozen model cannot reproduce.
- The `Utf8ConstantPool` is binding-scoped: one bind call interns its literals and closes the pool
  when it returns. Bound literals keep their heap-backed immutable `Utf8Constant`s, so the
  statement needs no pool.

*Alternative:* port the mutable native classes directly — rejected: later stages read the model
concurrently and must not observe mutation.

### D4. Native function names separate "unsupported" from "does not exist"

Ladybug4j registers only the benchmark subset. Answering `function LOWER does not exist.` for a
function native supports would fabricate a binder error. A checked-in name list
`function/src/main/resources/.../native-function-names-v0.21.1.txt` (upper-cased names and
aliases from the tag's `function_collection.cpp`, extracted by `tools/extract-native-function-
names.py` with provenance in its header, verified by `--check` against `git show v0.21.1:`; that
check needs the `ladybug/` checkout, so it runs by hand when the list is regenerated, while the
registry fingerprint test pins the committed list inside `./gradlew check`) lets
the binder raise `UnsupportedFeatureException` (`LBJ-function-unsupported-builtin`) for natively
known names and the native catalog message only for unknown ones. Parser-level operators that
native lowers to functions or expression types (`OR`, `XOR`, `NOT`, `IS_NULL`, `STARTS_WITH`,
`ENDS_WITH`) reject through `LBJ-binder-unsupported-expressions` with the operator as feature.

### D5. Binder structure mirrors native files

Public `Binder` with a static `bind(Statement, CatalogSnapshot, FunctionRegistry)`; each call
creates one package-private `BindingState` holding the expression-id counter, scope, constant pool,
and pattern states, so concurrent binds share nothing mutable. Package-private collaborators follow native file responsibilities:
`BinderScope`, `GraphPatternBinder` (`bind_graph_pattern.cpp`), `MatchBinder` (`bind_match.cpp`,
including `rewriteMatchPattern`), `ExpressionBinder` (literal, variable, property, comparison,
boolean, null-operator, function binding and folding), `ProjectionBinder`
(`bind_projection_clause.cpp`), and `QueryBinder` (`bind_query.cpp`). Each method cites its native
counterpart in Javadoc only where an order or rule is non-obvious. Unique-name allocation follows
the tag's call order exactly; goldens pin it.

### D6. Folding and comparison binding

Comparison binding ports `tryCombineDataType` and force casts: a string literal force-cast to
`DATE` folds through `DateParser`; an `INT64` vs `INT64` comparison needs no cast; combinations
with no supported cast path (anything producing `INT128`, `DOUBLE`, `TIMESTAMP`, or a runtime cast
node) reject as unsupported rather than inserting an unimplemented cast. Constant folding follows
the tag's `ExpressionBinder` condition (re-verified at `v0.21.1`, not HEAD's `tryFoldExpression`)
and evaluates with the `function.scalar` implementations; a foldable constant expression whose
function has no Ladybug4j implementation rejects as unsupported. Folded literals keep the native
alias rendering, so column names match.

### D7. Projection, aggregates, ORDER BY, SKIP/LIMIT

`ProjectionBinder` ports native grouping (aggregate collection, group keys, internal-ID key
extension), `ORDER BY` scope reset keyed by alias or raw parsed text (the parser AST already
carries native raw names), and nested-aggregate detection. `SKIP`/`LIMIT` require a literal (the
parser rejects parameters); the binder evaluates the `INT64` value immediately and raises the
native mapping-time message for invalid values, so planning never sees an unchecked limit. An
aggregate in `WHERE` or an inline map is rejected during binding with the exact native mapping
message recorded by the oracle (D10), which keeps text parity while failing before planning.

### D8. Errors

`BinderException` (public, extends `RuntimeException`) carries the full native message, including
the native `Binder exception: ` / `Catalog exception: ` / `Conversion exception: ` /
`Runtime exception: ` prefix as the oracle records it, plus the `SourceSpan` of the offending parsed
node. Unsupported-but-valid constructs throw `UnsupportedFeatureException` with entries in
`BinderContracts`/`FunctionContracts`; binder errors never reuse that type. Native error
precedence is preserved by binding in native order, so the first failing construct matches the
oracle.

### D9. Catalog snapshot identity and dependency check

Add `catalog.CatalogSnapshot` (record: `Catalog`, `CatalogVersion(databaseId, catalogSha256)`).
`storage.CatalogReader` gains a method returning the snapshot, hashing the exact consumed catalog
section bytes. A bound statement records `BindingDependencies(catalogVersion,
functionRegistryVersion)`; `requireCompatible(CatalogSnapshot, FunctionRegistry)` throws
`StaleBindingException` (stable diagnostic `LBJ-binder-stale-binding`) on any difference.
Mutable-catalog rebinding stays behind the existing `CatalogDdl` placeholder.

*Alternative:* object identity of the `Catalog` — rejected: equal decodes of the same file would
spuriously differ, and identity says nothing about the durable source.

### D10. Native oracle corpus

`tools/generate-binder-fixtures.py`, sharing the restricted-YAML reader and `liblbug` loading of
`generate-parser-fixtures.py` (same released asset, URL, SHA-256, `lbug_get_version()` check),
creates a throwaway database from `benchmark/harness/workload/schema-generation/schema.cypher`
(schema only; empty tables still return column metadata) in a temp directory, then for each entry
of `fixtures/native-v47/binder/corpus.yaml` runs `lbug_connection_prepare` and, on success,
`lbug_prepared_statement` execution, recording outcome (`bound`, `binder-error`, `catalog-error`,
`conversion-error`, `runtime-error`, and `plain-error` for the unprefixed mapping message of an
aggregate outside the projection), exact message, and column names plus `LogicalTypeID` codes
into `expected.json` and a manifest with hashes. Each entry runs in a child process with
`timeout=`; `--check` verifies hashes and corpus intent agreement without the oracle and joins the
`check` gate. Corpus intents add `unsupported` (Ladybug4j feature id; native outcome must be
`bound`). Java tests bind against the stage-06 `bench-schema-only-db` catalog fixture (same
schema), compare columns and types for `bound`, message and span for errors, and feature identity
for `unsupported`; a coverage test requires an entry per supported function, per in-scope native
message template, and per unsupported feature.

Unique names are not visible through the C API; they are pinned by reviewed goldens
(`main/src/test/resources/golden/binder/benchmark/qNN.bound`, test-only deterministic renderer,
regenerated only with `-Dladybug4j.updateGoldens=true`). Stage 13/19 `EXPLAIN` comparisons can
tighten this later.

## Risks / Trade-offs

- [The checkout is past the tag and `expression_binder.cpp` folding differs] → every cited fact is
  re-read with `git show v0.21.1:`; corpus entries cover folding and boolean literals.
- [Rejecting natively valid casts/operators narrows the accepted language] → each rejection is an
  explicit unsupported feature with a corpus entry; widening is a deliberate later change.
- [Raising the aggregate-in-WHERE and LIMIT-value errors at bind time diverges in phase from
  native] → message text is identical and both fail before any execution; documented in
  `docs/binder.md`.
- [Unique-name allocation order cannot be compared with the oracle directly] → goldens reviewed
  against the tag source; later `EXPLAIN` differential checks.
- [Date parsing has many native edge cases] → direct port plus a corpus of valid/invalid date
  strings recorded from the oracle.
- [Freezing builders differs from native mutation] → oracle entries for label-on-reuse orders;
  unreproducible orders reject as unsupported, never bind differently.

## Migration Plan

Not applicable: internal stage-02 markers (`BoundStatement`, `BoundExpression`, `QueryGraph`,
`FunctionDescriptor`) are replaced in place, with support entries, `docs/architecture-map.md`,
`ProposalPlaceholderAuditTest`, `OwnershipMetadataTest`, and the support matrix updated in the
same change. No on-disk format is introduced.
