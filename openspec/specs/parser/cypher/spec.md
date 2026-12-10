# cypher Specification

## Purpose

Defines the Ladybug v0.22.1-derived Cypher parser: an attributed, reproducibly generated grammar, a native-shaped immutable AST with source positions and native raw names for the benchmark syntax, and source-located diagnostics for syntax errors and parsed-but-unsupported language features.

## Requirements

### Requirement: Attributed pinned grammar
The parser SHALL be generated only from the committed grammar derived from Ladybug `v0.22.1` `scripts/antlr4/Cypher.g4`, with recorded upstream URL, tag, commit, blob, and checksums, the Ladybug MIT and openCypher Apache-2.0 notices, and a modification log naming every Java-target change. The build MUST NOT read the `ladybug/` checkout.

#### Scenario: Provenance matches committed grammar
- **WHEN** the repository verification gates run
- **THEN** the committed grammar checksum equals the provenance manifest and every listed modification has a recorded reason

#### Scenario: Unlogged grammar edit is rejected
- **WHEN** the committed grammar bytes change without a matching manifest checksum and modification entry
- **THEN** provenance verification fails before any parser test runs

#### Scenario: Notices are shipped
- **WHEN** the distribution is assembled
- **THEN** it contains the Ladybug MIT notice, the openCypher Apache-2.0 notice, and the grammar provenance manifest

### Requirement: Recognized syntax matches the pinned grammar
Java-target adaptations SHALL change only target-language declarations and actions; the set of accepted and rejected inputs MUST equal that of the pinned native parser. Generated parser sources MUST be reproducible build outputs and MUST NOT be hand-edited or committed.

#### Scenario: Acceptance agrees with the native oracle
- **WHEN** every statement of the committed syntax corpus is parsed
- **THEN** each one is accepted or rejected by the Java parser exactly as recorded from the released `v0.22.1` native library given the exact, unpreprocessed input

#### Scenario: Regeneration is reproducible
- **WHEN** the parser sources are generated twice from the same grammar and toolchain
- **THEN** the generated sources are byte-identical

### Requirement: Statement splitting and lexical handling
The parser SHALL accept one or more statements separated or terminated by `;`, with surrounding whitespace, line and block comments, and leading blank lines as the native parser does, returning statements in source order. Empty or whitespace-only input MUST fail with a parser diagnostic.

#### Scenario: Multiple statements
- **WHEN** input contains two read queries separated by `;` and ending with `;`
- **THEN** two statements are returned in source order, each with its own source span

#### Scenario: Comments and whitespace
- **WHEN** a benchmark query contains leading newlines, indentation, and line or block comments between clauses
- **THEN** it produces the same AST as the comment-free form, apart from source positions

#### Scenario: Empty input
- **WHEN** the input is empty or contains only whitespace and comments
- **THEN** parsing fails with a parser diagnostic and returns no statement

### Requirement: Identifiers and literals follow native rules
Keywords SHALL be case-insensitive; backtick-escaped identifiers MUST yield their unescaped name and an empty escaped identifier MUST be rejected. String literals MUST be unescaped with the native escape rules; integer literals MUST be typed as native does (INT64, then INT128, then UINT128) and decimals as DOUBLE.

#### Scenario: Escaped identifier
- **WHEN** a query uses `` `first name` `` as a property key
- **THEN** the property name is `first name`

#### Scenario: Empty escaped identifier
- **WHEN** a query uses ``` `` ``` as a variable
- **THEN** parsing fails with the native empty-token message at that token

#### Scenario: String escapes
- **WHEN** string literals use `\"`, `\'`, `\\`, `\n`, `\t`, and `\uHHHH` escapes in single or double quotes
- **THEN** the literal values equal the native unescaped strings

#### Scenario: Benchmark identifiers are INT64
- **WHEN** `{ID: 962077547172}` or `p.ID = 1649268446863` is parsed
- **THEN** the literal is an INT64 value with the exact digits as raw name

### Requirement: Native-shaped statement AST
A parsed statement SHALL be an immutable tree mirroring native parser concepts: statement type, regular query with union parts, single queries of query parts, reading clauses, match clause with optional flag and WHERE, pattern elements and chains, node and relationship patterns, and the return projection body. Statement types MUST use the native `StatementType` names.

#### Scenario: Single match-return query
- **WHEN** benchmark query 6 is parsed
- **THEN** the result is one `QUERY` statement with one single query, one non-optional match clause, one pattern element, a WHERE expression, and a return projection of one item

#### Scenario: AST is immutable
- **WHEN** a caller obtains child lists from any AST node
- **THEN** the lists cannot be modified and the node is safe to share between threads

### Requirement: Graph pattern transformation
The parser SHALL transform comma-separated pattern elements, chained node/relationship patterns, optional and anonymous variables, node labels, relationship types, `->`/`<-`/undirected directions, and inline property maps into pattern nodes in source order. A variable repeated across elements MUST be kept as the same name, never merged or renamed.

#### Scenario: Connected multi-element pattern
- **WHEN** benchmark query 7 is parsed
- **THEN** the match clause holds two pattern elements: a chain of four nodes with directions `<-`, `->`, `->`, and a second element starting from the shared variable `c`

