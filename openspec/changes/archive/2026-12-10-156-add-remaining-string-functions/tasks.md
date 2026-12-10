## 1. First tranche

- [x] 1.1 `ValueWriter` incremental computed strings, accounted under the governor (D2)
- [x] 1.2 `TextFunctions` and `StringDefinitions` for the twelve functions, descriptors, registry aliases, the `STARTS WITH`/`ENDS WITH` operators (D1, D4–D6)
- [x] 1.3 Constants fold through the execution engine (D3)
- [x] 1.4 Row reference evaluator cases
- [x] 1.5 Tests: `TextFunctionsTest` (invalid UTF-8, length-changing case mappings, pad sizes) and `StringFunctionsQueryTest` (native values and errors, columns in every mode with 1 and 4 workers)

## 2. Second tranche

- [x] 2.1 `tools/generate-utf8proc-tables.py`, `utf8proc-tables.txt`, `Utf8procTables`; case mapping reads them (D4, D8)
- [x] 2.2 `SUBSTR`/`SUBSTRING`, `LEFT`, `RIGHT`, `REVERSE`, `ARRAY_EXTRACT`, `SIZE` and `LIST_EXTRACT` over `STRING`, `SPLIT_PART`, oracle cases (D8, D9)
- [x] 2.3 Tests: native constants from `string.test` and `string_utf8.test`, columns in every mode

## 3. Gates

- [x] 3.1 Support matrix, build manifest, `checkFormat`, `check` on AWS, Python tests, `openspec validate`
