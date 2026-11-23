# Tasks

## 1. Open questions and native captures

- [x] 1.1 Settle design "Open Questions" 1-4 against the maintainer's decisions, recording which are closed by a decision and which are taken for the maintainer's review. Verify with `openspec validate 144-add-interval-type --strict`.
- [x] 1.2 Extend `tools/lbug_capi.py` with `lbug_prepared_statement_bind_interval` and `lbug_value_get_interval`, and add an INTERVAL schema to `tools/lbug_oracle.py`. Verify by binding and reading back one value through the released `liblbug` of `v0.22.1`, with the asset URL and SHA-256 in the manifest.
- [x] 1.4 Add `interval-*` records to `tools/generate-expression-fixtures.py`: comparisons, each operator and sign, month clamps, text, and `*-beyond-native` records. Inputs on which native crashes (`/ 0`, `micros` overflow) never reach the oracle; state their expected errors by hand. Verify that the generator reproduces the committed output twice.
- [x] 1.5 Build the node-scan fixture `interval-db` with the released CLI: node and relationship properties, nulls, field extremes, equal values of different spelling, nested shapes. Record codec, width, raw values and native text in the manifest. Verify that every value-bearing segment is `UNCOMPRESSED` with width 16.
- [x] 1.6 Add `fixtures/native-v49/provenance/interval-native-facts.md` with the verified native facts of the design's table and their source lines at the tag. Verify each cited line against the `ladybug/` checkout at `v0.22.1`.

## 2. Values, math and text (no support gate opens)

- [x] 2.1 Add the allocation-free `IntervalMath` (`common.types`): word packing, field accessors, `keyDays`, `keyMicro`, compare, canonical spelling, checked add, subtract, multiply, divide, and the date and timestamp steps. Verify with unit tests against `BigInteger` and `LocalDate` references over field extremes and seeded values, including exact negation, the 128-bit division intermediate, and every sign combination.
- [x] 2.2 Add `IntervalText` (parser and formatter, native ports, safe at `Long.MIN_VALUE`). Verify against the expression fixture's text and error records.
- [x] 2.3 Add the INTERVAL vector layout and copy reason (`VectorLayout`, `NestedArrowVectors`, `CopyReason`, `MemoryMetrics`, the exhaustive switch in `MorselTracker`). Verify with the "Interval values are 16 native bytes" scenarios and `ContractSurfaceTest`.

## 3. Definitions, kernels and the oracle

- [x] 3.1 Add `IntervalDefinitions`: comparisons, `Low`/`High` pairs with failure companions for every operator, hash and order-key normalization. Verify with the kernel-emitter scenarios, including a failure only in `months`, and with the extractor rules.
- [x] 3.2 Extend the generated interpreter, `KernelDescriptor.wideOutput`, and the descriptor table, with `DATE - DATE` and `TIMESTAMP - TIMESTAMP` as their own implementations. Verify with `KernelDescriptorsTest` that neither resolves to integer `SUBTRACT`. `KernelDescriptorsTest`'s check that every descriptor has an implemented overload stays red from here until task 7.3 registers them; it is not relaxed, and it must pass at 7.3.
- [x] 3.3 Add the INTERVAL element and key kernels of `IN`, `LIST_CONTAINS`, `LIST_POSITION` and `MAP_EXTRACT` (subject to 1.1). Verify that an INTERVAL argument no longer reaches the `(list, ANY)` position descriptor and that the "Interval membership" and "Interval map key" scenarios hold.
- [x] 3.4 Extend `RowReferenceEvaluator` with an independent implementation over `BigInteger` and `LocalDate`, and add seeded interval values to `RandomBatch`. Verify with `RowReferenceEvaluatorIndependenceTest`.
- [x] 3.5 Extend the code generator: word arguments, `wide()`, slots, output layouts, verifying-stage comparison of raw words, and the CASE fallback reason. Verify with `KernelCoverageTest` and the generated-versus-interpreted scenarios on flat, unflat, sliced and selected inputs.

## 4. Keys, grouping and order

- [x] 4.1 Add `KeyType.INTERVAL` through `KeyShape`, `KeyHashing`, `HashDefinitions`, `VectorHashFunctions`, `VectorKeyEquality`, `KeyEquality` and `NestedValues`, keeping the words fast path closed. Verify with the hash-table scenarios and pin new dispatch sites in `PerTypeDispatchSitesTest`.
- [x] 4.2 Add the canonical rewrite on append for top-level keys and for INTERVAL leaves of nested keys (design D2), leaving join keys raw. Verify with the "Canonical interval group keys" and "Join keys keep their spelling" scenarios, in every input order and with 1 and 4 workers.
- [x] 4.3 Add INTERVAL state to `MIN` and `MAX`, with the canonical result, the DISTINCT forms and the merge. Verify with the hash-aggregate scenarios and a steady-state allocation-budget test tagged `allocation`.
- [x] 4.4 Add the normalized order key in `FixedWidthValues`, `OrderKeyDefinitions` and `OrderKeys`. Verify with `OrderKeysGoldenTest`, adjacent equal values, raw spelling in the output, and agreement with top-k.

## 5. Storage and catalog