#### Scenario: Anonymous nodes and inline property map
- **WHEN** benchmark query 14 is parsed
- **THEN** the two `Tag`/`Tagclass` nodes have no variable name and the `Tagclass` node carries the property entry `name` with the string literal `Athlete`

#### Scenario: Anonymous relationship variable
- **WHEN** a relationship pattern has a type but no variable
- **THEN** the relationship pattern records the type, direction, and an absent variable name rather than a generated one

### Requirement: Benchmark expression transformation
The parser SHALL transform property access, variables, literals, function calls, `DATE(...)`, `AND`, comparisons, `CONTAINS`, `IS NULL`/`IS NOT NULL`, `COUNT(*)`, and `COUNT(DISTINCT ...)` into parsed expressions with the native expression type and native function name, preserving argument order and the distinct flag.

#### Scenario: CONTAINS is a function call
- **WHEN** `post.content CONTAINS "Zulu"` is parsed
- **THEN** it becomes a function expression named as native `CONTAINS` with children property `post.content` and string literal `Zulu`

#### Scenario: Count star and count distinct
- **WHEN** `COUNT(*)` and `COUNT(DISTINCT p.ID)` are parsed
- **THEN** the first is the native count-star function with no children and the second is function `COUNT` with the distinct flag set and one property child

#### Scenario: Null test and inequality
- **WHEN** `c.content IS NOT NULL` and `o.type <> "university"` are parsed
- **THEN** they become `IS_NOT_NULL` over the property and `NOT_EQUALS` over the property and literal

#### Scenario: Comparison over an aggregate
- **WHEN** `COUNT(DISTINCT c.ID) > 0` is parsed
- **THEN** it becomes `GREATER_THAN` whose left child is the distinct `COUNT` function and whose right child is INT64 `0`

### Requirement: Operator precedence and associativity
Expression trees SHALL follow the pinned grammar's precedence and associativity: `OR` < `XOR` < `AND` < `NOT` < comparison < string/list/null operators < arithmetic < unary < property/atom. Chained `AND`, `OR`, and `XOR` MUST build left-deep binary trees as native does, and non-binary comparison chains MUST fail with the native diagnostic.

#### Scenario: AND binds tighter than OR
- **WHEN** `a.x = 1 OR a.y = 2 AND a.z = 3` is parsed
- **THEN** the root is `OR` whose right child is the `AND` of the two last comparisons

#### Scenario: Benchmark conjunction
- **WHEN** a WHERE clause joins three comparisons with `AND`
- **THEN** the root `AND` has the `AND` of the first two comparisons as left child and the third comparison as right child

#### Scenario: Non-binary comparison
- **WHEN** `a.x = b.y = c.z` is parsed
- **THEN** parsing fails with the native non-binary comparison message at the native location

### Requirement: Native raw names and aliases
Every parsed expression SHALL carry the raw name the native transformer derives for it, and every projection item MUST carry its explicit alias when present. Raw names MUST be derived from the native `v0.22.1` transformer rules, not reconstructed from normalized text. A negated numeric literal SHALL keep its sign in its raw name.

#### Scenario: Unaliased projection raw names
- **WHEN** benchmark query 1 is parsed
- **THEN** the projection items have raw names `p.firstName` and `p.lastName` and no aliases

#### Scenario: Aliased aggregate comparison
- **WHEN** benchmark query 21 is parsed
- **THEN** the single projection item has alias `liked` and the raw name the native rules produce for `COUNT(p.ID) > 0`

#### Scenario: Negative literal raw name
- **WHEN** `RETURN -5` is parsed
- **THEN** the literal's raw name is `-5`, as native `v0.22.1` derives it

### Requirement: Projection modifiers
The parser SHALL transform `RETURN`, `RETURN DISTINCT`, aliases, `ORDER BY` with per-key `ASC`/`DESC`, `SKIP`, and `LIMIT` into the projection body, preserving item and key order. SKIP and LIMIT MUST stay parsed expressions, not evaluated by the parser. The star `*` of `RETURN *` and `WITH *`, alone or followed by further items, SHALL be recorded as a star item at its position with its span, as native `ExpressionType::STAR` is; the property star `a.*` MUST still fail as unsupported.

#### Scenario: Order by descending with limit
- **WHEN** benchmark query 11 is parsed
- **THEN** the projection body has two items, one order key `num_e` marked descending, and limit expression INT64 `1`

#### Scenario: Distinct projection
- **WHEN** benchmark query 5 is parsed
- **THEN** the projection body is marked distinct with two items and limit INT64 `10`

#### Scenario: Star projection is unsupported
- **WHEN** `MATCH (a:Person) RETURN *` or `MATCH (a:Person) WITH *, a.ID AS id RETURN *` is parsed
- **THEN** parsing succeeds, and each star is a star item with the span of its `*`, followed in the WITH by the aliased item `id`

#### Scenario: Property star stays unsupported
- **WHEN** `MATCH (a:Person) RETURN a.*` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for star property lookup and the span of `.*`

