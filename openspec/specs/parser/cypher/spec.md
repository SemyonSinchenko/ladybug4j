# cypher Specification

## Purpose

Defines the Cypher parser derived from the Ladybug `v0.22.1` grammar: an attributed, reproducibly generated grammar, an immutable AST shaped like the native parser's with source positions and native raw names, and source-located diagnostics for syntax errors and parsed-but-unsupported features.

## Requirements

### Requirement: Pinned grammar
The parser SHALL be generated only from the committed grammar derived from Ladybug `v0.22.1` `scripts/antlr4/Cypher.g4`, with recorded upstream URL, tag, commit, blob and checksums, the MIT and Apache-2.0 notices, and a log of every Java-target change. Those changes SHALL touch only target-language declarations and actions, so accepted inputs MUST equal the pinned parser's. Generated sources MUST be reproducible and never hand-edited or committed; the build MUST NOT read `ladybug/`.

#### Scenario: Provenance matches committed grammar
- **WHEN** the repository verification gates run
- **THEN** the committed grammar checksum equals the provenance manifest and every listed modification has a recorded reason

#### Scenario: Unlogged grammar edit is rejected
- **WHEN** the committed grammar bytes change without a matching manifest checksum and modification entry
- **THEN** provenance verification fails before any parser test runs

#### Scenario: Notices are shipped
- **WHEN** the distribution is assembled
- **THEN** it contains the Ladybug MIT notice, the openCypher Apache-2.0 notice and the grammar provenance manifest

#### Scenario: Acceptance agrees with the native oracle
- **WHEN** every statement of the committed syntax corpus is parsed
- **THEN** each one is accepted or rejected exactly as recorded from the released `v0.22.1` native library given the exact, unpreprocessed input

#### Scenario: Regeneration is reproducible
- **WHEN** the parser sources are generated twice from the same grammar and toolchain
- **THEN** the generated sources are byte-identical

### Requirement: Statement splitting and lexical handling
The parser SHALL trim leading C-locale whitespace (space, `\t`, `\n`, `\v`, `\f`, `\r`), then accept one or more statements separated or terminated by `;`, with whitespace, line and block comments, returning statements in source order. Empty or whitespace-only input MUST fail with a parser diagnostic. Parser exception line and offset are measured after the trim; spans use the original input, exclude surrounding whitespace and comments, and break lines on `\n` only.

#### Scenario: Multiple statements
- **WHEN** input contains two read queries separated by `;` and ending with `;`
- **THEN** two statements are returned in source order, each with its own source span

#### Scenario: Comments and whitespace
- **WHEN** a query contains leading newlines, indentation, and line or block comments between clauses
- **THEN** it produces the same AST as the comment-free form, apart from source positions

#### Scenario: Empty input
- **WHEN** the input is empty or contains only whitespace and comments
- **THEN** parsing fails with a parser diagnostic and returns no statement

#### Scenario: Leading blank lines
- **WHEN** a syntax error follows two leading blank lines
- **THEN** the reported line excludes them while the span locates the token in the original input

### Requirement: Identifiers and literals follow native rules
Keywords SHALL be case-insensitive; backtick-escaped identifiers yield their unescaped name (doubled backtick = one) and an empty one MUST be rejected. Strings MUST be unescaped by the native rules, `\x` kept verbatim; a surrogate, beyond-U+10FFFF or short `\U` escape fails as `INVALID_UNICODE_ESCAPE`. Integer literals are INT64, then INT128, then UINT128; decimals DOUBLE. An integer beyond UINT128 or an unsigned decimal with a leading `0` before a digit fails with `ConversionException`.

#### Scenario: Escaped identifiers
- **WHEN** a query uses `` `first name` `` as a property key, and another uses ``` `` ``` as a variable
- **THEN** the property name is `first name`, and the second fails with a `ParserException` located at the empty token

#### Scenario: String escapes
- **WHEN** string literals use `\"`, `\'`, `\\`, `\n`, `\t` and `\uHHHH` escapes in single or double quotes, and `RETURN '😀'` is parsed
- **THEN** the literal values equal the native unescaped strings, and the surrogate escape fails as `INVALID_UNICODE_ESCAPE` with the span of the string literal

