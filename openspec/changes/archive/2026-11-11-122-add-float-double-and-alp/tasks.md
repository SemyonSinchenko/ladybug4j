# Tasks

## 1. Native captures first

- [x] 1.1 Extend `tools/lbug_capi.py` with the `lbug_prepared_statement_bind_float`/`_double` and `lbug_value_get_float`/`_double` signatures. Add the binder corpus schema `float-types` to `tools/generate-binder-fixtures.py` (DDL in `tools/lbug_oracle.py`). Build the catalog fixture `float-types-schema-only-db` from the same DDL (D9). Verify that the generator's `--check` mode accepts the unchanged corpus.
- [x] 1.2 Add the binder corpus entries of the "Floating-type corpus entries" requirement and capture them with the released `liblbug`. Re-intend the existing entries `unsupported-double-literal` and `int-width-cast-int64-to-double`. Compare the captures with the native facts in design.md: literal names and value text, common types including integer with `FLOAT`, `^` binding, cast type names and folding messages, aggregate result types, and typed parameters. If a capture disagrees with a binder or scalar-engine delta scenario, record an I-note and stop for the maintainer before continuing.
- [x] 1.3 Add the floating operand tables `F_FLOAT`/`F_DOUBLE` and the operator, `^` and cast captures (raw bits or error text) to `tools/generate-expression-fixtures.py`, including the P3 case `127.6` → `INT8` and the NaN-producing operations. Regenerate, and check that the manifest records every pair. Write `fixtures/native-v49/provenance/floating-native-facts.md` with the design's native facts, commands and captured output.

## 2. Contract and storage

- [x] 2.1 After the maintainer has edited the `Types.java` rows, the `NativeFormat` `ALP` row and `contract.sha256` (D1, P9):
  - update the `ContractSurfaceTest` expectations;
  - move the scan-only admission tests to a synthetic support assignment (P6);
  - inventory every type switch and type list to extend into `.agents-memory/122/`.

  Verify "Support today is unchanged", "Limited contract authorization for floating types", "Codec support is unchanged" and "Floating leaves in nested shapes" (the admission part) with `timeout 600s ./gradlew :common:test --no-daemon`.
- [x] 2.2 Build the node-scan fixture `floats-db` with the released CLI (D9). It includes the relationship table with ALP properties and the `DOUBLE` primary-key table. Add the manifest entries (segment codec, ALP parameters, raw-bit values, the `ORDER BY` capture) and the "Floating fixture coverage is verified" check in `tools/generate-node-scan-fixtures.py`, plus its Python reference decoder for ALP. Verify with the generator's `--check` mode that the reference decoder reproduces every captured value.
- [x] 2.3 Implement D2:
  - `ValueForm.FLOATING` in `Column.pairing`, with the floating codec admission;
  - the constant floating fix;
  - the `Codecs.Alp` codec with child decoding, exception pages and the merge-walk patch;
  - ALP metadata and exception validation;
  - derived negative fixtures.

  Verify every scenario of the node-scan delta and "Floating relationship properties" with `timeout 600s ./gradlew :storage:test --no-daemon`. Extend the scan allocation-budget test with an ALP segment.

## 3. Definitions, registry and binder

- [x] 3.1 Implement the D4 definitions: floating comparisons in native's negated form, infallible arithmetic, `^` with `StrictMath.pow`, the casts between integer and floating types with failure companions, the order-key normalizations, and their extraction into `KernelBodies`. Test each definition against the expression fixture (raw bits) and against `BigDecimal` and IEEE references at the extremes, including "Floating-to-integer cast companion". Show with the version pin test that existing lines are unchanged and that `=` names the existing equality bodies. Record any P5 `pow` disagreement as an I-note.
- [x] 3.2 Extend `RowReferenceEvaluator` with floating values (D6) and keep `RowReferenceEvaluatorIndependenceTest` green.
- [x] 3.3 Implement the D3 registry: floating arithmetic and comparison overloads, `^`, the `TO_FLOAT`/`TO_DOUBLE` descriptors, integer `TO_*` over floating sources, floating `SUM`/`AVG`, and the `VERSION` bump. Update `FunctionRegistryTest` and the registry pin.
- [x] 3.4 Implement the D3 binder:
  - `BoundValue.DoubleValue`/`FloatValue` with every caller;
  - `DOUBLE` literal binding, with `UnsupportedLiterals` narrowed;
  - floating implicit casts and `castTo` arms;
  - `CAST`/`TO_*` binding and folding, including `INT128` constants (P4);
  - floating parameters in `ParameterValues`.

  Verify every binder-delta scenario over in-memory catalogs, and `BinderOracleCorpusTest` over the `benchmark`, `int-widths` and `float-types` schemas. Check that the benchmark binding goldens change only in their registry version line.