### Requirement: Every benchmark query has a stable AST
Each of the 30 committed benchmark queries SHALL parse into exactly one statement whose deterministic AST rendering, including raw names and source spans, equals its committed golden. Any rendering change MUST be visible as a golden diff.

#### Scenario: All benchmark goldens match
- **WHEN** the benchmark parse test runs over `q01.cypher` through `q30.cypher`
- **THEN** every query yields one `QUERY` statement and its rendering equals the committed golden

#### Scenario: Parsing is deterministic
- **WHEN** the same benchmark query is parsed repeatedly and on several threads
- **THEN** every result renders identically

### Requirement: Source positions
Every statement, clause, pattern, projection item, and expression node SHALL carry a source span of start and end code-point offsets plus one-based line and zero-based column, measured on the original input. Diagnostics MUST report positions in the same coordinates as the native parser.

#### Scenario: Expression span
- **WHEN** a WHERE expression in a multi-line benchmark query is parsed
- **THEN** its span covers exactly the expression's characters and its line/column point at its first token

#### Scenario: Non-ASCII text before an error
- **WHEN** a string literal containing multi-byte UTF-8 characters precedes a syntax error on the same line
- **THEN** the reported column counts code points, matching the native oracle

### Requirement: Native syntax diagnostics
Syntax errors SHALL fail the whole input with a deterministic parser diagnostic carrying the native message text, line, and offset: the native custom messages for `RETURN` not at end, `!=`, empty tokens, and non-binary comparisons, the native no-viable-alternative message, and ANTLR's default messages otherwise. No partial statement list MUST be returned.

#### Scenario: Uninvoked native hooks
- **WHEN** the parser subclass is built
- **THEN** all six native `notify*` hooks carry their native messages, even though the `v0.22.1` grammar invokes only the `RETURN`-not-at-end, `!=`, empty-token, and non-binary-comparison hooks

#### Scenario: Missing RETURN
- **WHEN** `MATCH (a:Person)` is parsed
- **THEN** parsing fails with the native "Invalid input <MATCH (a:Person)>: expected rule oC_SingleQuery" message and location recorded from the `v0.22.1` oracle

#### Scenario: Invalid not-equal operator
- **WHEN** `MATCH (a) WHERE a.x != 1 RETURN a` is parsed
- **THEN** parsing fails with the native `!=` message at the operator

#### Scenario: Error in a later statement
- **WHEN** a valid statement is followed by `;` and a malformed statement
- **THEN** parsing fails for the whole input and no statement is returned

#### Scenario: Messages agree with the oracle
- **WHEN** each committed syntax-error corpus entry is parsed
- **THEN** the message, line, and offset equal those recorded from the `v0.22.1` oracle

### Requirement: Unsupported syntax fails with source location
Input the grammar accepts but whose construct is not yet transformed (a `PLACEHOLDER` or excluded `PARTIAL` support entry) SHALL fail with the stable unsupported-feature diagnostic naming a parser feature identifier and the exact source span of the unsupported construct. Writes, DDL, transactions, and other non-query statements MUST NOT be reinterpreted, dropped, or partially parsed.

#### Scenario: Write clause is not ignored
- **WHEN** `MATCH (a:Person) SET a.x = 1 RETURN a` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for updating clauses and the span of `SET a.x = 1`

#### Scenario: Unsupported statement kind
- **WHEN** `CREATE NODE TABLE T(id INT64, PRIMARY KEY(id))`, `BEGIN TRANSACTION`, or `COPY T FROM 'x.csv'` is parsed
- **THEN** parsing fails with a feature identifier for that statement type and the statement's span

#### Scenario: Unsupported expression
- **WHEN** a read query uses a factorial or a bitwise operator
- **THEN** parsing fails with a feature identifier for that expression kind and the expression's span

#### Scenario: Unsupported query structure
- **WHEN** a read query uses `LOAD FROM`, including inside a `WITH` query part
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Join hint on an optional match
- **WHEN** an `OPTIONAL MATCH` clause carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier and span as for a hinted `MATCH`

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts

### Requirement: Valid-but-unsupported corpus
A committed corpus of Ladybug statements that the native oracle parses successfully SHALL each produce either a supported AST or the expected unsupported feature identifier and span. The corpus MUST cover every statement type and every unsupported clause and expression category the transformer recognizes.

#### Scenario: Corpus outcomes are stable
- **WHEN** the corpus test runs
- **THEN** every entry produces its recorded outcome and feature identifier, and no entry is silently accepted with a construct dropped

#### Scenario: Corpus coverage is checked
- **WHEN** a feature identifier exists without a corpus entry
- **THEN** the coverage check fails

### Requirement: Original text stays diagnostic-only
The parser SHALL retain the original query text only to render diagnostics and AST spans. AST values MUST expose typed literals, names, and spans, and nothing in the parser output MAY be intended for interpolation into generated Java source.

#### Scenario: Literal values are typed
- **WHEN** a string, integer, double, boolean, or null literal is parsed
- **THEN** its AST value is a typed literal value and its source text is available only through the span and raw name

