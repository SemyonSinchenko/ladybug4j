# Tasks

## 1. Grammar provenance and generation

- [x] 1.1 Re-verify the stage-01 grammar against the tag (`git -C ladybug show v0.21.1:scripts/antlr4/Cypher.g4`), confirm every Java-target modification in `parser/provenance/grammar.yaml` is still the complete diff, and record any new parser-hook or action adaptation there with its reason; verify `checkProvenance` passes and fails on a deliberately mutated grammar copy.
- [x] 1.2 Add `checkParserGeneration` (design D8): generate twice into separate temp directories, compare bytes, and record the normalized generated-source hash in `build-manifest.json`; wire it into `check` and verify a second run is byte-identical and nothing under `parser/build` is committed.
- [x] 1.3 Confirm the distribution and `checkAttributionFiles` ship the Ladybug MIT notice, openCypher Apache-2.0 notice, and grammar provenance, and update `THIRD_PARTY_NOTICES.md` if the stage adds copied material (ported escape table, error strategy); verify `installDist` output contains them.

## 2. Native oracle corpus

- [x] 2.1 Add `fixtures/native-v47/parser/corpus.yaml` with entries for: all 30 benchmark queries, comment/whitespace/multi-statement/escape variants, the six native custom syntax errors, no-viable-alternative and end-of-input errors, leading-blank-line and multi-byte-before-error position cases, an over-UINT128 integer, and at least one valid statement per planned `UnsupportedSyntax` value; verify the file lists an id and intended outcome per entry.
- [x] 2.2 Add `tools/generate-parser-fixtures.py` loading the released `v0.21.1` `liblbug-linux-x86_64.tar.gz` shared library through `ctypes` (asset URL, SHA-256, and `lbug_get_version()` check recorded in the parser fixture manifest; design D7 explains why `lbug_cli` is unsuitable) and calling `lbug_connection_prepare` with the exact input on a throwaway in-memory database, one child process per entry with a `timeout=`, recording `parsed`, `parser-error`, or `conversion-error` plus exact message into `expected.json` and a manifest with per-file hashes, and refusing to write when an outcome disagrees with the declared corpus intent; verify `--check` passes and a hand-edited expectation fails it.
- [x] 2.3 Wire the parser-fixture `--check` into the root `check` gate alongside the other fixture checks; verify `./gradlew check` fails when `expected.json` is altered.

## 3. Entry point, diagnostics, and spans

- [x] 3.1 Add `SourceSpan`, `ParserException`, `Parser.parseQuery` with the native C-locale whitespace trim and empty-input rejection, `LbugCypherParser` overriding the six `notify*` hooks with native messages, `ParserErrorListener` with the native message/underline format, and `ParserErrorStrategy` overriding `reportNoViableAlternative` (design D1); verify unit tests for empty, whitespace-only, and comment-only input.
- [x] 3.2 Map tokens to original-input code-point spans and keep native trimmed coordinates in message text (design D2); verify the leading-blank-line and multi-byte-before-error goldens and that line/column of a multi-line query point at the first token.
- [x] 3.3 Add the syntax-error corpus test: every `parser-error` oracle entry yields `ParserException` with identical `getMessage()`, line, and offset, every `parsed` entry does not, and an error in a later statement returns nothing; verify the test passes over the committed fixtures.

## 4. AST contracts and transformer

