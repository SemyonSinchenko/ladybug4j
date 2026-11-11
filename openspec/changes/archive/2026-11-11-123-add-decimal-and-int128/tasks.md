# Tasks

## 1. Native captures first

- [x] 1.1 Extend `tools/lbug_capi.py` with `lbug_value_create_int128`, `lbug_value_create_decimal`, `lbug_prepared_statement_bind_value`, `lbug_value_get_int128` and `lbug_value_get_decimal_as_string`. Add the binder corpus schema `exact-types` to `tools/generate-binder-fixtures.py` (DDL in `tools/lbug_oracle.py`). Build the catalog fixture `exact-types-schema-only-db` from the same DDL (D10). Verify that the generator's `--check` mode accepts the unchanged corpus.
- [x] 1.2 Add the binder corpus entries of the "Exact-type corpus entries" requirement and capture them with the released `liblbug`. Re-intend the existing `unsupported-int128-*`, `unsupported-uint128-literal`, `arith-int128-unsupported`, `list-of-int128-unsupported` and 128-bit cast entries. Compare the captures with the design's native facts: type names and errors, common types, decimal result types, folding messages, aggregates over decimals (P7), `TO_*` over decimals (P11) and typed parameters. If a capture disagrees with a binder or scalar-engine delta scenario, record an I-note and stop for the maintainer before continuing.
- [x] 1.3 Add the exact numeric operand tables (`X_INT128`, `X_UINT128` and one decimal table per physical width) and the operator and cast captures (decimal text or error text) to `tools/generate-expression-fixtures.py`. Include the P5 wrap inputs with the `beyond-native` intent, and `INT128_MIN / -1` and `% -1` (P9). Capture a `liblbug` Arrow export of negative narrow decimals (P4). Regenerate, and check that the manifest records every pair. Write `fixtures/native-v49/provenance/exact-numeric-native-facts.md` with the design's native facts, commands and captured output.

## 2. Contract, word library and storage

- [x] 2.1 After the maintainer has edited `Types.java` (the three rows and the removal of `TypeSupport.RESULT`) and `contract.sha256` (D1, P2):
  - update `ContractSurfaceTest`, `TypesTest` and `ArrowExportTest` expectations;
  - remove `requireNotResultOnly` and its call sites;
  - admit decimal leaves in `TypeAdmission`;
  - inventory every type switch and type list to extend into `.agents-memory/123/`.

  Verify "Support today is unchanged", "Limited contract authorization for exact numerics", "Exact numeric leaves in nested shapes" and "Exact numeric property fields" (the admission parts) with `timeout 600s ./gradlew :common:test --no-daemon`.
- [x] 2.2 Implement `Int128Math` (D2) and move the existing 128-bit helpers onto it. Test it against `BigInteger` over seeded and boundary words, covering carries, signed and unsigned comparison, multiplication high words, division and remainder by every divisor width, power-of-ten tables and decimal text. Add an allocation-budget test for its steady-state calls. Verify the vector-memory delta scenarios ("UINT128 execution layout", "Decimal values are scaled integers") together with the `UINT128` layout mapping in `VectorLayout`.
- [x] 2.3 Build the node-scan fixture `exact-db` with the released CLI (D10), including the relationship table and the `INT128` primary-key table. Add the manifest entries (segment codec, width, sign flag, offset, decimal-text values, the `ORDER BY` capture) and the "Exact numeric fixture coverage is verified" check in `tools/generate-node-scan-fixtures.py`, with a Python reference decoder for the 128-bit packer. Verify with the generator's `--check` mode that the reference decoder reproduces every captured value.
- [x] 2.4 Implement D3:
  - `ValueForm.WIDE` and the decimal pairings in `Column.pairing`;
  - the 16-byte constant;
  - `Codecs.WideBitpacking` with native's packing-info derivation;
  - `UINT128` codec admission;
  - derived negative fixtures.

  Verify every scenario of the node-scan and CSR deltas and the catalog delta's "Bounded scalar extra info is decoded" with `timeout 600s ./gradlew :storage:test :catalog:test --no-daemon`. Extend the scan allocation-budget test with a bit-packed `INT128` segment.

## 3. Definitions, registry and binder

- [x] 3.1 Implement the D5 definitions:
  - word-split 128-bit arithmetic, comparisons, casts, hashes and order-key normalization;
  - scale-generic decimal arithmetic and casts per physical width, with failure companions;
  - their extraction into `KernelBodies`.

  Test each definition against the expression fixture and against `BigInteger`/`BigDecimal` references at the extremes, including "Words agree with the reference", "Decimal cast companion" and "Decimal definitions are scale-generic". Show with the version pin test that existing lines are unchanged.
- [x] 3.2 Extend `RowReferenceEvaluator` with the 128-bit and decimal values (D7), and keep `RowReferenceEvaluatorIndependenceTest` green.
- [x] 3.3 Implement the D4 registry:
  - 128-bit and decimal comparison and arithmetic overloads, with the decimal bind step;
  - `TO_INT128`/`TO_UINT128`;
  - 128-bit casts in `integerCasts`;
  - `SUM`/`AVG`/`MIN`/`MAX` over the 128-bit types and unsigned `SUM`;
  - the `VERSION` bump.

  Update `FunctionRegistryTest` and the registry pin.
