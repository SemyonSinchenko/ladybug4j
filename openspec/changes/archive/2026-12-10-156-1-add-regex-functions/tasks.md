## 1. Vendored RE2/J

- [x] 1.1 `:re2j` subproject: RE2/J 1.9 sources renamed to `io.github.semyonsinchenko.ladybug4j.re2j`, `provenance.yaml`, license, `THIRD_PARTY_NOTICES.md` row (D1)
- [x] 1.2 `Utf8Matcher`: worker-local machine, reusable UTF-8 input, reused capture array; `Utf8MatcherTest` (D1)
- [x] 1.3 Build wiring: settings, dependency-edge table, architecture map, format and scan exclusions

## 2. Functions

- [x] 2.1 `RegexCache` in `StructuralContext`; `RegexFunctions` and `RegexDefinitions` (D2, D4, D5)
- [x] 2.2 `ListWriter.appendText` with one commit per batch (D5)
- [x] 2.3 Descriptors, `ScalarImplementation` codes, registry names, `REGEXP_REPLACE` option checks and literal escapes in the binder (D3, D6)
- [x] 2.4 `=~` in the parser, parser corpus (D6)

## 3. Tests

- [x] 3.1 `RegexFunctionsQueryTest.nativeEdgeRulesMatch` and `errorsMatchNative`: rewrite rules, empty matches, invalid patterns, escapes, option checks
- [x] 3.2 `RegexFunctionsQueryTest`: native values from `string.test` and `string_param_cast.test`, pattern columns, every codegen mode with 1 and 4 workers; `RegexAllocationBudgetTest`; `ExpressionTransformTest` for `=~`; a Python packaging test
- [x] 3.3 Binder corpus entries (folded values and errors), captured from native

## 4. Gates

- [x] 4.1 Support matrix, build manifest, `checkFormat`, `check` on AWS, Python tests, `openspec validate`
