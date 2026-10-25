# Cypher parser

The `:parser` module is a Java port of the Ladybug `v0.21.1` parser front end:
the attributed grammar (`parser/src/antlr4/Cypher.g4`, provenance in
`parser/provenance/`), the native diagnostics, and a native-shaped AST for the
read-only subset that the 30 benchmark queries use. Any other syntax the
grammar accepts fails with a source-located unsupported-syntax diagnostic.
Nothing is dropped and nothing is reinterpreted.

Every example below is checked by `ParserDocExamplesTest`. The HTML comment
after each block states the expected outcome.

## Public API

```java
List<Statement> statements = Parser.parseQuery(query);
```

`Parser.parseQuery(String)` mirrors native `Parser::parseQuery`:

1. Trim leading C-locale whitespace (space, `\t`, `\n`, `\v`, `\f`, `\r`).
2. Reject an empty result.
3. Lex and parse the whole input.
4. Transform every statement.

A statement is returned only after the entire input has been transformed, so a
failure anywhere returns nothing, and no binder, catalog, or storage work can
start. The returned list and every AST node are immutable and safe to share
between threads. The method keeps no state between calls.

| Failure | Type | When |
|---|---|---|
| Syntax error or empty input | `ParserException` | the native parser would raise `Parser exception: …` |
| Integer beyond UINT128, or decimal with a leading `0` and digit (`01.5`) | `ConversionException` | the native transformer's cast would fail |
| Valid but outside the subset | `UnsupportedSyntaxException` | the transformer meets an unsupported construct |
| `\u`/`\U` escape that is not a Unicode scalar value | `UnsupportedSyntaxException` (`INVALID_UNICODE_ESCAPE`) | native emits CESU-8 bytes for a surrogate and hits an internal `UNREACHABLE_CODE` assertion for a short, non-hex, or beyond-U+10FFFF `\U` |

Statements are split on `;`, and a trailing `;` is optional:

```cypher
MATCH (a:Person) RETURN a.firstName; MATCH (b:Person) RETURN b.lastName;
```
<!-- expect: parsed 2 -->

## AST shape

The packages mirror native `src/include/parser`:

- `parser`: `Parser`, `Statement`, `StatementType` (native codes),
  diagnostics, `SourceSpan`, `UnsupportedSyntax`.
- `parser.query`: `RegularQuery` → `SingleQuery` → `MatchClause`
  (`PatternElement` → `NodePattern` / `PatternElementChain` → `RelPattern`) and
  `ReturnClause` → `ProjectionBody` → `ProjectionItem` / `SortItem`.
- `parser.expression`: the sealed `ParsedExpression` with
  `ParsedOperatorExpression`, `ParsedLiteralExpression` (typed `LiteralValue`),
  `ParsedVariableExpression`, `ParsedPropertyExpression`, and
  `ParsedFunctionExpression`.

Native fields that this stage never fills keep their native shape: union
parts, query parts, path names, optional match, and recursive rel types.

The one shape divergence from native is the projection alias. Native stores
the alias on the expression. Here it lives on `ProjectionItem`, so expressions
stay immutable and shareable.

The AST follows native naming rules:

- Anonymous nodes and relationships have an empty variable, never a generated
  name.
- A variable repeated across pattern elements is kept as written.
- Labels and relationship types keep their source order.

```cypher
MATCH (f:Forum)-[:forumHasTag]->(:Tag)-[:hasType]->(:Tagclass {name: "Athlete"})
RETURN COUNT(DISTINCT f.ID) AS num_forums;
```
<!-- expect: parsed 1 -->

### Raw names

Every expression carries the raw name that the native transformer builds:

- Comparisons, function calls, variables, and literals use their source text,
  including whitespace and comments.
- `AND`, `OR`, and `XOR` join their children's raw names with ` AND `, ` OR `,
  and ` XOR `.
- `NOT` prefixes `NOT ` to its child's raw name.
- A property appends the lookup text to its child's raw name.
- `CONTAINS`, `STARTS WITH`, `ENDS WITH`, and the null tests append a space
  plus the operator's own text, which starts with whitespace. For example,
  `post.content CONTAINS "Zulu"` gets the raw name
  `post.content  CONTAINS "Zulu"`, with two spaces.

These string operators become the native functions `CONTAINS`, `STARTS_WITH`,
and `ENDS_WITH`. `COUNT(*)` becomes `COUNT_STAR`. A negated number literal
keeps its unsigned raw name. Native result column names come from the binder
(stage 12), not directly from raw names.

`AND` binds tighter than `OR`, and chains build left-deep trees:

```cypher
MATCH (a:Person) WHERE a.x = 1 OR a.y = 2 AND a.z = 3 RETURN a.ID
```
<!-- expect: parsed 1 -->

### Literals

Literals decode as follows:

- Integers take the first native type that holds them: INT64, then INT128,
  then UINT128.
- Decimals are DOUBLE. As in native, an unsigned decimal that starts with `0`
  followed by a digit (`01.5`) fails the cast, but `-01.5` is accepted.
- String escapes follow the native table:
  - `\\`, `\'`, `\"`, `\b`, `\f`, `\n`, `\r`, and `\t` decode to their
    characters.
  - `\u` (four hex digits) and `\U` (eight) decode to code points. An escape
    that is not a Unicode scalar value fails as `INVALID_UNICODE_ESCAPE`
    with the span of the string literal: a surrogate, beyond U+10FFFF, or a
    `\U` with fewer than eight hex digits.
  - `\x` escapes are kept verbatim.
- Keywords are case-insensitive.
- Backtick identifiers are unescaped, and a doubled backtick stands for one
  backtick.

```cypher
match (p:Person) where p.`first name` = 'Zoë' return p.ID limit 1
```
<!-- expect: parsed 1 -->