### Requirement: Parser module boundary
The parser SHALL depend only on `common` and the ANTLR runtime, and MUST NOT reference catalog, storage, binder, processor, or codegen types. Generated ANTLR types MUST NOT appear in any public parser API signature or support entry.

#### Scenario: Dependency direction
- **WHEN** the architecture dependency tests run
- **THEN** no parser class references a module other than `common` and the ANTLR runtime

#### Scenario: Generated classes are not public contracts
- **WHEN** the public parser API and support inventory are inspected
- **THEN** no generated ANTLR type appears in any public signature or support entry

### Requirement: Input trimming and failure classes
The parser SHALL trim leading C-locale whitespace (space, `\t`, `\n`, `\v`, `\f`, `\r`) before parsing; `ParserException` line and offset SHALL be measured after the trim while spans use the original input; spans MUST exclude surrounding whitespace and comments, and lines break on `\n` only. An integer beyond UINT128, or an unsigned decimal with a leading `0` followed by a digit, MUST fail with `ConversionException`; `-01.5` MUST be accepted.

#### Scenario: Conversion failures
- **WHEN** `RETURN 340282366920938463463374607431768211456` or `RETURN 01.5` is parsed
- **THEN** parsing fails with `ConversionException`

#### Scenario: Leading blank lines
- **WHEN** a syntax error follows two leading blank lines
- **THEN** the reported line excludes them while the span locates the token in the original input

### Requirement: Escape and raw-name details
A `\u`/`\U` escape that is a surrogate, beyond U+10FFFF, or a `\U` with fewer than eight hex digits MUST fail as `INVALID_UNICODE_ESCAPE` with the string literal's span; `\x` escapes SHALL be kept verbatim; a doubled backtick SHALL denote one backtick. Raw names SHALL join `AND`/`OR`/`XOR` children with ` AND `/` OR `/` XOR `, prefix `NOT `, and append a space plus the operator text for string and null operators; a negated number literal SHALL keep its unsigned raw name.

#### Scenario: Surrogate escape
- **WHEN** `RETURN '\uD83D\uDE00'` is parsed
- **THEN** it fails as `INVALID_UNICODE_ESCAPE` with the span of the string literal

#### Scenario: CONTAINS raw name
- **WHEN** `post.content CONTAINS "Zulu"` is parsed
- **THEN** its raw name is `post.content  CONTAINS "Zulu"` with two spaces

### Requirement: Recorded parser divergences
The projection alias SHALL live on `ProjectionItem`, not on the expression. Non-`QUERY` statements SHALL be rejected as unsupported before native transformer checks. `CREATE USER`/`CREATE ROLE` SHALL fail with the native message `Failed parse the statement. Do you forget to load the extension?`. A number literal followed by a property lookup SHALL keep the lookup, which a minus sign negates; native `v0.22.1` drops it (a recorded divergence, corpus intent `beyond-native`).

#### Scenario: DDL without primary key
- **WHEN** `CREATE NODE TABLE` without a primary key is parsed
- **THEN** it fails as unsupported `CREATE_TABLE`, not with the native primary-key message

#### Scenario: Literal property lookup
- **WHEN** `RETURN 5.x` is parsed and bound
- **THEN** the projection is the property lookup `x` on the literal `5`, binding fails with `Binder exception: 5 has data type INT64 but (NODE,REL,STRUCT,ANY) was expected.`, the message native gives for `RETURN (5).x`, and the parser corpus records native's column `5` for the entry `variant-property-on-number-literal` as `beyond-native`

### Requirement: Pinned list expression transformation
The parser SHALL transform list literals, extraction, colon and dot-dot slices, IN and lambda function arguments according to the pinned native transformer, preserving child order, raw names and spans. Missing list entries SHALL become null arguments. It SHALL use the existing grammar without accepting bracket-comprehension syntax absent from that grammar.

#### Scenario: List literal holes
- **WHEN** `RETURN [1,,3]` or `RETURN []` is parsed
- **THEN** its LIST_CREATION arguments are respectively 1, null, 3 and no arguments, with native raw names and original spans

#### Scenario: Native operator lowering
- **WHEN** `RETURN 2 IN [1,2], [1,2][-1], [1,2][:]` is parsed
- **THEN** the expressions lower to LIST_CONTAINS(list, element), LIST_EXTRACT(list, index), and LIST_SLICE(list, 1, -1), preserving native argument order

#### Scenario: Lambda syntax
- **WHEN** `RETURN list_transform([1,2], x -> x), list_filter([1,2], x -> x > 1)` is parsed
- **THEN** each lambda records its parameter names and expression body with source spans, without treating its text as executable code

#### Scenario: No invented comprehension syntax
- **WHEN** `RETURN [x IN [1,2] | x]` is parsed
- **THEN** it fails according to the pinned grammar rather than being accepted as a new syntax extension

### Requirement: Variable-length relationship transformation
The parser SHALL transform a relationship pattern with `*` into a recursive relationship pattern that records its kind, its lower and upper bound texts, and its optional recursive comprehension. No type keyword means walk; `TRAIL` and `ACYCLIC` set those kinds. Bound texts follow native defaults: lower `1` and upper empty when omitted, and `*k` sets both to `k`.

