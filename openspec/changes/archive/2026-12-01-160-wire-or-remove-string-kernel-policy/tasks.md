# Tasks

## 1. Port the retained scenarios first (design D6)

- [x] 1.1 Map each `StringMorselKernelsTest`, `StringDifferentialHarnessTest` and `StringKernelAllocationBudgetTest` case to a retained `function/byte-strings` scenario or to a removed requirement (scratch table in `.agents-memory/160/`). Verify: every retained scenario of "Position-preserving string projections", "Selection-refining string predicates", "Explicit counted compaction", "Columnar string kernel inputs" and "String kernel selection and cancellation" names an existing test over the query-path kernels or a test to add in 1.2.
- [x] 1.2 Add the missing `expression` tests over the build-time `EqualsStringKernel`, `NotEqualsStringKernel` and `ContainsStringKernel`: a sparse `BITMASK` projection at rows 3, 700 and 2,047; `INDEXED` and `BITMASK` filters refined in place; all-null and empty selections; sliced input; selection-form equivalence; no `COMPACT` count. Verify: `timeout 600s ./gradlew :expression:test --no-daemon` passes. If a retained scenario fails on the query-path kernels, stop and escalate to the maintainer before going on.

## 2. Remove the policy, morsel and vector kernels (design D1, D2)

- [x] 2.1 Give `VectorHashFunctions` its own `MachineFacts` record and architecture normalization (D5), and update `VectorIdHashTest`. Verify: `timeout 600s ./gradlew :function:test --tests '*VectorIdHash*' --tests '*VectorHashFunctions*' --no-daemon` passes with unchanged expectations.
- [x] 2.2 Delete `StringKernelPolicy`, `StringMorselKernels`, `AsciiVectorKernels`, `TestStringPolicies`, `StringKernelPolicyTest`, `StringMorselKernelsTest`, `StringKernelBenchmark`, and the policy, vector and dispatch cases of `DictionaryAndPolicyTest`, `StringDifferentialHarnessTest` and `StringKernelAllocationBudgetTest`. Rename `DictionaryAndPolicyTest` to `DictionaryStringFilterTest`. Verify: `timeout 600s ./gradlew :function:test :function:jmhClasses --no-daemon` passes, and `grep -rn 'StringKernelPolicy\|StringMorselKernels\|AsciiVectorKernels' --include=*.java .` outside `ladybug/` finds nothing.
- [x] 2.3 Narrow `StringKernelMetrics` to rows, bytes examined, comparisons avoided and fallbacks with their reason (D4); update `DictionaryStringFilter` and `StringKernels` callers. Verify: the dictionary tests and a new "Counters name no string path" test pass in `:function:test`.
- [x] 2.4 Remove the `FunctionContracts` entries of the deleted classes; remove the `AsciiVectorKernels` and `StringMorselKernels` entries of `HotMethodSizeArchitectureTest`, the `AsciiVectorKernels.java` entry of `KernelCoverageTest.PINNED_VECTOR_API_SOURCES`, and the `StringMorselKernels` line of `RowReferenceEvaluatorIndependenceTest`. Verify: `timeout 600s ./gradlew :main:test --tests '*HotMethodSize*' :codegen:test --tests '*KernelCoverage*' :processor:test --tests '*RowReferenceEvaluatorIndependence*' --no-daemon` passes.
- [x] 2.5 Drop the `string-kernels` phase and the `StringKernelBenchmark` JMH pattern from `benchmark/harness/remote/rebaseline.py` and `checkpoint4.py`. Verify: `python3 -I -m py_compile` on both files succeeds, and `grep -n 'string-kernels\|StringKernelBenchmark'` on them finds nothing.
- [x] 2.6 Remove the "ASCII string `EQUALS` and `CONTAINS`" record from `docs/not-for-humans/kernel-decisions.md`. Verify: the file names no removed class.

## 3. Remove the encoding facts (design D3)

- [x] 3.1 Delete `StringEncodingFact`; drop `Utf8Constant.encodingFact()` and its confirmation, `ByteStringView`'s fact field, its `retain` overload with a fact, `confirmEncoding()` and `acceptConfirmedEncoding()`, and `DictionaryStringFilter.EncodingFacts` with its `evaluate` overload. Update `ByteStringViewAndConstantTest`, `DictionaryStringFilterTest` and the `BinderScenarioTest` Unicode-constant assertion to check bytes and native hash only. Verify: `timeout 600s ./gradlew :function:test :binder:test :main:test --tests '*BinderScenario*' --no-daemon` passes, and `grep -rn StringEncodingFact --include=*.java .` outside `ladybug/` finds nothing.

## 4. Stale prose and generated manifests (design D2)

- [x] 4.1 Remove "string-path rows" from `ProcessorContracts`' `QueryProfile` scope and "string paths" from the `PreparedStatement.explainCodegen` Javadoc. Verify: `grep -rn -i 'string-path\|string paths'` over `*/src/main` finds nothing.
- [x] 4.2 Regenerate `support-matrix.json` and `build-manifest.json`. Verify: their diff only drops `LBJ-function-ascii-vector-kernels`, `LBJ-function-string-kernel-policy`, `LBJ-function-string-morsel-kernels` and `LBJ-function-string-encoding-fact`, narrows the string-kernel-metrics scope, and drops the "string-path rows" text.

## 5. Integration gates

- [x] 5.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 900s ./gradlew check --no-daemon` and `git diff --check`. Verify: all pass, with any known flaky test rerun alone and compared with HEAD before it is blamed on the change.
- [x] 5.2 Run `timeout 120s openspec validate 160-wire-or-remove-string-kernel-policy --strict`. Verify: the change is valid.

## Workflow follow-up

- Archive the change, syncing the three spec deltas. Edit the `function/byte-strings` main spec's Purpose by hand to drop the SIMD fast paths and the policy (design D7).
- Report to the maintainer the two unnumbered follow-ups in the design's Open Questions: word-wise string definitions, and the unused `DictionaryStringFilter`.
- Commits are made from the host. Before reporting done, confirm `git status --porcelain` lists every new and deleted file of the change.
