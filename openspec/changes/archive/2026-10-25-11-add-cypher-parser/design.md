# Design

## Context

Stages 01-10 deliver the pinned toolchain, F0/W0 inspection, F1 metadata and scans, the memory
model, byte-string kernels, CSR expansion, and the index subsystem. The parser module has only
stage-01/02 material:

- `parser/src/antlr4/Cypher.g4` is the combined `v0.21.1` grammar (`scripts/antlr4/Cypher.g4`,
  generated upstream from `src/antlr4/Cypher.g4` plus `keywords.txt`), with three logged Java-target
  modifications in `parser/provenance/grammar.yaml`: the C++ `@parser::declarations` block became
  six no-op `notify*` members, `$ctx->start` became `$ctx.start`, and the empty-backtick lexer
  check uses `String.equals`. `tools/verify-provenance.py` (`checkProvenance`) recomputes checksums.
- `parser/build.gradle.kts` already runs the Gradle ANTLR plugin (4.13.2) with
  `-package io.github.semyonsinchenko.ladybug4j.parser.antlr -no-listener -visitor`; generated
  sources are build outputs only.
- `CypherStatement` (placeholder marker), `StatementCategory`, and `UnsupportedStatements` are the
  stage-02 contracts; `ProposalPlaceholderAuditTest` and `OwnershipMetadataTest` reference them.
- `:parser` depends only on `:common`; the architecture scanner forbids parser → processor/codegen.
  `:main` depends on `:parser`; `:binder` does not yet (stage 12 adds that edge).
- `catalog.ParsedExpression` is a stage-06 decoded *on-disk* default-expression frame. It stays
  catalog metadata; this stage does not unify it with the parser AST.

Native facts confirmed against `v0.21.1` (`git -C ladybug diff v0.21.1 HEAD -- src/parser
src/include/parser src/antlr4 scripts/antlr4` touches only `standalone_call_rewriter.cpp`, which
this stage does not mirror; implementation must still cite facts via `git -C ladybug show
v0.21.1:<path>`):

- `Parser::parseQuery` left-trims C-locale `isspace` bytes (`StringUtils::ltrim`: space, `\t`,
  `\n`, `\v`, `\f`, `\r`, so leading blank lines vanish too) then leading `\n`/`\r`
  (`ltrimNewlines`, a no-op after `ltrim`), rejects empty input, lexes and fills all tokens,
  parses `iC_Statements`, then `Transformer::transform` converts each `oC_Cypher` in order. `oC_AnyCypherOption`
  (`EXPLAIN`/`PROFILE`) wraps the statement in `ExplainStatement`.
- One `ParserErrorListener` serves lexer and parser and throws on the first error with
  `msg + " (line: L, offset: O)\n\"<error line>\"\n" + underline`, where the underline is one space,
  `O` spaces, and one `^` per offending-token character. `ParserException` prefixes
  `"Parser exception: "`. `ParserErrorStrategy` overrides only `reportNoViableAlternative`
  (`"Unexpected end of input"` / `"Invalid input <text>"`, then `": expected rule <ruleName>"`).
  The grammar's `Unknown : .;` token keeps the lexer from reporting errors itself.
- `LbugCypherParser` gives the six `notify*` hooks their messages (missing `RETURN`, node pattern
  without parentheses, `!=`, empty token, `RETURN` not at end, non-binary comparison) and calls
  `notifyErrorListeners(startToken, msg, null)`. The tagged grammar invokes only the last four;
  the oracle records the no-viable-alternative message for a missing `RETURN` and for a node
  pattern without parentheses. No corpus input reaches the strategy's "Unexpected end of input"
  branch; early end of input reports `mismatched input '<EOF>'` or `Invalid input`.
- Native results needing more than a parser diagnostic: `CREATE USER`/`CREATE ROLE` without a
  loaded extension raise `Parser exception: Failed parse the statement. Do you forget to load the
  extension?`; a `\U` escape that is short, non-hex, or beyond U+10FFFF hits an internal
  `UNREACHABLE_CODE` assertion, and a surrogate `\u`/`\U` escape is emitted as CESU-8 bytes
  (Ladybug4j rejects both deterministically as `INVALID_UNICODE_ESCAPE`); DDL the native transformer rejects (for
  example a missing primary key) is reported as unsupported syntax in Ladybug4j.