#### Scenario: Integer literals and conversion failures
- **WHEN** `p.ID = 1649268446863`, `RETURN 340282366920938463463374607431768211456`, `RETURN 01.5` and `RETURN -01.5` are parsed
- **THEN** the first literal is INT64 with the exact digits as raw name, the next two fail with `ConversionException` located at the literal, and the last is accepted

### Requirement: Native-shaped statement AST
A parsed statement SHALL be an immutable tree of native parser concepts: statement type (native `StatementType` names), regular query with union parts, single queries of query parts, reading clauses, match clause with optional flag and WHERE, pattern elements and chains, node and relationship patterns, and projection bodies. Projection aliases SHALL live on the projection item, not the expression. The AST SHALL be safe to share between threads.

#### Scenario: Single match-return query
- **WHEN** a query of one `MATCH` with one pattern element, a `WHERE` and a one-item `RETURN` is parsed
- **THEN** the result is one `QUERY` statement with one single query, one non-optional match clause, one pattern element, a WHERE expression and a return projection of one item

#### Scenario: AST is immutable
- **WHEN** a caller obtains child lists from any AST node
- **THEN** the lists cannot be modified and the node is safe to share between threads

### Requirement: Graph pattern transformation
The parser SHALL transform comma-separated pattern elements, chained node and relationship patterns, optional and anonymous variables, node labels, relationship types, `->`/`<-`/undirected directions, inline property maps, and named paths `p = <element>` (carrying `p` and its span) into pattern nodes in source order. A variable repeated across elements MUST keep the same name, never merged or renamed; an absent variable stays absent.

#### Scenario: Connected multi-element pattern
- **WHEN** `MATCH (a)<-[:r]-(b)-[:s]->(c)-[:t]->(d), (c)-[:u]->(e) RETURN a` is parsed
- **THEN** the match clause holds two pattern elements: a chain of four nodes with directions `<-`, `->`, `->`, and a second element starting from the shared variable `c`

#### Scenario: Anonymous variables and inline property map
- **WHEN** `(:Tag)-[:hasType]->(:Tagclass {name: "Athlete"})` is parsed
- **THEN** both nodes and the relationship have absent variable names (never generated ones), the relationship records its type and direction, and the `Tagclass` node carries the property entry `name` with the string literal `Athlete`

#### Scenario: Named variable-length path
- **WHEN** `MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN length(p)` is parsed
- **THEN** the match clause holds one pattern element named `p`, with a recursive relationship pattern between `a` and `b`

### Requirement: Variable-length relationship transformation
A relationship pattern with `*` SHALL become a recursive relationship pattern recording its kind, lower and upper bound texts and optional recursive comprehension. No keyword means walk; `TRAIL` and `ACYCLIC` set those kinds; `SHORTEST`, `ALL SHORTEST`, `WSHORTEST(key)` and `ALL WSHORTEST(key)` set the shortest kinds, weighted ones carrying `key` as weight property. Omitted bounds are lower `1` and upper empty; `*k` sets both to `k`.

#### Scenario: Range forms
- **WHEN** `-[:R*]->`, `-[:R*2]->`, `-[:R*..3]->`, `-[:R*2..]->` and `-[:R*1..3]->` are parsed
- **THEN** their bound texts are (`1`, empty), (`2`, `2`), (`1`, `3`), (`2`, empty) and (`1`, `3`), and each kind is walk

#### Scenario: Path semantics keywords
- **WHEN** `-[e:R* TRAIL 1..2]->` and `-[e:R* ACYCLIC 1..2]->` are parsed
- **THEN** the first pattern has kind trail and the second kind acyclic, each with variable `e` and type `R`

#### Scenario: Recursive comprehension
- **WHEN** `-[:R*1..3 (r, n | WHERE r.w > 1 AND n.x = 2)]->` is parsed
- **THEN** the pattern records relationship variable `r`, node variable `n`, the `WHERE` expression and no projection lists

