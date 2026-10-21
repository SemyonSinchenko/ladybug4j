# Proposal

## Why

The benchmark is heavy in equality and `CONTAINS` predicates over ASCII data. Converting each value to `java.lang.String` would allocate, decode UTF-8 repeatedly, and likely dominate graph and SIMD improvements. Strings must remain byte-oriented, with a mandatory ASCII-specialized path and a correct general fallback.

## What Changes

- Define native-shaped string value/views over validated UTF-8 offset/data buffers and dictionary entries. A view is `(buffer lease, byte offset, byte length, encoding facts)` and does not own or decode bytes.
- Encode query literals once into immutable UTF-8 constant-pool bytes. Generated source never embeds user text.
- Track `ASCII`, `VALID_UTF8_NON_ASCII`, and `UNKNOWN` facts per constant/dictionary entry/chunk where cheap. Confirm ASCII using `ByteVector` high-bit tests over blocks plus a scalar tail.
- Implement scalar byte-oracle kernels for case-sensitive equality, inequality, length, hashing, `CONTAINS`, null handling, and result decoding. Define behavior against native Ladybug fixtures for invalid UTF-8, empty needles, and Unicode; reject malformed storage where native requires valid strings.
- Implement Vector API ASCII equality using block XOR/compare and masked tails. Implement ASCII `CONTAINS` using vector candidate-byte detection followed by bounded byte verification, with specialized one-byte and short-needle paths. Never read beyond the validated slice.
- Implement dictionary-aware evaluation: compare/filter dictionary values once and map result IDs when encoding/lifetime permits. Do not materialize repeated strings.
- For non-ASCII valid UTF-8, use byte equality/substring where semantics are equivalent; route code-point/collation/case operations to an explicit scalar placeholder/fallback. Java `String` creation is allowed only at parser constants requiring semantic conversion, errors, API rows, and TUI rendering.
- Integrate selection, validity, cancellation, dense bitmap SIMD, and sparse indexed scalar dispatch. Record ASCII/vector/scalar rows and bytes examined.
- Add randomized differential tests against native Ladybug and the scalar oracle for ASCII/non-ASCII, nulls, empty/long strings, multibyte boundaries, dictionary/plain data, slices, tails, and adversarial repeated-prefix needles.
- Add focused JMH only if needed to choose the `CONTAINS` algorithm or density thresholds; JMH is not otherwise a deliverable.

Acceptance requires every benchmark string predicate to execute correctly without per-row Java `String` allocation and requires both scalar and SIMD ASCII paths to pass differential tests. Performance does not gate correctness acceptance. The runtime enables SIMD only under a checked-in policy tied to the baseline machine and benchmark matrix (input lengths, selection/null density, warmup and sample count); the policy must define a minimum median improvement margin and otherwise select scalar while reporting the reason.

## Capabilities

### New Capabilities
- `function/byte-strings`: UTF-8 byte-view string semantics with dictionary reuse, ASCII detection, and manual SIMD equality/contains fast paths.

### Modified Capabilities
- `common/vector-memory`: add UTF-8 row-range access for kernel callers without per-row segment materialization.

## Impact

Adds string physical views, scalar/vector kernels, constants, telemetry, and a read-only `ValueVector.utf8Offset` accessor used by scans, expression execution, indexes, generated stages, and result rendering.
