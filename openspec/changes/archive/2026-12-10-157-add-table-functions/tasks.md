## 1. CALL path

- [x] 1.1 Parser `CallClause` with WHERE and YIELD items; code 44 retired; parser corpus regenerated
- [x] 1.2 Catalog payloads keep the table comment (D5)
- [x] 1.3 `TableFunctionBinder` rows for the implemented functions, `BoundCallClause`, native binding rules and messages (D1, D2, D4)
- [x] 1.4 Logical `TableFunctionCall` leaf, cross product after earlier clauses, predicate conjuncts, every operator switch (D6)
- [x] 1.5 Physical `TableFunctionCall` source and mapping (D6)

## 2. Tests

- [x] 2.1 Binder corpus `call-*` entries captured from the native oracle (columns, rows, errors)
- [x] 2.2 `TableFunctionQueriesTest` over the native-decoded benchmark catalog with native-captured rows, YIELD, WHERE, cross product, several batches
- [x] 2.3 Parser transform test

## 3. Gates

- [x] 3.1 Support matrix, build manifest, `checkFormat`, `check` on AWS, Python tests, `openspec validate`