#### Scenario: Every shortest kind transforms
- **WHEN** `MATCH (a)-[e* SHORTEST 1..3]->(b)`, `ALL SHORTEST`, `WSHORTEST(w)` and `ALL WSHORTEST(w)` forms are parsed
- **THEN** each yields a relationship pattern of its kind with bounds `1` and `3`, the weighted ones carrying the weight property `w`, as the parser corpus records

### Requirement: Expression transformation
The parser SHALL transform property access, variables, literals, function calls, `AND`, `OR`, `NOT`, comparisons, `CONTAINS`, `STARTS WITH`, `ENDS WITH`, `=~` (as `REGEXP_FULL_MATCH`), `IS NULL`/`IS NOT NULL`, `COUNT(*)` and `COUNT(DISTINCT …)` into parsed expressions with the native expression type and function name, preserving argument order and the distinct flag. A number literal followed by a property lookup SHALL keep the lookup, which a minus sign negates.

#### Scenario: CONTAINS is a function call
- **WHEN** `post.content CONTAINS "Zulu"` is parsed
- **THEN** it becomes function `CONTAINS` with children property `post.content` and string literal `Zulu`

#### Scenario: Count star and count distinct
- **WHEN** `COUNT(*)` and `COUNT(DISTINCT p.ID)` are parsed
- **THEN** the first is the count-star function with no children and the second is function `COUNT` with the distinct flag set and one property child

#### Scenario: Null test, inequality and comparison over an aggregate
- **WHEN** `c.content IS NOT NULL`, `o.type <> "university"` and `COUNT(DISTINCT c.ID) > 0` are parsed
- **THEN** they become `IS_NOT_NULL` over the property, `NOT_EQUALS` over the property and literal, and `GREATER_THAN` over the distinct `COUNT` and INT64 `0`

#### Scenario: Match operator
- **WHEN** `MATCH (a:Person) WHERE a.firstName =~ 'A.*' RETURN a.ID` is parsed
- **THEN** the `WHERE` expression is a `REGEXP_FULL_MATCH` call over `a.firstName` and `'A.*'`, with raw name and span built as for `STARTS WITH`

#### Scenario: Literal property lookup
- **WHEN** `RETURN 5.x` is parsed and bound
- **THEN** the projection is the property lookup `x` on the literal `5`, and binding fails with a binder error naming `5`, its type `INT64` and the expected node, relationship, struct or any type

### Requirement: List, lambda and quantifier transformation
List literals, extraction, slices, `IN` and lambdas SHALL transform as the pinned transformer does, keeping child order, raw names and spans: `IN` lowers to `LIST_CONTAINS(list, element)`, extraction to `LIST_EXTRACT`, slices to `LIST_SLICE` with defaults 1 and -1, and a missing list entry to a null argument. Postfix extraction and slicing SHALL bind tighter than `IN`, as in openCypher: the operators that follow an `IN` apply to its list (`x IN l[2..2]` is `LIST_CONTAINS(LIST_SLICE(l, 2, 2), x)`), while native `v0.22.1` applies them to the result of `IN`. `ALL`/`ANY`/`NONE`/`SINGLE (x IN list WHERE p)` SHALL become a call of that name over the list and a lambda `x -> p`. Comprehensions and a quantifier without `WHERE` SHALL fail.

#### Scenario: List literal holes
- **WHEN** `RETURN [1,,3]` or `RETURN []` is parsed
- **THEN** its LIST_CREATION arguments are respectively 1, null, 3 and no arguments, with native raw names and original spans

#### Scenario: Operator lowering
- **WHEN** `RETURN 2 IN [1,2], [1,2][-1], [1,2][:]` is parsed
- **THEN** the expressions lower to LIST_CONTAINS(list, element), LIST_EXTRACT(list, index) and LIST_SLICE(list, 1, -1)

