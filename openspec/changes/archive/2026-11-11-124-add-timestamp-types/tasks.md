# Tasks

## 1. Native captures first

- [x] 1.1 Extend `tools/lbug_capi.py` with `lbug_prepared_statement_bind_timestamp`, `_timestamp_ns`, `_timestamp_ms`, `_timestamp_sec` and `_timestamp_tz`, the matching `lbug_value_get_timestamp*` getters and `lbug_value_to_string`. Add the binder corpus schema `temporal-types` to `tools/generate-binder-fixtures.py` (DDL in `tools/lbug_oracle.py`), with `DATE` and each timestamp type, and build the catalog fixture `temporal-types-schema-only-db` from the same DDL (D11). Verify that the generator's `--check` mode accepts the unchanged corpus.
- [x] 1.2 Add the binder corpus entries of the "Timestamp corpus entries" requirement and capture them with the released `liblbug`. Re-intend the existing unsupported timestamp entries (`corpus.yaml:571, 898, 1056-1071, 1198-1209`) to their native captures. Compare the captures with the design's native facts: type names (`TIMESTAMP_S`), each parser branch and offset rule (P3), common types (P9), cast folding and overflow messages, the numeric-cast error, `MIN`/`MAX`/`COUNT` result types, the `SUM`/`AVG` errors, and typed parameters. Record each contradiction of a delta scenario as an I-note in design.md and stop for the maintainer before changing the delta.
- [x] 1.3 Add the temporal operand tables (one column per type of `DATE` and the five timestamp types) and the comparison and cast captures (raw value, native text or error text) to `tools/generate-expression-fixtures.py`. Include values before the epoch with remainders below each unit (P5), each unit's `INT64` limits, a `TIMESTAMP_NS` pair equal after truncation (P9), and a `DATE` beyond the `TIMESTAMP` range built natively with `DATE + INT64`, with the `beyond-native` intent and native's wrapped value (P6). Capture native text for every value, including years ≤ 0 and extreme MS and SEC values whose text throws (P7). Regenerate, and check that the manifest records every pair. Write `fixtures/native-v49/provenance/timestamp-native-facts.md` with the verified native facts and their source locations.

## 2. Contract, text library and storage

- [x] 2.1 After the maintainer has edited the five `Types.java` rows and `contract.sha256` (D1, P2):
  - update `ContractSurfaceTest`, `TypesTest` and the other tests that pin the timestamp rows;
  - move every spec-backed and test-backed "unsupported type" example from TIMESTAMP to `UUID`, and the unmapped-export examples (`ReadOnlyApiTest:410-425`, `ClientSessionTest:1077-1088`) to `UINT128` (P11), adding a `UUID` property to an in-memory catalog where a fixture has none;
  - inventory every support-gated site, type switch and logical-ID list into `.agents-memory/124/`, and review each gate that the `QUERY` level opens.

  Verify "Limited contract authorization for timestamps", "Support today is unchanged", "Timestamp leaves in nested shapes", "Timestamp property fields", the architecture delta's "Binder rejects a type the table does not mark QUERY", and that every moved test still passes, with `timeout 600s ./gradlew :common:test :main:test --no-daemon` (the architecture tests live in `main`).
- [x] 2.2 Implement `TimestampText` next to `DateParser` (D2): the parser with the offset flag, the formatter, and the unit conversions with native's rounding and checked multiplications. Test it against the expression fixture's text and raw values, every grammar branch and error of the binder captures, and an independent reference over seeded values. Show that `DateParserTest` is unchanged and `DateParser.SEMANTICS_VERSION` did not move. Add an allocation-budget test for steady-state formatting into a reused buffer and for parsing from a `MemorySegment`. Verify the vector-memory delta scenarios with the same tests.
- [x] 2.3 Build the node-scan fixture `temporal-db` with the released CLI (D11), including the relationship table, the TIMESTAMP primary-key table and the chunks for the window skip. Add the manifest entries (segment codec, width, offset, raw values, native text, the `ORDER BY` capture) and the "Timestamp fixture coverage is verified" check in `tools/generate-node-scan-fixtures.py`. Verify with the generator's `--check` mode.
- [x] 2.4 Implement D3: timestamp pairings in `Column.pairing`, and the zone-map comparison of timestamp statistics. Flip the `csr-scan-db` coverage case `timestamp-placeholder` to a decoding case. Verify every scenario of the node-scan, CSR and catalog deltas with `timeout 600s ./gradlew :storage:test :catalog:test --no-daemon`. Extend the scan allocation-budget test with a bit-packed `TIMESTAMP_NS` segment.

## 3. Definitions, registry and binder