#### Scenario: Range forms
- **WHEN** `-[:R*]->`, `-[:R*2]->`, `-[:R*..3]->`, `-[:R*2..]->` and `-[:R*1..3]->` are parsed
- **THEN** their bound texts are (`1`, empty), (`2`, `2`), (`1`, `3`), (`2`, empty) and (`1`, `3`), and each kind is walk

#### Scenario: Path semantics keywords
- **WHEN** `-[e:R* TRAIL 1..2]->` and `-[e:R* ACYCLIC 1..2]->` are parsed
- **THEN** the first pattern has kind trail and the second kind acyclic, each with variable `e` and type `R`

#### Scenario: Recursive comprehension
- **WHEN** `-[:R*1..3 (r, n | WHERE r.w > 1 AND n.x = 2)]->` is parsed
- **THEN** the pattern records relationship variable `r`, node variable `n`, the `WHERE` expression, and no projection lists

### Requirement: Named path transformation
The parser SHALL transform `p = <pattern element>` into a pattern element that carries the path variable `p` and its source span.

#### Scenario: Named variable-length path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN length(p)` is parsed
- **THEN** the match clause holds one pattern element named `p`, with a recursive relationship pattern between `a` and `b`

### Requirement: Pinned struct literal and named argument transformation
The parser SHALL transform a struct literal `{name: expr, ...}` into `STRUCT_PACK`, with each field named by its symbolic name or its unescaped string-literal key, in source order. A named function argument `name := expr` SHALL become an ordinary child of its function that carries `name` as its native optional-argument name and alias. Raw names and spans SHALL follow the pinned transformer.

#### Scenario: Struct literal fields
- **WHEN** ``RETURN {a: 1, "b c": 'x', `d e`: [1]}`` is parsed
- **THEN** the projection is `STRUCT_PACK` with children `1`, `'x'`, `[1]` named `a`, `b c` and `d e`, and native raw name and span

#### Scenario: Named arguments
- **WHEN** `RETURN union_value(age := 36), struct_pack(a := 1, b := 2), size(x := [1])` is parsed
- **THEN** each named argument is a child in source order that carries its name, and no unsupported named-argument diagnostic is raised

#### Scenario: No map literal syntax
- **WHEN** `RETURN map(['a'], [1])` is parsed
- **THEN** it is an ordinary call of the function `MAP`, because the pinned grammar has no map-literal expression

### Requirement: Quantifier transformation
The parser SHALL transform `ALL`, `ANY`, `NONE` and `SINGLE` `(x IN list WHERE predicate)` as the pinned native transformer does: a function call named `ALL`, `ANY`, `NONE` or `SINGLE` whose children are the list expression and a lambda with the one parameter `x` and the predicate as its body. Raw names and spans SHALL follow the pinned transformer. Quantifiers SHALL no longer fail as unsupported syntax.

#### Scenario: Quantifier shapes
- **WHEN** `RETURN all(x IN [1,2] WHERE x > 0), any(x IN [1] WHERE x = 1), none(x IN [] WHERE x = 1), single(x IN [1,2] WHERE x = 2)` is parsed
- **THEN** the four projections are function calls `ALL`, `ANY`, `NONE` and `SINGLE`, each with the list as its first child and a lambda over `x` as its second, and their raw names equal the native transformer's

#### Scenario: Quantifier over a path function
- **WHEN** `MATCH p = (a)-[:R*1..2]->(b) WHERE all(r IN rels(p) WHERE r.w > 1) RETURN b` is parsed
- **THEN** the `WHERE` expression is an `ALL` call over `rels(p)` with a lambda over `r`, and parsing reports no unsupported syntax

#### Scenario: Quantifier without WHERE
- **WHEN** `RETURN all(x IN [1,2])` is parsed
- **THEN** it fails with the native syntax diagnostic, because the pinned grammar requires the `WHERE` part

### Requirement: Query parts and WITH
The parser SHALL transform each `iC_QueryPart` of a multi-part query into a query part, in source order, that holds its reading clauses, its `WITH` projection body, and its optional `WITH … WHERE` expression, as native `transformWith` does. The final single-part query SHALL keep its reading clauses and `RETURN`. Raw names and spans SHALL follow the pinned transformer.