#### Scenario: Indexing and slicing bind tighter than IN
- **WHEN** `RETURN 2 IN [1,2][1..2]` and `RETURN 2 IN [[1],[2]][2] IN [true]` are parsed
- **THEN** the first is `LIST_CONTAINS(LIST_SLICE(LIST_CREATION(1,2), 1, 2), 2)` with raw name and span `2 IN [1,2][1..2]`, and in the second the inner `IN` takes `LIST_EXTRACT` of the nested list and is the element of the outer one

#### Scenario: Lambda syntax
- **WHEN** `RETURN list_transform([1,2], x -> x), list_filter([1,2], x -> x > 1)` is parsed
- **THEN** each lambda records its parameter names and expression body with source spans, without treating its text as executable code

#### Scenario: Quantifier shapes
- **WHEN** `RETURN all(x IN [1,2] WHERE x > 0), any(x IN [1] WHERE x = 1), none(x IN [] WHERE x = 1), single(x IN [1,2] WHERE x = 2)` and `WHERE all(r IN rels(p) WHERE r.w > 1)` are parsed
- **THEN** the projections are calls `ALL`, `ANY`, `NONE` and `SINGLE`, each with the list as first child and a lambda over `x` as second, with the native raw names, and the WHERE is an `ALL` call over `rels(p)` with a lambda over `r`

#### Scenario: Rejected list syntax
- **WHEN** `RETURN [x IN [1,2] | x]` or `RETURN all(x IN [1,2])` is parsed
- **THEN** each fails with a `ParserException`

### Requirement: Struct literal and named argument transformation
A struct literal `{name: expr, ...}` SHALL become `STRUCT_PACK`, each field named by its symbolic name or unescaped string key, in source order. A named argument `name := expr` SHALL be an ordinary child of its function carrying `name` as its optional-argument name and alias. `map(...)` is an ordinary call; the grammar has no map literal.

#### Scenario: Struct literal fields
- **WHEN** ``RETURN {a: 1, "b c": 'x', `d e`: [1]}`` is parsed
- **THEN** the projection is `STRUCT_PACK` with children `1`, `'x'`, `[1]` named `a`, `b c` and `d e`, with native raw name and span

#### Scenario: Named arguments and map calls
- **WHEN** `RETURN union_value(age := 36), struct_pack(a := 1, b := 2), size(x := [1])` and `RETURN map(['a'], [1])` are parsed
- **THEN** each named argument is a child in source order that carries its name, and `map` is an ordinary call of the function `MAP`

### Requirement: Operators, precedence and arithmetic
Expression trees SHALL follow the pinned grammar: `OR` < `XOR` < `AND` < `NOT` < comparison < `|` < `&` < `<<` and `>>` < `+` and `-` < `*`, `/` and `%` < `^` < string/list/null operators < unary < property/atom. Chained `AND`, `OR`, `XOR`, the bitwise operators and binary `+`, `-`, `*`, `/`, `%`, `^` MUST build left-deep trees with raw name `<left> <op> <right>`: arithmetic named by the operator symbol, and `|`, `&`, `<<`, `>>` as calls of the functions `BITWISE_OR`, `BITWISE_AND`, `BITSHIFT_LEFT` and `BITSHIFT_RIGHT`. A non-binary comparison chain MUST fail. A unary minus on a non-literal wraps one `NEGATE` per sign; signs on a number literal fold into it.

#### Scenario: AND binds tighter than OR
- **WHEN** `a.x = 1 OR a.y = 2 AND a.z = 3` is parsed
- **THEN** the root is `OR` whose right child is the `AND` of the two last comparisons

#### Scenario: Left-deep chains
- **WHEN** a WHERE clause joins three comparisons with `AND`, and `a.x + 1 - a.y` is parsed
- **THEN** the root `AND` has the `AND` of the first two comparisons as left child, and the root `-` has `+` over `a.x` and `1` as left child and `a.y` as right child

#### Scenario: Multiplication binds tighter
- **WHEN** `a.x + a.y * 2 % 3` and `a.x ^ 2` are parsed
- **THEN** the first root is `+` whose right child is `%` over `*` of `a.y` and `2`, and `3`, and the second is function `^` over `a.x` and `2`