- [x] 3.1 Implement the D5 cast definitions in `TimestampDefinitions`, with failure companions, and their extraction into `KernelBodies`. Test each definition against the expression fixture and against `BigInteger` references at the extremes, including the kernel-emitter delta's "Timestamp conversion companion" and "No timestamp-specific comparison body". Show with the version pin test that existing lines are unchanged.
- [x] 3.2 Extend `RowReferenceEvaluator` with timestamp constants, comparisons and casts (D7), and keep `RowReferenceEvaluatorIndependenceTest` green.
- [x] 3.3 Implement the registry: `TIMESTAMP(STRING)` as a cast function, the timestamp casts in the cast table, and the `VERSION` bump. Check that the comparison, `COUNT` and `MIN`/`MAX` overloads opened by the `QUERY` gate have native's result types, and that `SUM`/`AVG` stay unbound. Update `FunctionRegistryTest` and the registry pin.
- [x] 3.4 Implement the D4 binder:
  - `BoundValue.TimestampValue` with every exhaustive switch, and `IntegerValue` rejecting timestamp IDs;
  - string-constant folding for `TIMESTAMP(…)`, `CAST(… AS T)` and comparisons with a STRING constant, with native's offset rule per type;
  - timestamp orderable leaves in `KeyShape`, so `<` and `>` bind;
  - explicit casts and their folding, and the numeric-cast error;
  - timestamp parameters in `ParameterValues`.

  Verify every binder-delta scenario over in-memory catalogs, and `BinderOracleCorpusTest` over the `benchmark`, `int-widths`, `float-types`, `exact-types` and `temporal-types` schemas. Check that the benchmark binding goldens change only in their registry version line and in the bindings that used to fail on `creationDate`.

## 4. Execution, keys and optimizer

- [x] 4.1 Implement scalar execution: literal, constant and parameter forms (D7), the comparison and cast evaluators through the interpreter kernels, and the extended `InterpreterKernelGenerator`. Verify the scalar-engine delta scenarios against the expression fixture. Extend `KernelCoverageTest` and the scalar differential with every timestamp operation over flat, unflat, sliced and null inputs. Extend the expression allocation-budget test with a timestamp cast.
- [x] 4.2 Implement D6: inlined cast definitions in fused stages and timestamp constant slots. Verify the query-specific-simd delta scenarios in eager and adaptive modes, with the tier differential extended to the temporal types ("Timestamp tier differential").
- [x] 4.3 Implement the D8 keys and aggregates: `OrderKeys.formOf`, `FixedWidthValues.encodeOrderKeys`, `NestedValues.compareLeaves` and the key schemas for timestamp keys, and `MIN`/`MAX` keeping the input's logical type. Verify "Timestamp keys" against the fixture's `ORDER BY` capture, "Timestamp keys encode as INT64", "Encoded keys are pinned", "Timestamp hash values", "Timestamp key equality", "Timestamp group keys" and "Timestamp ordering". Show that the existing byte pins are unchanged.
- [x] 4.4 Implement D9: timestamp column predicates in `PhysicalMapper.columnPredicate`, and the timestamp arm of `CardinalityEstimator.literalToDouble` with no estimate. Verify the optimizer delta scenarios and the node-scan delta's "Timestamp window skip", and show that the optimizer goldens are unchanged.

## 5. Client surfaces

- [x] 5.1 Implement D10 in Java:
  - the `QueryParameters` timestamp setters with their precision and range checks;
  - `ClientSession.setTimestampParameter` and the `CLIENT_PARAMETER_TYPES` text;
  - the `ArrowExport` mappings, zero-copy;
  - `ResultStreamReader`/`ResultBatch` read-back;
  - `NativeValueText` and `ResultComparator.render` through `TimestampText`, with the P7 message.

  Verify the arrow-export and client-session delta scenarios with `timeout 600s ./gradlew :main:test --no-daemon`.
- [x] 5.2 Implement D10 in Python: `datetime` mapping in `connection.py` and the `timestamp` kind in `_bridge.py`, and native timestamp text from the integer value in `_values.py` and `tui/grid.py`. Verify the python embedding and cli delta scenarios, and the TUI node cells, through the Makefile target with `JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`, including the bridge stress tests for exports holding timestamp buffers.

## 6. End to end, support claims and integration

- [x] 6.1 Run end-to-end queries over in-memory sources and the `temporal-db` fixture, with 1 and 3 workers, in interpreted, eager and adaptive modes:
  - scans of every timestamp type in node and relationship properties;
  - `timestamp('…')` windows on a relationship property, with the zone-map skip;
  - mixed `DATE`/`TIMESTAMP`/`TIMESTAMP_NS` comparisons;
  - explicit casts with a failing cast and counters back at baseline;
  - grouping, `DISTINCT` and `ORDER BY` on timestamp keys;
  - `MIN`/`MAX`/`COUNT` over every timestamp type;
  - a TIMESTAMP primary-key filter planned as `SCAN`;
  - `MATCH (p:Person) RETURN p` over the benchmark-shaped catalog;
  - timestamp parameters of every type.
- [x] 6.2 Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`. Check that the type rows, the function scopes, the parameter scopes and the A0 export entry name the timestamp types. Update `docs/not-for-humans/architecture-map.md` if `ArchitectureMapTest` requires it, and the semantic-fixture reader list if the new definition tests read the expression fixture. Then run:
  - focused module tests;
  - `timeout 600s ./gradlew checkFormat --no-daemon`;
  - `timeout 600s ./gradlew check --no-daemon`;
  - `git diff --check`;
  - `openspec validate 124-add-timestamp-types --strict`.

  Record implementation decisions as I-numbered notes in design.md. Leave README, docs and git state untouched.

## Workflow follow-up

- Maintainer gate on plan findings P1–P13 before implementation starts, in particular the contract edit (P2), string-constant folding (P3), zone-map hints (P4) and the parameter mapping (P8).
- Archive with `/openspec-archive-change` after verification; the host commits.
