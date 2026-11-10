# Tasks

## 1. Native captures first

- [x] 1.1 Extend `tools/lbug_capi.py` with the `lbug_prepared_statement_bind_{int8,int16,int32,uint8,uint16,uint32,uint64}` signatures, and let binder corpus entries name a schema (`benchmark` by default, or `int-widths`) in `tools/generate-binder-fixtures.py` (D11). Build the catalog fixture `int-widths-schema-only-db` from the same DDL. Verify the generator's `--check` mode accepts the unchanged corpus.
- [x] 1.2 Add the binder corpus entries of the "Integer-width corpus entries" requirement and capture them with the released `liblbug`. Compare the captures with the native facts in design.md (common types, `SERIAL` arithmetic selection P3, cast messages, aggregate types, RANGE and `UNION_EXTRACT(u, 'tag')` types). If a capture disagrees with a binder or scalar-engine delta scenario, record an I-note and stop for the maintainer before continuing.
- [x] 1.3 Add the per-width operand tables, operator and cast captures, and the `SERIAL` overflow capture to `tools/generate-expression-fixtures.py`. Regenerate, and check that the manifest records every pair. Write `fixtures/native-v49/provenance/integer-widths-native-facts.md` and check it with `tools/verify-provenance.py`.

## 2. Contract and storage

- [x] 2.1 After the maintainer has edited the `Types.java` rows and `contract.sha256` (D1, P9), update `ContractSurfaceTest`'s expectations and verify "Support today is unchanged" and "Limited contract authorization for integer widths" with `timeout 600s ./gradlew :common:test --no-daemon`.
- [x] 2.2 Build the node-scan fixture `int-widths-db` and the index fixtures (`SERIAL`, `INT16` and `UINT32` primary keys) with the released CLI, with manifest entries and coverage checks (D11). Move `SERIAL` to the `INT64` arm of `Column.pairing` (D2). Verify "Integer widths match native output", "SERIAL is a stored column", "Every packing case per width", "Integer-width fixture coverage is verified", "SERIAL primary key" and "Narrow integer primary key" with `timeout 600s ./gradlew :storage:test --no-daemon`.

## 3. Parser

- [x] 3.1 Implement D3: `CAST` parsing in both forms, removal of `UnsupportedSyntax.CAST` with code 88 retired, and the corpus entries regenerated with the parser fixture generator. Update `UnsupportedSyntaxTest` and `NativeEnumCodesTest`. Verify the parser delta scenarios with `timeout 600s ./gradlew :parser:test --no-daemon`.

## 4. Definitions, registry and binder

- [x] 4.1 Implement the D5 definitions: comparison, arithmetic and cast per width and sign, `SERIAL` descriptors, logical keying of integer descriptors, order-key normalization per width, and their extraction into `KernelBodies`. Test each definition against the `BigInteger` row oracle at extremes, plus "Companion chooses the message" and "Unsigned definitions". Show with the version pin test that existing lines are unchanged.
- [x] 4.2 Extend `RowReferenceEvaluator` with typed integer values (D7) and keep `RowReferenceEvaluatorIndependenceTest` green.
- [x] 4.3 Implement the D4 registry: integer arithmetic overloads, `CAST` and `TO_*` descriptors, SUM/AVG inputs, RANGE over the integer widths, and the `VERSION` bump. Update the registry tests.
- [x] 4.4 Implement the D4 binder:
  - `BoundValue.Integer` replacing `Int64`, with every caller;
  - integer implicit casts in `implicitCast`, and `forceCast` as the integer cast constructor;
  - the `CAST` and `TO_*` binding with type-name resolution, and folding with native overflow messages;
  - `UNION_EXTRACT(u, 'tag')`;
  - typed narrow parameters in `ParameterValues`.

  Verify every binder-delta scenario over in-memory catalogs, and `BinderOracleCorpusTest` over both schemas. Check that the benchmark binding goldens are unchanged.

## 5. Execution and generated stages

- [x] 5.1 Implement scalar execution: literal, constant and parameter forms per width (D7), comparison, arithmetic and cast evaluators through the interpreter kernels, and the extended `InterpreterKernelGenerator`. Verify the scalar-engine delta scenarios against the expression fixture, and extend `KernelCoverageTest` and the scalar differential with every integer operation over flat, unflat, sliced and null inputs.
- [x] 5.2 Implement D6: `BYTE`/`SHORT` slot types, `valueSlotType`, the emitter's 1- and 2-byte loads and stores, signedness in the cache key, and fused CASE over integer results. Verify "Narrow filter and projection", "Signedness separates cache keys", "Fused CASE regions" and "Coverage" in eager and adaptive modes, with the tier differential extended to integer widths.
- [x] 5.3 Implement D8 order keys: `OrderKeys.formOf`, `FixedWidthValues.encodeOrderKeys` with signedness, and `KeyShape.orderableLeaf`. Pin encoded bytes per width. Verify "Integer-width keys", "Encoded keys are pinned" and "Encoded order equals the reference order", and that the existing `INT64`/`DATE` byte pins are unchanged.
- [x] 5.4 Implement the D8 aggregates (SUM, unsigned AVG state, MIN/MAX dispatch) and the hash-key checks. Verify the hash-aggregate delta scenarios, "Signed and unsigned widths of one byte pattern" against native hash values, and the aggregate allocation-budget test with an `INT8` and a `UINT64` input.

## 6. Client surfaces

- [x] 6.1 Implement D9: the `QueryParameters` setters, the `ClientSession` setters with range checks, and `SERIAL` in `ArrowExport`. Verify "Integer-width setters", "Invalid setter arguments", "Width change plans again", "SERIAL as int64 without a copy" and "Unsigned extremes round-trip" (the last two with the Python test target, where pyarrow imports the export).

## 7. End to end, support claims and integration

- [x] 7.1 Run end-to-end queries over in-memory sources and the `int-widths-db` fixture, with 1 and 3 workers in interpreted, eager and adaptive modes:
  - filters, projections and arithmetic over every width;
  - an implicit-cast comparison and an explicit cast;
  - grouping, `DISTINCT` and `ORDER BY` on unsigned keys;
  - SUM/AVG/MIN/MAX per width;
  - a `SERIAL` primary-key lookup;
  - a narrow parameter;
  - an overflow failure with counters back at baseline.
- [x] 7.2 Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`. Check that the support scopes name the new types and A0 lists `SERIAL`, and update `docs/not-for-humans/architecture-map.md` if `ArchitectureMapTest` requires it. Then run, in order:
  - focused module tests;
  - `timeout 600s ./gradlew checkFormat --no-daemon`;
  - `timeout 600s ./gradlew check --no-daemon`;
  - `git diff --check`;
  - `openspec validate 121-add-integer-widths-and-unsigned --strict`.

  Record implementation decisions as I-numbered notes in design.md. Leave README, docs and git state untouched.

## Workflow follow-up

- Maintainer gate on plan findings P1–P9, including the contract edit (P9), before implementation starts.
- Archive with `/openspec-archive-change` after verification; the host commits.