## 4. Execution and generated stages

- [x] 4.1 Implement scalar execution: literal, constant and parameter forms with exact bits (D6), comparison, arithmetic, `^` and cast evaluators through the interpreter kernels, and the extended `InterpreterKernelGenerator`. Verify the scalar-engine delta scenarios against the expression fixture. Extend `KernelCoverageTest` and the scalar differential with every floating operation over flat, unflat, sliced and null inputs.
- [x] 4.2 Implement D5: `FLOAT`/`DOUBLE` slot types, `valueSlotType`, the emitter's floating loads and stores, fused CASE over floating results, and bit-pattern comparison in `VerifyingRegionStage`. Verify "Floating filter and projection", "Floating type separates cache keys", "Floating constants keep their bits", "Verification compares floating bit patterns" and the CASE coverage scenario in eager and adaptive modes, with the tier differential extended to floating values.
- [x] 4.3 Implement the D7 order keys and grouping: `OrderKeys.formOf`, `FixedWidthValues.encodeOrderKeys` with the floating normalization, `KeyShape.orderableLeaf`, and `NestedValues` floating ordering. Pin encoded bytes for the special values. Verify "Floating keys" against the fixture's `ORDER BY` capture, "Encoded keys are pinned" and "Encoded order equals the reference order". Show that the existing byte pins are unchanged. Verify "Floating hash values", "Floating key equality" and "Floating group keys".
- [x] 4.4 Implement the D7 aggregates: the floating `SUM`/`AVG` state with repeated addition per multiplicity, merge and finalization, and floating `MIN`/`MAX` through the comparison definitions. Verify the hash-aggregate delta scenarios, including "NaN follows processing order" and "Exact floating sums are worker independent". Extend the aggregate allocation-budget test with a `DOUBLE` input.

## 5. Client surfaces

- [x] 5.1 Implement D8:
  - `QueryParameters.withDouble`/`withFloat` and the `ClientSession` setters;
  - the narrowed `CLIENT_PARAMETER_TYPES` text;
  - Python `float` → `DOUBLE` in `connection.py` and `_bridge.py`.

  Verify "Floating setters", "Floating type change plans again", the Python "Supported values round-trip" and "Special floats round-trip" scenarios, and the arrow-export delta scenarios. Run the Python tests through the Makefile target with `JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`.

## 6. End to end, support claims and integration

- [x] 6.1 Run end-to-end queries over in-memory sources and the `floats-db` fixture, with 1 and 3 workers, in interpreted, eager and adaptive modes:
  - ALP-backed scans of node and relationship properties;
  - NaN filters;
  - mixed integer/`FLOAT`/`DOUBLE` arithmetic and comparisons;
  - explicit casts with a failing cast and counters back at baseline;
  - grouping, `DISTINCT` and `ORDER BY` on floating keys;
  - SUM/AVG/MIN/MAX per floating type;
  - a `DOUBLE` primary-key filter planned as `SCAN`;
  - a floating parameter.
- [x] 6.2 Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`. Check that the type rows, the `ALP` codec entry, the function scopes and the parameter scopes name the floating types. Update `docs/not-for-humans/architecture-map.md` if `ArchitectureMapTest` requires it, and the semantic-fixture reader list if the new definition tests read the expression fixture. Then run, in order:
  - focused module tests;
  - `timeout 600s ./gradlew checkFormat --no-daemon`;
  - `timeout 600s ./gradlew check --no-daemon`;
  - `git diff --check`;
  - `openspec validate 122-add-float-double-and-alp --strict`.

  Record implementation decisions as I-numbered notes in design.md. Leave README, docs and git state untouched.

## Workflow follow-up

- Maintainer gate on plan findings P1–P10 before implementation starts, including the amended proposal (P1) and the contract edit (P9).
- Archive with `/openspec-archive-change` after verification; the host commits.