#### Scenario: Negation
- **WHEN** `- - a.x`, `-5` and an unaliased `-a.x` are parsed
- **THEN** the first becomes `NEGATE(NEGATE(a.x))`, the second the INT64 literal `-5` with raw name `-5`, and the raw names equal the native transformer's

#### Scenario: Non-binary comparison
- **WHEN** `a.x = b.y = c.z` is parsed
- **THEN** parsing fails with a `ParserException` located at the chained comparison

#### Scenario: Bitwise operators
- **WHEN** `a.x & 3 | 4`, `a.x << 1 >> 2`, `1 + 2 << 3` and `RETURN [x IN [1,2] | x]` are parsed
- **THEN** the first is `BITWISE_OR` over `BITWISE_AND(a.x, 3)` and `4`, the second `BITSHIFT_RIGHT` over `BITSHIFT_LEFT(a.x, 1)` and `2`, the third `BITSHIFT_LEFT` over `1 + 2` and `3`, and the last a one-element list holding `BITWISE_OR` over `x IN [1,2]` and `x`, each with native's raw names

### Requirement: CASE and CAST transformation
`CASE` SHALL become a parsed case expression holding the optional case operand, the WHEN/THEN alternatives in source order and the optional ELSE, with the raw name derived from the expression's text. `CAST(x AS <type>)` and `CAST(x, y)` SHALL become function `CAST`, whose second child is, for the `AS` form, a `STRING` literal of the native type-name text and, for the comma form, the parsed argument; the raw name is the whole invocation text.

#### Scenario: Searched and simple case
- **WHEN** `CASE WHEN a.x > 1 THEN 'big' ELSE 'small' END` and `CASE a.x WHEN 1 THEN 'one' WHEN 2 THEN 'two' END` are parsed
- **THEN** the first has no case operand, one alternative and an ELSE, and the second has operand `a.x`, two alternatives in source order and no ELSE

#### Scenario: Case raw name keeps whitespace
- **WHEN** an unaliased `CASE  WHEN a.x > 1 THEN 1 END` is parsed
- **THEN** its raw name equals the native raw name for that text

#### Scenario: Cast forms
- **WHEN** `RETURN CAST(1 AS INT8)`, `RETURN CAST(1, 'UINT16')` and `RETURN CAST([1] AS INT8[])` are parsed
- **THEN** each is function `CAST` with first child `1` (or `[1]`) and second child the `STRING` literal `INT8`, `UINT16` or the native rendering of the list type, with the native raw name, and binding decides whether the cast is supported

### Requirement: Parameter expressions
A `$name` or `$<decimal integer>` atom SHALL parse to a parameter expression of native expression type `PARAMETER` (100), named by the raw text after `$` (a backquoted name keeps its backquotes), with the whole atom as raw name and span. A parameter as a whole property map is a syntax error.

#### Scenario: Named and numbered parameters
- **WHEN** `MATCH (a:Person) WHERE a.ID = $id RETURN a.ID`, `RETURN $1 + 1` and ``RETURN $`my p` `` are parsed
- **THEN** the comparison's right operand is a parameter named `id` with raw name `$id` and its span, the left operand of `+` is a parameter named `1`, and the last is named `` `my p` ``

#### Scenario: Parameters in property maps
- **WHEN** `MATCH (p:Person {ID: $id}) RETURN p.ID` and `MATCH (n $param) RETURN n` are parsed
- **THEN** the first map holds a parameter expression for `ID`, and the second fails with a `ParserException`

### Requirement: Native raw names and aliases
Every parsed expression SHALL carry the raw name the native `v0.22.1` transformer rules derive, never reconstructed from normalized text, and every projection item its explicit alias when present. Raw names join `AND`/`OR`/`XOR` children with ` AND `/` OR `/` XOR `, prefix `NOT `, and append a space plus the operator text for string and null operators.

#### Scenario: Unaliased projection raw names
- **WHEN** `RETURN p.firstName, p.lastName` is parsed
- **THEN** the projection items have raw names `p.firstName` and `p.lastName` and no aliases

