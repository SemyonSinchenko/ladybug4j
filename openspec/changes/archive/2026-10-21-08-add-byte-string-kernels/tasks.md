# Tasks

## 1. Views, constants, and encoding facts

- [x] 1.1 Add `function.string` types `ByteStringView` and `StringEncodingFact` over retained leases (offset, length, fact) with bounds re-checking against the backing segment; verify unit tests cover interior slices, empty values, closed-lease access failing deterministically, and null operands reading no bytes.
- [x] 1.2 Add `Utf8Constant` and the shared constant pool: one immutable encoding per distinct literal carrying bytes, length, encoding fact, and the precomputed native hash; verify repeated encoding returns the same object and precomputed hashes match oracle-captured values for ASCII, multibyte, and empty literals.
- [x] 1.3 Implement the ASCII confirmation fact: vectorized high-bit block test plus scalar tail, computed per constant at encode time and per dictionary entry/chunk at first use with memoization, `UNKNOWN` by default; verify ASCII, multibyte, and high-bit-tail cases and that `UNKNOWN` facts never dispatch to the ASCII fast path.

## 2. Scalar byte-oracle kernels

- [x] 2.1 Implement scalar equality, inequality, and byte-length kernels with native prefix-short-circuit byte semantics and null handling; verify byte-exact agreement against captured native oracle outputs for ASCII, multibyte, empty, and long values, and against committed pure-JVM byte cases for invalid UTF-8.
- [x] 2.2 Implement the scalar `CONTAINS` kernel with native `Find` semantics (empty needle not contained, over-length needle not, boolean position mapping); verify against oracle outputs including boundary needles and empty haystacks.
- [x] 2.3 Implement the scalar string-hash kernel as a faithful port of the native block scheme (8-byte little-endian blocks, `combineHashScalar`, zero-extended partial tail, `NULL_HASH` for null); verify strings of 0-25 bytes plus long strings against captured oracle hashes and property-test block/tail invariants.

## 3. Vector ASCII kernels

- [x] 3.1 Implement vector ASCII equality in `AsciiVectorKernels`: length check, block compare with the preferred machine species, masked in-range tails, per-row booleans over borrowed views; verify differential agreement with the scalar oracle across dense, null-bearing, empty-value, sliced, misaligned, and mid-block-tail morsels, plus in-bounds access assertions.
- [x] 3.2 Implement vector ASCII `CONTAINS`: vectorized candidate-byte detection with bounded in-slice verification, one-byte and short-needle specializations, scalar dispatch for longer needles; verify differential agreement with the scalar oracle including adversarial repeated-prefix needles and matches starting in the final partial block, plus in-bounds access assertions.

## 4. Dictionary-aware evaluation

- [x] 4.1 Implement `DictionaryStringFilter` over the generic entry contract (entry count, entry byte views, per-entry null markers, per-row dictionary index): evaluate the predicate once per distinct entry, map results through the index to row outputs, short-circuit null entries, and fall back to per-row scalar evaluation with a recorded counter when entry bytes cannot stay readable; verify the comparisons-avoided counter, result equality against per-row scalar evaluation, null entries, and the fallback path.

## 5. Selection, metrics, and dispatch policy

- [x] 5.1 Integrate kernels with the stage-05 selection and validity model: dense `ALL`/`BITMASK` selections may take vector paths, `INDEXED` selections dispatch scalar per row, null validity yields null outputs, and kernel entries are bounded per morsel for caller-side cancellation; verify selection-form equivalence on values, validity, order, and error behavior, and that cancellation between morsels publishes no partial output.
- [x] 5.2 Add `StringKernelMetrics` recording rows by path (vector/scalar), bytes examined, comparisons avoided, and fallbacks; verify two identical evaluations report identical counters and the recorded path matches the policy decision.
- [x] 5.3 Add `StringKernelPolicy` as checked-in machine facts plus a benchmark-matrix dispatch table with recorded margins and a conservative default; verify deterministic decisions per shape, scalar fallback with a reported reason, and that a scalar-everywhere policy still passes all correctness tests; add a focused JMH or micro-harness only if choosing the `CONTAINS` candidate strategy or density thresholds requires it, and record its scope in the change.
- [x] 5.4 Bind the UTF-8 column data buffer once per morsel and pass per-row offsets and lengths through `ValueVector.utf8Offset`/`utf8Length`; keep masked vector loads bounded by the exact row range; verify exact-slice, sliced, and misaligned inputs and record that no per-row buffer view is created.

## 6. Differential coverage, fixtures, and gates

- [x] 6.1 Add the seeded randomized differential harness comparing scalar, vector, and dictionary paths against each other and captured native oracle outputs across ASCII/non-ASCII data, nulls, empty and long strings, multibyte boundaries, dictionary and plain data, slices, tails, and adversarial repeated-prefix needles; verify failing seeds reproduce deterministically.
- [x] 6.2 Extend the fixture generator and manifest with the string-kernel fixture database (multibyte values, page-crossing dictionaries, adversarial haystacks) and captured oracle query outputs with hashes, plus pure-JVM fixtures for invalid-byte sequences the oracle cannot ingest; add a coverage-checklist test that fails when a required case is missing.
- [x] 6.3 Flip the `function` string-kernel support entries to `IMPLEMENTED` with explicit scope and keep case/collation/code-point operations and `FunctionDescriptor` as stable placeholders; regenerate `support-matrix.json` and `build-manifest.json`; verify placeholder paths fail with the stable diagnostic, then run `timeout 300s ./gradlew checkFormat --no-daemon` and `timeout 300s ./gradlew check --no-daemon` and confirm `git status --porcelain` leaves no stage files untracked.

## Workflow follow-up

- Archive the change after the project's review requirements are satisfied.
- Verify the archived result.