#### Scenario: Two parts
- **WHEN** `MATCH (a:Person) WITH a, a.ID AS id WHERE id > 1 MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is parsed
- **THEN** the single query has one query part with one match clause, a projection body of items `a` and `a.ID AS id`, and the WHERE expression `id > 1`, followed by one match clause and a return projection of `b.ID`

#### Scenario: Projection modifiers in WITH
- **WHEN** `MATCH (a:Person) WITH DISTINCT a.ID AS id ORDER BY id DESC SKIP 1 LIMIT 2 RETURN id` is parsed
- **THEN** the query part's projection body is distinct with one item, one descending order key `id`, skip INT64 `1` and limit INT64 `2`

#### Scenario: Several WITH parts
- **WHEN** a query has three `WITH` clauses before its `RETURN`
- **THEN** it has three query parts in source order

#### Scenario: Unaliased WITH item is syntax
- **WHEN** `MATCH (a:Person) WITH a.ID RETURN 1` is parsed
- **THEN** parsing succeeds and the item has no alias; the native alias error is the binder's

#### Scenario: Query ending with WITH
- **WHEN** `MATCH (a:Person) WITH a` is parsed
- **THEN** it fails with the native syntax error recorded by the `v0.22.1` oracle in the syntax-error corpus

### Requirement: Optional match clauses
`OPTIONAL MATCH` SHALL become a match clause of type `OPTIONAL_MATCH` (native code 1) with its pattern elements, its own WHERE and its span, in any query part and in any position among the reading clauses, as native `transformMatch` does. The parser SHALL NOT merge, reorder or drop reading clauses. Its unsupported-syntax entry SHALL be removed and its code 42 retired, not reused.

#### Scenario: Optional match after a match
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID` is parsed
- **THEN** the single query has two reading clauses in source order, the first of type `MATCH` without WHERE and the second of type `OPTIONAL_MATCH` whose WHERE is the comparison

#### Scenario: Optional match as the first clause
- **WHEN** `OPTIONAL MATCH (a:Person) RETURN a.ID` is parsed
- **THEN** it parses to one reading clause of type `OPTIONAL_MATCH`, where it previously failed with `LBJ-parser-unsupported-clauses`

#### Scenario: Optional match inside a WITH part
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WITH a, b OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN a.ID, c.ID` is parsed
- **THEN** the first part holds a `MATCH` and an `OPTIONAL_MATCH` clause, and the final reading clauses hold one `OPTIONAL_MATCH` clause

#### Scenario: Retired code
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `OPTIONAL_MATCH`, and no entry uses code 42

### Requirement: Subquery expressions
`EXISTS { MATCH … }` and `COUNT { MATCH … }` SHALL become a subquery expression, as native `transformExistCountSubquery` builds it: its subquery type (`COUNT` code 1, `EXISTS` code 2), its pattern elements, its optional WHERE, its span, and its raw name, the source text of the subquery. It SHALL be allowed wherever an atom is.

#### Scenario: Exists subquery in a WHERE
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN a.ID` is parsed
- **THEN** the WHERE is a subquery expression of type `EXISTS` with one pattern element and the WHERE `b.ID > 3`, where it previously failed with `LBJ-parser-unsupported-expressions`

#### Scenario: Count subquery in a projection
- **WHEN** `MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n` is parsed
- **THEN** the second projection item is a subquery expression of type `COUNT` aliased `n`, whose raw name is the subquery's source text

#### Scenario: Several pattern parts
- **WHEN** a subquery's pattern lists two comma-separated pattern parts
- **THEN** the subquery expression holds both pattern elements in source order

#### Scenario: Nested subquery
- **WHEN** a subquery's WHERE contains another `EXISTS` subquery
- **THEN** the inner subquery is an expression inside the outer subquery's WHERE

#### Scenario: Short form is a syntax error
- **WHEN** `MATCH (a:Person) WHERE EXISTS { (a)-[:knows]->(b) } RETURN a.ID` is parsed
- **THEN** it fails with the native syntax diagnostic, because the pinned grammar requires `MATCH` inside the braces

#### Scenario: Join hint inside a subquery
- **WHEN** a subquery carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier as for a hinted `MATCH`, with the hint's span

### Requirement: Pattern expressions become exists subqueries
A pattern expression, a node pattern followed by at least one relationship chain in expression position, SHALL become a subquery expression of type `EXISTS` with that single pattern element and no WHERE, as native `transformPathPattern` does. `NOT` before it SHALL wrap the subquery expression.