- [x] 4.1 Add `StatementType` and `ExpressionType` with native `v0.21.1` codes, `MatchClauseType`, `ArrowDirection`, `QueryRelType`, and `LiteralValue`; verify enum codes against the tag headers in a table-driven test.
- [x] 4.2 Add the immutable AST records and sealed hierarchies in `parser`, `parser.query`, and `parser.expression` (design D3), replacing the `CypherStatement` marker with `Statement`, with Javadoc on immutability, span coordinates, and the alias-on-`ProjectionItem` divergence; verify defensive copies and unmodifiable child lists.
- [x] 4.3 Implement `Transformer` statement/query/match/pattern transforms: multiple pattern elements, chains, shared and anonymous variables, labels/types, `LEFT`/`RIGHT`/`BOTH` directions, node and relationship property maps (design D4); verify benchmark queries 3, 7, 14, 22, and 30 shapes in focused tests.
- [x] 4.4 Implement expression transforms with native raw names: left-deep `OR`/`XOR`/`AND`, `NOT`, the six comparisons, `IS NULL`/`IS NOT NULL`, `CONTAINS`/`STARTS_WITH`/`ENDS_WITH`, property, variable, function invocation with `DISTINCT`, `COUNT_STAR`, and `DATE(...)` as a function; verify precedence, associativity, non-binary comparison, and raw-name tests including whitespace inside comparisons.
- [x] 4.5 Implement literal decoding (design D5): INT64→INT128→UINT128 integers, doubles, booleans, null, and the native string-escape port, plus case-insensitive keywords and backtick identifiers; verify escape, boundary-integer, over-range integer (oracle message), and escaped-identifier tests.
- [x] 4.6 Implement projection transforms: `RETURN`, `DISTINCT`, items with aliases, `ORDER BY` with `ASC`/`DESC` per key, `SKIP`, and `LIMIT` as parsed expressions; verify benchmark queries 5, 11, 17, and 21 projection bodies.
- [x] 4.7 Add the architecture assertion that no public parser signature exposes a `parser.antlr` type and parser references only `common` and the ANTLR runtime; verify the dependency tests pass and fail on a fixture class that leaks a generated type.

## 5. Unsupported syntax

- [x] 5.1 Add `UnsupportedSyntax` feature identifiers, the per-category placeholder `SupportEntry`s in `ParserContracts`, and `UnsupportedSyntaxException` with `feature()` and `span()` (design D6); verify the support inventory lists each category and identifiers are unique and stable.
- [x] 5.2 Make the transformer reject every non-`QUERY` statement, `EXPLAIN`/`PROFILE`, unsupported clauses, named paths, recursive relationships, `RETURN *`, and unsupported expressions at the first offending context with its exact span; verify a write clause is never dropped and no statement is returned when any part fails.
- [x] 5.3 Remove `StatementCategory` and `UnsupportedStatements` and update `ProposalPlaceholderAuditTest`, `OwnershipMetadataTest`, `docs/architecture-map.md`, and package Javadoc to the new contracts; verify the `:main` architecture tests pass with no lingering reference.
- [x] 5.4 Add the valid-but-unsupported corpus test and the coverage check: each oracle-`parsed` unsupported entry yields its recorded feature and span, and an `UnsupportedSyntax` value without a corpus entry fails; verify both directions.

## 6. Benchmark acceptance

- [x] 6.1 Add the test-only deterministic AST renderer and the `-Dladybug4j.updateGoldens=true` regeneration path, generate `parser/src/test/resources/golden/benchmark/q01.ast`–`q30.ast`, and review them against the native raw-name rules; verify the benchmark test passes and fails on a perturbed golden.
- [x] 6.2 Add determinism tests: repeated and concurrent parses (bounded executor with timed joins) of every benchmark query render identically; verify under the Gradle test timeout.
- [x] 6.3 Document the parser public API, AST shape, span coordinates, diagnostics, and supported/unsupported syntax in `docs/parser.md`; verify every documented example parses or fails as stated via a doc-example test.

## 7. Delivery gates

- [x] 7.1 Regenerate `support-matrix.json` and `build-manifest.json`, and confirm parser entries claim only the benchmark subset with no new compatibility level claimed; verify `checkBuildManifest` passes.
- [x] 7.2 Run `timeout 300s ./gradlew :parser:test --no-daemon` and the `:main` architecture tests first, then `timeout 300s ./gradlew checkFormat --no-daemon` and `timeout 300s ./gradlew check --no-daemon`, plus `git diff --check`; verify all pass.
- [ ] 7.3 Verify the stage is a complete deliverable: `git status --porcelain` shows no untracked stage implementation, fixture, spec, or manifest files; report files changed, tests run, and tests intentionally not run.

## Workflow follow-up

- Archive the change after the project's review requirements are satisfied.
- Verify the archived result and the synced `openspec/specs/parser/cypher/spec.md`.