- [x] 3.4 Implement the D4 binder:
  - `BoundValue.Uint128Value`/`DecimalValue` with every caller, and `UINT128` literal binding with `UnsupportedLiterals` removed;
  - decimal type-name parsing;
  - the decimal and 128-bit common types in `CastRules`;
  - the explicit casts and folding;
  - 128-bit and decimal parameters in `ParameterValues`.

  Verify every binder-delta scenario over in-memory catalogs, and `BinderOracleCorpusTest` over the `benchmark`, `int-widths`, `float-types` and `exact-types` schemas. Check that the benchmark binding goldens change only in their registry version line.

## 4. Execution and generated stages

- [x] 4.1 Implement scalar execution: literal, constant and parameter forms (D7), comparison, arithmetic and cast evaluators through the interpreter kernels, and the extended `InterpreterKernelGenerator` with 16-byte stores. Verify the scalar-engine delta scenarios against the expression fixture. Extend `KernelCoverageTest` and the scalar differential with every exact numeric operation over flat, unflat, sliced and null inputs. Extend the expression allocation-budget test with `INT128` and `DECIMAL(38, s)` arithmetic.
- [x] 4.2 Implement D6:
  - the `INT128`/`UINT128` slot types and two-word loads and stores;
  - decimal slots by physical type, with constant precision bounds and rescaling factors;
  - two-word comparison in `VerifyingRegionStage`.

  Verify the query-specific-simd delta scenarios in eager and adaptive modes, with the tier differential extended to the exact numeric types ("Exact numeric tier differential").
- [x] 4.3 Implement the D8 keys:
  - `KeyType.INT128`/`UINT128`;
  - hashing, equality, `AggregateMerge` and `HashTable` arms;
  - `OrderKeys.formOf` and `FixedWidthValues.encodeOrderKeys` for 16-byte and decimal keys;
  - `KeyShape.orderableLeaf` and `NestedValues` ordering;
  - nested key admission with decimal schemas.

  Pin encoded bytes. Verify "Exact numeric keys" against the fixture's `ORDER BY` capture, "Encoded keys are pinned", "Encoded order equals the reference order", "Exact numeric hash values", "128-bit key equality", "Exact numeric group keys" and the hash-table delta scenarios. Show that the existing byte pins are unchanged.
- [x] 4.4 Implement the D8 aggregates: signed and unsigned 128-bit `SUM` with native's messages, `AVG` through `X87`, and 128-bit `MIN`/`MAX` through the comparison definitions. Verify the hash-aggregate delta scenarios, including "Unsigned sums" and "AVG of large values" against native captures. Extend the aggregate allocation-budget test with an `INT128` input.

## 5. Client surfaces

- [x] 5.1 Implement D9:
  - `QueryParameters.withInt128`/`withDecimal` and the `ClientSession` setters;
  - the `CLIENT_PARAMETER_TYPES` text;
  - `ArrowExport` decimal mapping with the counted widening copy (after the P3 decision);
  - `ResultStreamReader`/`ResultBatch` read-back;
  - `NativeValueText`;
  - Python `int`/`Decimal` mapping in `connection.py` and `_bridge.py`.

  Verify the arrow-export, client-session and Python embedding delta scenarios. Run the Python tests through the Makefile target with `JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`, including the bridge stress tests for exports holding widened decimal buffers.

## 6. End to end, support claims and integration

- [x] 6.1 Run end-to-end queries over in-memory sources and the `exact-db` fixture, with 1 and 3 workers, in interpreted, eager and adaptive modes:
  - bit-packed and constant `INT128` and decimal scans of node and relationship properties;
  - decimal arithmetic across scales, with an overflow failing the query;
  - mixed integer/decimal/`DOUBLE` comparisons;
  - explicit casts with a failing cast and counters back at baseline;
  - grouping, `DISTINCT` and `ORDER BY` on 128-bit and decimal keys;
  - `SUM`/`AVG`/`MIN`/`MAX` over `INT128` and unsigned `SUM` cast to `INT128`;
  - an `INT128` primary-key filter planned as `SCAN`;
  - `INT128` and decimal parameters.
- [x] 6.2 Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`. Check that the type rows, the function scopes, the parameter scopes and the A0 export entry name the exact numeric types, and that no `RESULT` level remains. Update `docs/not-for-humans/architecture-map.md` if `ArchitectureMapTest` requires it, and the semantic-fixture reader list if the new definition tests read the expression fixture. Then run, in order:
  - focused module tests;
  - `timeout 600s ./gradlew checkFormat --no-daemon`;
  - `timeout 600s ./gradlew check --no-daemon`;
  - `git diff --check`;
  - `openspec validate 123-add-decimal-and-int128 --strict`.

  Record implementation decisions as I-numbered notes in design.md. Leave README, docs and git state untouched.

## Workflow follow-up

- Maintainer gate on plan findings P1–P11 before implementation starts, in particular the contract edit (P2), the export copy exception (P3) and `UINT128` export (P6).
- Archive with `/openspec-archive-change` after verification; the host commits.