- Raw names (the native default column names) are built by the transformer, not from normalized
  text: comparisons use `ctx.getText()` (token text including `SP` whitespace tokens); `AND`/`OR`/`XOR`
  build left-deep binary trees named `left.raw + " AND " + right.raw`; `NOT` uses
  `"NOT " + child.toString()`; `CONTAINS`/`STARTS WITH`/`ENDS WITH` become function expressions
  named `CONTAINS`/`STARTS_WITH`/`ENDS_WITH` with raw `left.raw + " " + ctx.getText()`;
  `COUNT(*)` becomes function `COUNT_STAR` with raw `ctx.getText()`; `COUNT`/other invocations keep
  `ctx.getText()` and the `DISTINCT` flag; properties are `child.toString() + lookup.getText()`
  (the lookup text keeps the `.`, any `SP` tokens, and the key's backticks);
  `toString()` returns the raw name. Integer literals try INT64, then INT128, then UINT128.
  String literals strip quotes and apply the native escape table (`\\ \' \" \b \f \n \r \t`, `\x`
  kept verbatim, `\u`/`\U` code points). The implementation re-derives each exact function name
  constant (for example `ContainsFunction::name`) from the tag.
- `common::StatementType` and `common::ExpressionType` carry fixed `uint8` codes
  (`QUERY = 0` … `USE_GRAPH = 42`; `OR = 0` … `LAMBDA = 220`, `INVALID = 255`).

See `proposal.md` for motivation and `specs/parser/cypher/spec.md` for the behavior contract.

## Goals / Non-Goals

**Goals:**
- One entry point `Parser.parseQuery(String)` returning an immutable `List<Statement>` or throwing.
- Byte-for-byte native diagnostic messages, oracle-verified, plus structured source spans.
- An AST whose node types and fields mirror native parser classes for exactly the constructs the
  benchmark needs, with native raw names so stage 12+ can derive native column names.

**Non-Goals:**
- Binding, name resolution, type checking, or rejecting semantically invalid queries (stage 12).
  The parser does not check that variables, labels, or properties exist.
- Transforming any construct the benchmark does not need; those fail as unsupported (D6).
- Parser performance tuning (SLL-first prediction, DFA warm-up). Native uses default LL prediction;
  any change waits for a measured stage-20 need.
- Transformer extensions (native `TransformerExtension`) and internal statements.

## Decisions

### D1. Native-shaped entry point and error path

`Parser` (public, static `parseQuery`) mirrors `parser.cpp`: apply the native trim, reject empty
input, build `CypherLexer`/`LbugCypherParser` from `CharStreams.fromString`, remove default
listeners, install `ParserErrorListener` on both and `ParserErrorStrategy`, call `iC_Statements()`,
then run `Transformer`. `LbugCypherParser` is a package-private subclass of the generated parser
overriding the six members the stage-01 grammar declares; `ParserErrorStrategy` extends
`DefaultErrorStrategy` and overrides `reportNoViableAlternative` only. The listener throws
`ParserException` immediately, so no partial tree or statement list ever escapes.

`ParserException` (public, extends `RuntimeException`) carries the native message body, the
native `line`/`offset` (trimmed-input coordinates, as the message reports), and a `SourceSpan` on
the original input. `getMessage()` is `"Parser exception: " + body`, matching the native string.

*Alternative:* ANTLR's default messages plus our own format — rejected; downstream CLI and
differential tests (stage 19) compare error text with the oracle.

### D2. Code points and the trim offset

ANTLR Java `CharStreams.fromString` and the C++ `ANTLRInputStream` both index by Unicode code
point, so token indices and `charPositionInLine` agree. The native trim shifts coordinates, so
`Parser` records the trimmed prefix (code points and newlines removed) and maps every token to an
original-input `SourceSpan(startOffset, endOffset, line, column)` (code-point offsets, end
exclusive, one-based line, zero-based column). Message text keeps the native trimmed coordinates.
A golden with leading blank lines and a multi-byte literal before an error pins both systems.

### D3. AST as records under three native-shaped packages

Immutable records and sealed interfaces, with `List.copyOf` children and a `SourceSpan` on every
node:

- `parser`: `Parser`, `ParserException`, `SourceSpan`, `Statement` (sealed; replaces the marker
  `CypherStatement`), `StatementType` (enum with native codes, `StableCode`), `UnsupportedSyntax`.
- `parser.query`: `RegularQuery` (single queries + union-all flags; exactly one query this stage),
  `SingleQuery` (query parts, reading clauses, return clause), `QueryPart`, `ReadingClause`
  (sealed; `MatchClause` with patterns, optional `where`, `MatchClauseType`), `PatternElement`
  (optional path name, `NodePattern`, chains), `PatternElementChain`, `NodePattern` (optional
  variable, table names, property entries), `RelPattern` (optional variable, table names,
  `ArrowDirection`, `QueryRelType`, property entries), `ReturnClause`, `ProjectionBody`
  (distinct, items, order keys, optional skip/limit), `ProjectionItem`, `SortItem`.
- `parser.expression`: `ParsedExpression` (sealed: `ParsedOperatorExpression`,
  `ParsedLiteralExpression`, `ParsedVariableExpression`, `ParsedPropertyExpression`,
  `ParsedFunctionExpression`), `ExpressionType` (enum, native codes), `LiteralValue` (sealed:
  null, boolean, INT64, INT128, UINT128, DOUBLE, STRING).

Fields that native models but this stage never fills (union parts, query parts, path names,
non-default rel types, `OPTIONAL_MATCH`) exist with their native shape so stage 12 binds the real
structure; D6 guarantees they hold only the benchmark-reachable value in this stage. Native keeps
`alias` on `ParsedExpression`; here it lives on `ProjectionItem` so expressions stay immutable and
shareable — the only shape divergence, documented in package Javadoc.

*Alternatives:* a C++-style mutable class hierarchy (rejected: mutability and boilerplate); a
generic `Node(kind, children)` tree (rejected: untyped, hides native names).

### D4. Package-private `Transformer` over the generated visitor

`Transformer` walks generated contexts with explicit `if`/`switch` dispatch in native method order
(`transformQuery`, `transformMatch`, `transformPattern…`, `transformExpression`→`Or`→`Xor`→`And`→
`Not`→`Comparison`→ … →`Atom`), reproducing each native raw-name rule from the Context section.
It takes the token stream so spans come from start/stop tokens. Generated `parser.antlr` types are
Java-public (ANTLR emits them so) but appear only inside package-private parser classes; an
architecture test asserts no public parser signature mentions them.

### D5. Literal decoding

`LiteralValue` holds typed values: INT64 as `long`, INT128/UINT128 as range-checked `BigInteger`,
DOUBLE parsed with native-equivalent rules (including `tryDoubleCast`'s rejection of a leading
zero followed by a digit, checked on the signed text), strings unescaped by a direct port of
`transformStringLiteral`. A decimal integer above the UINT128 range and a rejected decimal fail
with the native conversion message captured from the oracle (not a parser diagnostic, because
native raises it from the cast). A `\u`/`\U` escape that is not a Unicode scalar value fails as
unsupported syntax: native either asserts or produces bytes a Java string cannot represent. Literal text is reachable only through raw names and spans; generated Java in
stage 17 receives typed constant slots, never these strings.

### D6. Unsupported syntax: one enum, fail on first construct

`UnsupportedSyntax` is an enum of stable feature identifiers grouped by category: one per non-
`QUERY` statement type plus `EXPLAIN`/`PROFILE`; clauses (`UNION`, `WITH`, `OPTIONAL_MATCH`,
`UNWIND`, `IN_QUERY_CALL`, `LOAD_FROM`, updating clauses `CREATE`/`MERGE`/`SET`/`DELETE`, join
hints); patterns (named path, variable-length/shortest relationship); projection (`RETURN *`);
expressions (arithmetic and unary operators, bitwise, string concatenation, regex match, list
operators/literals, map/struct literals, `CASE`, `CAST`, parameters, subqueries, pattern
expressions, quantifiers/lambdas, `.*` lookup, string escapes that are not Unicode scalar values). Each category maps to one placeholder
`SupportEntry` in `ParserContracts` (`LBJ-parser-unsupported-statements` stays; add
`…-unsupported-clauses`, `…-unsupported-patterns`, `…-unsupported-expressions`).

The transformer throws `UnsupportedSyntaxException` (public, extends common
`UnsupportedFeatureException`, adding `feature()` and `span()`) at the first unsupported context in
source order. Because the whole input is transformed before return, no statement escapes when any
part fails, and no binder/catalog work can start. Rejection happens in the transformer, after a
successful native-equivalent parse, so the accept/reject boundary of the grammar is unchanged.

`StatementCategory` and `UnsupportedStatements.reject` are superseded and removed, with
`ProposalPlaceholderAuditTest`, `OwnershipMetadataTest`, the architecture map, and the support
matrix updated in the same change (no compatibility alias).

*Alternative:* transform everything the grammar accepts into AST and let stage 12 reject —
rejected: large unreviewed transformer surface and risk of a construct being silently ignored.

### D7. Corpora, goldens, and the oracle

- **Benchmark goldens**: a test-only deterministic renderer (indented S-expression of node type,
  fields, raw names, spans) writes `parser/src/test/resources/golden/benchmark/qNN.ast`. The test
  reads queries from `benchmark/harness/workload/queries/` (checksummed stage-01 data). Goldens are
  regenerated only by an explicit `-Dladybug4j.updateGoldens=true` run and reviewed as diffs.
- **Native oracle corpus**: `tools/generate-parser-fixtures.py` loads the released `v0.21.1`
  shared library `liblbug-linux-x86_64.tar.gz` (`liblbug.so.0.21.1`, C API, asset URL/SHA-256 and
  `lbug_get_version()` recorded in the parser fixture manifest) through Python `ctypes`, opens a
  throwaway in-memory database, and calls `lbug_connection_prepare` with the exact corpus input
  for each entry of `fixtures/native-v47/parser/corpus.yaml` (valid benchmark-shaped statements,
  syntax errors, valid-but-unsupported statements of every `UnsupportedSyntax` value). Prepare
  runs the same `ClientContext::parseQuery` → `Parser::parseQuery` path as `query` but never
  executes, so DDL, `COPY`, `EXPORT`, or `INSTALL` entries have no side effects. The generator
  records the oracle outcome by error prefix — `parsed` (success, or any binder/connection error
  raised after a successful parse, including "multiple statements" from prepare),
  `parser-error` (`Parser exception: `), or `conversion-error` (`Conversion exception: `, the
  over-range integer cast raised inside the transformer), or `native-assertion` (an internal
  `UNREACHABLE_CODE`; such entries name the unsupported feature and span Ladybug4j reports
  instead) — with the exact message in
  `expected.json` plus a manifest, and refuses to write when an outcome disagrees with the
  corpus entry's declared intent. Each entry runs in a child process with a `timeout=`; `--check`
  is wired into the `check` gate like the other fixture checks (verifying committed hashes and
  corpus/expectation agreement, not rerunning the oracle).

  *Why not `lbug_cli`:* the `v0.21.1` shell rewrites input before `Connection::query`
  (`EmbeddedShell::processInput`/`run`): it right-trims each line, drops blank lines, decodes
  `\uHHHH`/`\UHHHHHHHH` before the parser sees them, collapses trailing semicolons, and gates on
  `cypherComplete`. Verified against the cached CLI: a leading-blank-line error reports a
  different line, and `"é"` reaches the parser already decoded. The CLI therefore cannot be
  the oracle for parser positions or string escapes; the C library receives the input unchanged.
  The storage fixtures of earlier stages keep using `lbug_cli`, where this preprocessing is
  irrelevant.
- **Java tests** assert, per corpus entry: accept/reject agrees with the oracle, parser-error text
  is identical, and unsupported entries yield the expected feature and span. A coverage test fails
  when an `UnsupportedSyntax` value lacks a corpus entry.

### D8. Generation reproducibility

A `checkParserGeneration` task runs the ANTLR tool twice into separate temp directories and
compares bytes, and records a hash of the generated sources (with the `// Generated from <path>`
header line normalized, since ANTLR embeds the absolute grammar path) in `build-manifest.json`.
Nothing generated is committed; `checkProvenance` remains the grammar-byte gate.

## Risks / Trade-offs

- [Raw-name rules are subtle (whitespace via `getText`, `NOT` via `toString`, comments inside an
  expression become part of the raw name)] → port each rule as written at the tag and pin it with
  goldens; stage 19 differential column names catch drift.
- [ANTLR Java and C++ runtimes could differ in error reporting (expected-token sets, recovery
  before reporting)] → the listener throws on the first report, and the oracle corpus compares full
  message text for every syntax-error entry.
- [The large grammar makes cold first parse slow on the JVM] → accepted for now; cold parse time is
  reported separately in stage 20 rather than tuned blindly.
- [Rejecting broad syntax in the parser means later stages must widen it] → widening is a
  deliberate transformer change with corpus entries moving from unsupported to supported.
- [The test reads benchmark queries outside the module] → path resolved from the root project dir
  and guarded by the existing workload checksum gate.

## Migration Plan

Not applicable beyond the internal API replacement in D6; no on-disk format or external API is
involved.