#### Scenario: Negated pattern expression
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN a.ID` is parsed
- **THEN** the WHERE is a `NOT` operator over a subquery expression of type `EXISTS` holding the pattern `(b)-[:knows]->(a)` and no WHERE

#### Scenario: Plain pattern expression
- **WHEN** `MATCH (a:Person) WHERE (a)-[:knows]->() RETURN a.ID` is parsed
- **THEN** the WHERE is a subquery expression of type `EXISTS`, where it previously failed with `LBJ-parser-unsupported-expressions`

### Requirement: Retired subquery syntax codes
The unsupported-syntax entries `SUBQUERY` (code 90) and `PATTERN_EXPRESSION` (code 91) SHALL be removed and their codes retired, not reused. The parser corpus SHALL pin the accepted subquery and pattern-expression shapes in place of their rejections.

#### Scenario: Retired codes
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `SUBQUERY` or `PATTERN_EXPRESSION`, and no entry uses code 90 or 91

#### Scenario: Corpus pins accepted shapes
- **WHEN** the parser corpus runs
- **THEN** its exists, count, nested, negated and plain pattern-expression entries parse to the committed AST, and no entry expects a subquery rejection

### Requirement: Arithmetic transformation
Binary `+`, `-`, `*`, `/`, `%` and `^` SHALL become function expressions named by the operator symbol, folded left-deep, with the native raw name `<left> <op> <right>`. A unary minus on an operand that is not a number literal SHALL wrap it in one `NEGATE` function per minus sign. Minus signs on a number literal SHALL keep folding into the literal.

#### Scenario: Left-deep addition
- **WHEN** `a.x + 1 - a.y` is parsed
- **THEN** the root is function `-` whose left child is function `+` over `a.x` and `1`, and whose right child is `a.y`

#### Scenario: Multiplication binds tighter
- **WHEN** `a.x + a.y * 2 % 3` is parsed
- **THEN** the root is `+`, and its right child is `%` over `*` of `a.y` and `2`, and `3`

#### Scenario: Power
- **WHEN** `a.x ^ 2` is parsed
- **THEN** it becomes function `^` over `a.x` and `2`

#### Scenario: Negated property
- **WHEN** `- - a.x` and `-5` are parsed
- **THEN** the first becomes `NEGATE(NEGATE(a.x))` and the second the INT64 literal `-5`

#### Scenario: Raw names
- **WHEN** an unaliased projection `a.x + 1` and `-a.x` are parsed
- **THEN** their raw names equal those the native `v0.22.1` transformer derives

### Requirement: CASE transformation
`CASE` SHALL become a parsed case expression holding the optional case operand, the WHEN/THEN alternatives in source order and the optional ELSE, with the raw name native derives from the expression's text.

#### Scenario: Searched case
- **WHEN** `CASE WHEN a.x > 1 THEN 'big' ELSE 'small' END` is parsed
- **THEN** it becomes a case expression with no case operand, one alternative and an ELSE

#### Scenario: Simple case
- **WHEN** `CASE a.x WHEN 1 THEN 'one' WHEN 2 THEN 'two' END` is parsed
- **THEN** it becomes a case expression with operand `a.x`, two alternatives in source order and no ELSE

#### Scenario: Case raw name keeps whitespace
- **WHEN** an unaliased `CASE  WHEN a.x > 1 THEN 1 END` is parsed
- **THEN** its raw name equals the native raw name for that text

### Requirement: Retired arithmetic and CASE syntax codes
The unsupported-syntax entries `ARITHMETIC_OPERATOR` (code 80) and `CASE_EXPRESSION` (code 87) SHALL be removed and their codes retired, not reused. `UNARY_OPERATOR` (code 81) SHALL remain for factorial only. The parser corpus SHALL pin the accepted arithmetic and CASE shapes in place of their rejections.

#### Scenario: Retired codes
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `ARITHMETIC_OPERATOR` or `CASE_EXPRESSION`, and no entry uses code 80 or 87

#### Scenario: Factorial stays unsupported
- **WHEN** `RETURN 5!` is parsed
- **THEN** parsing fails with identifier `UNARY_OPERATOR` and the span of the factorial expression

#### Scenario: Corpus pins accepted shapes
- **WHEN** the parser corpus runs
- **THEN** its arithmetic, unary minus, power, searched CASE and simple CASE entries parse, and no entry expects an arithmetic or CASE rejection; the tree shapes and raw names of these forms are pinned by the transformation scenarios above

### Requirement: Parameter expressions
A `$name` or `$<decimal integer>` atom SHALL parse to a parameter expression of native expression type `PARAMETER` (100). Its name SHALL be the raw text after `$`, exactly as native `transformParameterExpression` takes it: a backquoted name keeps its backquotes. Its raw name SHALL be the whole atom text, and its span SHALL cover the atom.

#### Scenario: Named parameter
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID` is parsed
- **THEN** the right operand of the comparison is a parameter expression named `id` with raw name `$id` and the span of `$id`

#### Scenario: Numbered parameter
- **WHEN** `RETURN $1 + 1` is parsed
- **THEN** the left operand of `+` is a parameter expression named `1`

#### Scenario: Backquoted name keeps its quotes
- **WHEN** ``RETURN $`my p` `` is parsed
- **THEN** the parameter expression is named `` `my p` ``, as native names it

#### Scenario: Parameter in a property map
- **WHEN** `MATCH (p:Person {ID: $id}) RETURN p.ID` is parsed
- **THEN** the inline property map holds a parameter expression for `ID`

#### Scenario: Parameter as a whole property map
- **WHEN** `MATCH (n $param) RETURN n` is parsed
- **THEN** parsing fails with the native syntax error recorded in the parser corpus, as the grammar rejects it

### Requirement: Cast transformation
`CAST(x AS <type>)` and `CAST(x, y)` SHALL parse to a function expression named `CAST`, as native `transformFunctionInvocation` does. For the `AS` form the second child SHALL be a `STRING` literal holding native's type-name text of the data type; for the comma form the children SHALL be the two parsed arguments. The raw name SHALL be the whole invocation text as native takes it.

#### Scenario: Cast with AS
- **WHEN** `RETURN CAST(1 AS INT8)` is parsed
- **THEN** the item is a function expression `CAST` with the children `1` and the `STRING` literal `INT8`, and its raw name equals native's

#### Scenario: Cast with a type-name argument
- **WHEN** `RETURN CAST(1, 'UINT16')` is parsed
- **THEN** the item is a function expression `CAST` with the children `1` and the `STRING` literal `UINT16`