- [x] 5.0 **Contract flip, here and only here, after groups 2-4, so that storage and export are verified through their real paths without test-only support hooks.** Change the INTERVAL row in `Types.java` to `TypeSupport.QUERY` with since `"144"` and regenerate `contract.sha256`; this is the one approved contract edit. Keep `DURATION_MICRO`. In the same step, move the unsupported-type examples to `UUID` or `JSON` (design D9) and update `TypesTest`. Verify with `ContractSurfaceTest`, `TypesTest` and "Limited contract authorization for INTERVAL". Tests that need the binder, registry or export work of groups 5-7 may stay red until those tasks; every one must pass at 9.3, and none is relaxed. The support matrix is regenerated whenever its committed-output test needs it, and 9.1 checks the final delta.
- [x] 5.1 Add the `Column` pairing for INTERVAL (value-bearing segments uncompressed only, an empty nested child as a zero-value `CONSTANT` segment, no statistics read) and the in-memory test sources. Add a small native fixture with all-empty nested INTERVAL children. Verify with the node-scan and CSR scenarios over the fixtures, mutated-codec refusals, and "No zone-map skip".

## 6. Arrow conversion

- [x] 6.1 Add the `tin` mapping and the top-level conversion to `ArrowExport`: visible values only, no per-row object, and buffer release on failure. Verify on internally constructed results with the "Interval conversion is counted", "Interval export range" and allocation scenarios.
- [x] 6.2 Add the nested conversion: replace only INTERVAL leaf value buffers, and report nested interval copies in `SupportMatrix`. Verify buffer identity of the other nodes, including NODE, REL and path values, and an overflow below a null parent.
- [x] 6.3 Verify ownership: release in reverse order, from foreign threads, by GC, during cancellation, and with an overflow in a later batch, with all counters back at baseline.

## 7. Activation

- [x] 7.1 After the flip and together with 7.2 and 7.3, because the corpus test binds every entry: Add the binder corpus entries of "Interval corpus entries" and capture them with `liblbug`: literals, casts, overloads, aggregates, parameters. Use `beyond-native` with `native-failure: defect` or `binder-error` (design D10). Re-intend `p.birthday - p.birthday` (`corpus.yaml:1989`). Verify by regenerating with `tools/generate-binder-fixtures.py` and diffing that only the interval entries and that entry change. Add the catalog fixture `interval-types-schema-only-db` with its `BinderFixtures.snapshotFor` arm, and update `BooleanArithmeticCaseBindingTest`'s pin of `p.birthday - p.birthday`, which this change re-intends.
- [x] 7.2 Implement the binder: `IntervalValue` through every exhaustive switch, `interval`/`duration` folding, constant casts, STRING-constant comparison, `parseInterval`, and the rejection of other casts. Verify with the binder corpus and the query-binding scenarios.
- [x] 7.3 Implement the registry: `TO_INTERVAL` with its aliases, the implemented `+`, `-`, `/` overloads, `*` after native's overloads, and the `VERSION` bump. Verify that `NULL * 2` stays `INT64`, `DATE ± INT64` stays unsupported, and `SUM`, `AVG` and negation keep native's errors.
- [x] 7.4 Add `IntervalValue` to expression mapping, constant evaluation, boolean folding, and the zone-map and estimator exclusions. Verify with the optimizer scenarios and end-to-end tiers for every operator.
- [x] 7.5 Edit `AGENTS.md:184` (approved by the maintainer, design D7), replacing only the sentence `Export must not copy fixed-width or offsets+data buffers.` with `Export must not copy fixed-width or offsets+data buffers, except the counted conversion of INTERVAL values, at the top level and in nested leaves, to Arrow month_day_nano.` Verify with `git diff AGENTS.md` that one sentence changed.
- [x] 7.6 Add the parameter paths: `QueryParameters.withInterval`, `ClientSession.setIntervalParameter`, and benchmark `ResultComparator` and `ResultChecksum` arms. Verify with the client-session scenarios and with the committed INTERVAL checksum vector no longer being skipped.

## 8. Python

- [x] 8.1 Add the `interval` bridge kind, the `datetime.timedelta` mapping, native text in `python_values` for top-level and nested values, and the TUI cell text. Verify with `python/tests/test_output.py` cases against the native text.
- [x] 8.2 Add the bridge stress tests for top-level and nested INTERVAL results: release order, foreign threads, GC-driven release, exit with live arrays, and cancellation, plus an export range failure. Verify that the live-export count returns to baseline with fixed seeds and bounded timeouts.

## 9. Delivery gates

- [x] 9.1 Regenerate `support-matrix.json` and `build-manifest.json` with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`. Verify that the matrix delta is the proposal's and that no other entry changes.
- [x] 9.2 Run `timeout 600s ./gradlew checkFormat --no-daemon` and verify it passes.
- [x] 9.3 Run `timeout 2400s ./gradlew check --no-daemon --continue` and verify that the only failure not caused by a known flaky test is `:checkDatasetManifest`, which already fails on the committed tree because of the LSQB LICENSE and NOTICE pins and is unrelated to this change.
- [x] 9.4 Run `git diff --check` and `openspec validate 144-add-interval-type --strict`, and verify that both pass.
