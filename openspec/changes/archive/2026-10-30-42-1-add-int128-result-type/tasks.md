# Tasks

## 1. Contract

- [x] 1.1 Add `TypeSupport.RESULT` and move `INT128` to `RESULT`, since `"42.1"` (design D1). Update `contract.sha256` in the same edit (maintainer-approved). Extend every `switch` over `TypeSupport` that the exhaustiveness gate reports. Update `TypesTest` for the modified "Support today is unchanged" and "Status follows the class" scenarios. Verify `timeout 600s ./gradlew :common:test --no-daemon` passes, including the contract hash and provenance tests.

## 2. Vectors and results

- [x] 2.1 Return a 16-byte fixed layout for `INT128` and add the `ValueVector` word accessors (design D2). Verify with `common` unit tests for the "Boundary values round-trip", "Sliced unaligned view", and "Native byte order" scenarios, plus a `ThreadMXBean` test that a steady-state write/read loop allocates nothing per value.
- [x] 2.2 Add width 16 to `RowBuffer` and `ResultStreamReader` (`FIXED_16`), and the `ResultBatch` accessors `getInt128Low`, `getInt128High`, and `getBigInteger` (design D2, D3). Verify with `processor` tests that a collected `INT128` column with nulls reads back exactly across several result batches.

## 3. Binding

- [x] 3.1 Bind `Int128Value` literals to `INT128` constants and let `LiteralExpressionEvaluator` fill them (design D4). Verify with binder tests for the "Integer literal beyond INT64" and "Returned INT128 literal" scenarios, and with the modified "Other parsed literal types unsupported" scenario (`DOUBLE`, `UINT128`).
- [x] 3.2 Add the `RESULT` input gate (design D4). Verify with binder tests for "INT128 as an input": comparison, `WHERE`, `ORDER BY`, `RETURN DISTINCT`, `COUNT`, and use as a grouping key all fail with `LBJ-binder-unsupported-types` naming `INT128`.

## 4. Export and clients

- [x] 4.1 Map `INT128` to `d:38,0` in `ArrowExport`, zero-copy (design D2). Verify with a `main` export test for the "INT128 as decimal128 without a copy" scenario through the C Data importer, and with the "Values round-trip exactly" test extended to an `INT128` column.
- [x] 4.2 Verify Python import and output: `RETURN 170141183460469231731687303715884105727 AS big` imports as `decimal128(38, 0)` with the exact value. The console `table` and `csv` writers print the digits without a decimal point. Make the `json` writer emit a JSON number (design D3). Verify with pytest cases under `timeout 300s`.

## 5. Support metadata and gates

- [x] 5.1 Update the `UNSUPPORTED_LITERALS` and Arrow-export scope text, and regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix` and `make build-manifest` (design D5). Verify that `SupportMatrixTest` and the support-registry tests pass.
- [x] 5.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Check known flaky tests alone before blaming the change.

## Workflow follow-up

- The maintainer commits from the host. Confirm with `git status --porcelain` that nothing of the change is left untracked.
- Archive the change, syncing the four spec deltas.