#### Scenario: Aliased aggregate comparison
- **WHEN** `RETURN COUNT(p.ID) > 0 AS liked` is parsed
- **THEN** the single projection item has alias `liked` and the raw name the native rules produce for `COUNT(p.ID) > 0`

#### Scenario: CONTAINS raw name
- **WHEN** `post.content CONTAINS "Zulu"` is parsed
- **THEN** its raw name is `post.content  CONTAINS "Zulu"` with two spaces

### Requirement: Projections and query parts
`RETURN`/`WITH` bodies SHALL keep `DISTINCT`, aliases, `ORDER BY` keys with `ASC`/`DESC`, and `SKIP`/`LIMIT` as parsed expressions, in order. A `*` in `RETURN`/`WITH`, alone or before items, SHALL be a star item with its span; a property star `a.*` SHALL become a property expression of `a` named `*` (native `InternalKeyword::STAR`), raw name `a.*`, which only the binder's projection list expands. Each `iC_QueryPart` SHALL become a query part in source order with its reading clauses, `WITH` body and optional `WITH … WHERE`; the final part keeps its clauses and `RETURN`. An unaliased `WITH` item is valid syntax.

#### Scenario: Order by descending with limit
- **WHEN** `RETURN o.name, COUNT(DISTINCT p.ID) AS num_e ORDER BY num_e DESC LIMIT 1` is parsed
- **THEN** the projection body has two items, one order key `num_e` marked descending, and limit expression INT64 `1`

#### Scenario: Star projection
- **WHEN** `MATCH (a:Person) RETURN *` or `MATCH (a:Person) WITH *, a.ID AS id RETURN *` is parsed
- **THEN** parsing succeeds, and each star is a star item with the span of its `*`, followed in the WITH by the aliased item `id`

#### Scenario: Property star transforms
- **WHEN** `MATCH (a:Person) RETURN a.*` is parsed
- **THEN** parsing succeeds with one projection item, a property expression of `a` named `*` with raw name `a.*` and the span `a.*`

#### Scenario: Two parts
- **WHEN** `MATCH (a:Person) WITH a, a.ID AS id WHERE id > 1 MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is parsed
- **THEN** the single query has one query part with one match clause, a projection body of items `a` and `a.ID AS id` and the WHERE `id > 1`, followed by one match clause and a return projection of `b.ID`

#### Scenario: Projection modifiers in WITH
- **WHEN** `MATCH (a:Person) WITH DISTINCT a.ID AS id ORDER BY id DESC SKIP 1 LIMIT 2 RETURN id` is parsed
- **THEN** the query part's projection body is distinct with one item, one descending order key `id`, skip INT64 `1` and limit INT64 `2`

#### Scenario: Several WITH parts and unaliased items
- **WHEN** a query with three `WITH` clauses, `MATCH (a:Person) WITH a.ID RETURN 1`, and `MATCH (a:Person) WITH a` are parsed
- **THEN** the first has three query parts in source order, the second parses with an unaliased item, and the third fails with a `ParserException`

### Requirement: Reading clauses and UNION
`OPTIONAL MATCH` SHALL become a match clause of type `OPTIONAL_MATCH` (native code 1) with its patterns, own WHERE and span, in any part and position. `UNWIND expr AS alias` SHALL become an unwind clause. An in-query `CALL` SHALL become a call clause with the invocation, optional `WHERE` and ordered `YIELD` items. Reading clauses are never merged, reordered or dropped. A regular query SHALL hold every single query joined by `UNION` or `UNION ALL`, in order, with each join's `ALL` flag.

#### Scenario: Optional match clauses
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID, b.ID`, `OPTIONAL MATCH (a:Person) RETURN a.ID`, and a query with an `OPTIONAL MATCH` in a `WITH` part and in the final part are parsed
- **THEN** each keeps its reading clauses in source order, `MATCH` without WHERE and `OPTIONAL_MATCH` with its own WHERE, the second as one `OPTIONAL_MATCH` clause