#### Scenario: Nested type name
- **WHEN** `RETURN CAST([1] AS INT8[])` is parsed
- **THEN** the second child is the `STRING` literal of native's rendering of the list type, and binding decides whether the cast is supported

### Requirement: Retired cast syntax code
The unsupported-syntax entry `CAST` (code 88) SHALL be removed and its code retired, not reused. The parser corpus SHALL pin the accepted cast shapes in place of the rejection.

#### Scenario: Retired code
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `CAST`, and no entry uses code 88

#### Scenario: Corpus pins accepted casts
- **WHEN** the parser corpus runs
- **THEN** its `CAST ... AS` and comma-form entries parse, and no entry expects a cast rejection

### Requirement: Unsupported syntax category diagnostics
`UnsupportedSyntaxException` SHALL report the first unsupported construct in source order, with the diagnostic ID of its category: statements (every non-`QUERY` statement type, `EXPLAIN`, `PROFILE`) → `LBJ-parser-unsupported-statements`; clauses → `LBJ-parser-unsupported-clauses`; expression identifiers including `INVALID_UNICODE_ESCAPE` → `LBJ-parser-unsupported-expressions`. Retired identifiers and their stable codes, including `RECURSIVE_RELATIONSHIP` (61), SHALL NOT be reused.

#### Scenario: Category diagnostic
- **WHEN** `BEGIN TRANSACTION` is parsed
- **THEN** it fails with identifier `TRANSACTION`, diagnostic `LBJ-parser-unsupported-statements`, and the statement's span

### Requirement: Shortest-path relationship transformation
Every shortest-path kind native parses SHALL transform as a recursive relationship: `* SHORTEST`, `* ALL SHORTEST`, `* WSHORTEST(key)` and `* ALL WSHORTEST(key)`, with native's bound defaults and recursive comprehension. A weighted kind SHALL carry the property key inside the parentheses as its weight property, as native `weightPropertyName`.

#### Scenario: Every shortest kind transforms
- **WHEN** `MATCH (a)-[e* SHORTEST 1..3]->(b)`, `ALL SHORTEST`, `WSHORTEST(w)` and `ALL WSHORTEST(w)` forms are parsed
- **THEN** each yields a relationship pattern of its native kind with bounds `1` and `3`, and the weighted ones carry the weight property `w`

#### Scenario: Native parse outcomes
- **WHEN** the parser compatibility corpus is checked against native `v0.22.1`
- **THEN** a `SHORTEST` and an `ALL WSHORTEST` query both parse, as native's oracle records

### Requirement: UNWIND transformation
`UNWIND expression AS alias` SHALL transform into an unwind reading clause holding the expression and the alias, in source order among the query part's reading clauses, as native `transformUnwind` does. The unsupported-syntax identifier `UNWIND` (43) is retired and SHALL NOT be reused.

#### Scenario: Unwind clause
- **WHEN** `UNWIND [1, 2] AS x RETURN x` is parsed
- **THEN** the query's reading clause is an unwind of the list `[1, 2]` with alias `x` and the span of `UNWIND [1, 2] AS x`, and the parser compatibility corpus records the native parse

### Requirement: UNION transformation
A regular query SHALL transform every single query joined by `UNION` or `UNION ALL`, in order, with each join's `ALL` flag, as native `transformQuery` does. The unsupported-syntax identifier `UNION` (40) is retired and SHALL NOT be reused.

#### Scenario: Union arms
- **WHEN** `MATCH (a:Person) RETURN a.ID UNION ALL MATCH (b:Person) RETURN b.ID` is parsed
- **THEN** the regular query holds both single queries and one `ALL` flag, and the parser compatibility corpus records the native parse of a `UNION` and a `UNION ALL` query

### Requirement: In-query CALL transforms
An in-query `CALL` reading clause SHALL transform into a call clause holding the function invocation, the optional `WHERE` predicate, and the `YIELD` items in order, each a column name with an optional alias, with the clause's source span. The unsupported-syntax code 44 (`IN_QUERY_CALL`) SHALL be retired. A standalone `CALL` statement SHALL keep failing as unsupported syntax.

#### Scenario: CALL with WHERE and YIELD
- **WHEN** `CALL table_info('Person') WHERE name <> 'ID' YIELD name AS n, type RETURN n` is parsed
- **THEN** the reading clause is a call of `table_info` with one argument, the predicate `name <> 'ID'`, and the yield items `name AS n` and `type`

#### Scenario: Bare CALL
- **WHEN** `CALL show_tables() RETURN name` is parsed
- **THEN** the call clause has no predicate and no yield items

### Requirement: Regular-expression match operator
The parser SHALL transform `a =~ b` as the pinned native transformer does: a function call named `REGEXP_FULL_MATCH` whose children are `a` and `b`, with the raw name and source span built as for `STARTS WITH`. The unsupported-syntax code 83 (`REGEX_MATCH`) SHALL be retired.

#### Scenario: Match operator
- **WHEN** `MATCH (a:Person) WHERE a.firstName =~ 'A.*' RETURN a.ID` is parsed
- **THEN** the `WHERE` expression is a `REGEXP_FULL_MATCH` call over `a.firstName` and `'A.*'`, and parsing reports no unsupported syntax