```cypher
RETURN 340282366920938463463374607431768211456
```
<!-- expect: conversion-error -->

```cypher
RETURN 01.5
```
<!-- expect: conversion-error -->

```cypher
RETURN '\uD83D\uDE00'
```
<!-- expect: unsupported INVALID_UNICODE_ESCAPE "'\uD83D\uDE00'" -->

## Source spans

`SourceSpan(startOffset, endOffset, line, column)` is measured on the original
input:

- Offsets count Unicode code points, and the end is exclusive.
- `line` is one-based. Lines are separated by `\n` only.
- `column` is zero-based.
- Spans exclude surrounding whitespace and comment tokens.

`ParserException` reports native coordinates in its message and through
`line()` and `offset()`. These are positions on the input after the native
trim, so leading blank lines do not count. `span()` locates the offending
token on the original input.

## Diagnostics

`ParserException.getMessage()` equals the native text byte for byte. It has
three parts:

1. The ANTLR or custom message, followed by ` (line: L, offset: O)`.
2. The offending line in quotes.
3. A caret line: one space, then `O` spaces, then one `^` per code point of
   the offending token.

`fixtures/native-v47/parser/` pins these messages against the released
`v0.21.1` `liblbug` library.

```cypher
MATCH (a) WHERE a.x != 1 RETURN a
```
<!-- expect: parser-error Unknown operation '!=' -->

```cypher
MATCH (a) RETURN a.x = b.y = c.z
```
<!-- expect: parser-error Non-binary comparison (e.g. a=b=c) is not supported -->

`v0.21.1` reports a query without `RETURN` through the generic
no-viable-alternative path. The grammar never invokes the "Query must conclude
with RETURN clause" hook:

```cypher
MATCH (a:Person)
```
<!-- expect: parser-error Invalid input <MATCH (a:Person)>: expected rule oC_SingleQuery -->

## Supported and unsupported syntax

The supported subset covers:

- **Statements and clauses:**
  - `QUERY` statements made of `MATCH` clauses and one `RETURN`.
  - `WHERE`.
- **Patterns:**
  - Comma-separated, connected, and parenthesized pattern elements.
  - Node labels, including qualified names, and relationship types.
  - The three arrow directions.
  - Inline property maps.
- **Expressions:**
  - `OR`, `XOR`, `AND`, and `NOT`.
  - The six comparisons.
  - `IS [NOT] NULL`, `CONTAINS`, `STARTS WITH`, and `ENDS WITH`.
  - Properties, variables, parentheses, and literals.
  - Function calls, including `DISTINCT` and `COUNT(*)`.
- **Projection:**
  - `RETURN [DISTINCT]` with aliases.
  - `ORDER BY` with per-key `ASC`/`DESC`.
  - `SKIP` and `LIMIT`, kept as expressions.

Everything else that the grammar accepts fails with
`UnsupportedSyntaxException`. The exception carries a stable `UnsupportedSyntax`
identifier and the exact span of the first unsupported construct in source
order. Its diagnostic ID is the category's placeholder support entry:

| Category | Diagnostic ID | Identifiers |
|---|---|---|
| Statements | `LBJ-parser-unsupported-statements` | every non-`QUERY` statement type, `EXPLAIN`, `PROFILE` |
| Clauses | `LBJ-parser-unsupported-clauses` | `UNION`, `WITH`, `OPTIONAL_MATCH`, `UNWIND`, `IN_QUERY_CALL`, `LOAD_FROM`, `CREATE_CLAUSE`, `MERGE_CLAUSE`, `SET_CLAUSE`, `DELETE_CLAUSE`, `JOIN_HINT`, `STAR_PROJECTION` |
| Patterns | `LBJ-parser-unsupported-patterns` | `NAMED_PATH`, `RECURSIVE_RELATIONSHIP` |
| Expressions | `LBJ-parser-unsupported-expressions` | `ARITHMETIC_OPERATOR`, `UNARY_OPERATOR`, `BITWISE_OPERATOR`, `REGEX_MATCH`, `LIST_OPERATOR`, `LIST_LITERAL`, `STRUCT_LITERAL`, `CASE_EXPRESSION`, `CAST`, `PARAMETER`, `SUBQUERY`, `PATTERN_EXPRESSION`, `QUANTIFIER`, `LAMBDA`, `NAMED_ARGUMENT`, `STAR_PROPERTY_LOOKUP`, `INVALID_UNICODE_ESCAPE` |

```cypher
MATCH (a:Person) SET a.x = 1 RETURN a
```
<!-- expect: unsupported SET_CLAUSE "SET a.x = 1" -->

```cypher
BEGIN TRANSACTION
```
<!-- expect: unsupported TRANSACTION "BEGIN TRANSACTION" -->

```cypher
MATCH (a:Person) RETURN *
```
<!-- expect: unsupported STAR_PROJECTION "*" -->

### Known differences from native

- **Non-`QUERY` statements:** they are rejected as unsupported before native
  transformer checks run. For example, native raises
  `Parser exception: Can not find primary key.` for a `CREATE NODE TABLE`
  without a primary key. Ladybug4j reports `CREATE_TABLE` instead. Both
  reject the statement.
- **`CREATE USER` and `CREATE ROLE`:** they fail with the native message
  `Failed parse the statement. Do you forget to load the extension?`, which
  native raises when no extension is loaded.
- **Number literal followed by a property lookup:** native folds the number
  literal and ignores the lookup. For example, `RETURN 5.x` returns `5`.
  Ladybug4j mirrors this.
- **Unreached `ParserErrorStrategy` branch:** the native strategy's
  `Unexpected end of input` branch is ported, but no `v0.21.1` input in the
  oracle corpus reaches it. Inputs that end early report
  `mismatched input '<EOF>'` or `Invalid input`.