#### Scenario: Unwind clause
- **WHEN** `UNWIND [1, 2] AS x RETURN x` is parsed
- **THEN** the reading clause is an unwind of `[1, 2]` with alias `x` and the span of `UNWIND [1, 2] AS x`

#### Scenario: CALL with WHERE and YIELD
- **WHEN** `CALL table_info('Person') WHERE name <> 'ID' YIELD name AS n, type RETURN n` and `CALL show_tables() RETURN name` are parsed
- **THEN** the first is a call of `table_info` with one argument, the predicate `name <> 'ID'` and the yield items `name AS n` and `type`, and the second has no predicate and no yield items

#### Scenario: Union arms
- **WHEN** `MATCH (a:Person) RETURN a.ID UNION ALL MATCH (b:Person) RETURN b.ID` is parsed
- **THEN** the regular query holds both single queries and one `ALL` flag, as the parser corpus records for `UNION` and `UNION ALL`

### Requirement: Subquery expressions
`EXISTS { MATCH … }` and `COUNT { MATCH … }` SHALL become a subquery expression with its type (`COUNT` code 1, `EXISTS` code 2), pattern elements, optional WHERE, span and raw name (its source text), allowed wherever an atom is. A pattern expression (a node followed by at least one relationship chain in expression position) SHALL become an `EXISTS` subquery with that element and no WHERE. The grammar requires `MATCH` inside braces.

#### Scenario: Exists and count subqueries
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n` is parsed
- **THEN** the WHERE is a subquery expression of type `EXISTS` with one pattern element and the WHERE `b.ID > 3`, and the projection item `n` is a subquery of type `COUNT` whose raw name is its source text

#### Scenario: Several pattern parts and nesting
- **WHEN** a subquery lists two comma-separated pattern parts, and a subquery's WHERE contains another `EXISTS`
- **THEN** the first holds both pattern elements in source order, and the inner subquery is an expression inside the outer WHERE

#### Scenario: Pattern expressions
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN a.ID` and `MATCH (a:Person) WHERE (a)-[:knows]->() RETURN a.ID` are parsed
- **THEN** the first WHERE is `NOT` over an `EXISTS` subquery holding `(b)-[:knows]->(a)` and no WHERE, and the second an `EXISTS` subquery

#### Scenario: Short form and join hints
- **WHEN** `MATCH (a:Person) WHERE EXISTS { (a)-[:knows]->(b) } RETURN a.ID` is parsed, and a subquery carries a join hint
- **THEN** the first fails with a `ParserException`, and the second with the join-hint feature identifier and the hint's span

### Requirement: Source spans and typed values
Every statement, clause, pattern, projection item and expression node SHALL carry a source span of start and end code-point offsets plus one-based line and zero-based column, measured on the original input, and diagnostics SHALL use the same form. The original text SHALL be kept only to render diagnostics and spans: AST values MUST be typed literals, names and spans, never text meant for interpolation into generated Java source.

#### Scenario: Expression span
- **WHEN** a WHERE expression in a multi-line query is parsed
- **THEN** its span covers exactly the expression's characters and its line and column point at its first token

#### Scenario: Non-ASCII text before an error
- **WHEN** a string literal containing multi-byte UTF-8 characters precedes a syntax error on the same line
- **THEN** the reported column counts code points, matching the native oracle

#### Scenario: Literal values are typed
- **WHEN** a string, integer, double, boolean or null literal is parsed
- **THEN** its AST value is a typed literal value and its source text is available only through the span and raw name

### Requirement: Syntax diagnostics
A syntax error SHALL fail the whole input, returning no statement, with a deterministic `ParserException` (client code `LBJ-client-parser`) carrying the one-based line and zero-based column of the offending token and its span; positions need not equal the native parser's. The message SHALL name the offending input or operator; its wording is Ladybug4j's own.

#### Scenario: Missing RETURN
- **WHEN** `MATCH (a:Person)` is parsed
- **THEN** parsing fails with a `ParserException` whose message names the input `MATCH (a:Person)`, located where the input ends without a `RETURN`

#### Scenario: Invalid not-equal operator
- **WHEN** `MATCH (a) WHERE a.x != 1 RETURN a` is parsed
- **THEN** parsing fails with a `ParserException` located at the `!=` operator

#### Scenario: Error in a later statement
- **WHEN** a valid statement is followed by `;` and a malformed statement
- **THEN** parsing fails for the whole input and no statement is returned

#### Scenario: Positions point at the offending token
- **WHEN** each committed syntax-error corpus entry is parsed
- **THEN** it fails, and its reported line and column lie on the token the entry marks as offending

### Requirement: Unsupported syntax fails with source location
Accepted input whose construct is not transformed SHALL fail with `UnsupportedSyntaxException` for the first construct, naming its feature identifier, span and category: `LBJ-parser-unsupported-statements` (non-`QUERY` statements, `EXPLAIN`, `PROFILE`, before transformer checks), `LBJ-parser-unsupported-clauses`, or `LBJ-parser-unsupported-expressions` (including `INVALID_UNICODE_ESCAPE`). Writes, DDL and transactions MUST NOT be reinterpreted. Codes are stable; retired codes are never reused.

#### Scenario: Write clause is not ignored
- **WHEN** `MATCH (a:Person) SET a.x = 1 RETURN a` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for updating clauses and the span of `SET a.x = 1`

#### Scenario: Unsupported statement kind
- **WHEN** `CREATE NODE TABLE T(id INT64, PRIMARY KEY(id))`, `BEGIN TRANSACTION`, `COPY T FROM 'x.csv'`, and `CREATE NODE TABLE` without a primary key are parsed
- **THEN** each fails with the feature identifier for its statement type (`TRANSACTION` with `LBJ-parser-unsupported-statements` for the second, `CREATE_TABLE` for the last) and the statement's span

#### Scenario: User and role statements
- **WHEN** `CREATE USER` or `CREATE ROLE` is parsed
- **THEN** it fails with a `ParserException` and returns no statement

#### Scenario: Unsupported expressions, structures and hints
- **WHEN** a read query uses a factorial (`RETURN 5!`), `LOAD FROM` (also inside a `WITH` part), or a `MATCH` or `OPTIONAL MATCH` join hint
- **THEN** parsing fails with the feature identifier for that construct (`UNARY_OPERATOR` for the factorial, one join-hint identifier for both clauses) and its span

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog or storage work starts

#### Scenario: Retired codes
- **WHEN** the unsupported-syntax entries are listed and the parser corpus runs
- **THEN** no entry carries a retired name or code (`UNION` 40, `OPTIONAL_MATCH` 42, `UNWIND` 43, `IN_QUERY_CALL` 44, `RECURSIVE_RELATIONSHIP` 61, `ARITHMETIC_OPERATOR` 80, `BITWISE_OPERATOR` 82, `REGEX_MATCH` 83, `CASE_EXPRESSION` 87, `CAST` 88, `SUBQUERY` 90, `PATTERN_EXPRESSION` 91, `STAR_PROPERTY_LOOKUP` 95), `UNARY_OPERATOR` (81) remains for factorial only, and corpus entries for those constructs parse to the committed AST

#### Scenario: First construct in source order
- **WHEN** `MATCH (a:Person) WHERE a.x & 1 = 0 RETURN a.*, a.ID!` is parsed
- **THEN** the bitwise operator and the property star transform, and parsing fails with `UNARY_OPERATOR` and the span `a.ID!`, the first unsupported construct in source order

### Requirement: Parser module boundary
The parser SHALL depend only on `common` and the ANTLR runtime, and MUST NOT reference catalog, storage, binder, processor or codegen types. Generated ANTLR types MUST NOT appear in any public parser API signature or support entry.

#### Scenario: Dependency direction
- **WHEN** the architecture dependency tests run
- **THEN** no parser class references a module other than `common` and the ANTLR runtime

#### Scenario: Generated classes are not public contracts
- **WHEN** the public parser API and support inventory are inspected
- **THEN** no generated ANTLR type appears in any public signature or support entry
