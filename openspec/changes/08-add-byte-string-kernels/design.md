# Design

## Context

Stages 01-07 deliver the pinned toolchain, F0/W0 inspection, the execution memory model
(`common`: `ValueVector` with UTF-8 auxiliary buffers, `DataChunk`, selection forms,
Arrow-polarity validity, lease/owner scopes, copy accounting), catalog/metadata decoding, and
morsel-driven node-column scans whose dictionary string columns decode into byte-oriented views
(`storage.SerializedValueVector`) with validated monotonic offsets and per-scan metrics. The
`function` module holds only stage-02 contracts (`FunctionKind` implemented;
`FunctionDescriptor`, `ArbitraryUserFunctions`, `ExtensionFunctions` placeholders for stage 12).
The `ladybug4j.incubator-vector` convention plugin exists, and the spike proved Vector API and
Janino on the pinned JDK 25. See `proposal.md` for motivation and
`specs/function/byte-strings/spec.md` for behavior.

Workload facts: the 30-query benchmark uses case-sensitive string equality against quoted ASCII
literals and nine `CONTAINS` predicates (`q02,q05,q06,q08,q16,q19,q20,q29`); all workload
literals observed today are ASCII.

Native facts confirmed against `git show v0.21.1:` during planning (implementation must
re-verify the same way; the `ladybug/` working tree is on a newer commit):

- `string_t` is byte-oriented: `uint32 len`, 4-byte prefix, 8-byte inline/overflow union.
  Equality (`operator==`) is length, then prefix, then full-buffer `memcmp`. Ordering
  (`operator>`) is byte lexicographic with a length tie-break. No code-point normalization
  anywhere in comparison paths.
- `CONTAINS` is `Contains` -> `Find` (`find_function.h`, DuckDB-derived): raw byte substring
  search returning a 1-based position mapped to boolean. Although `Find::operation` first assigns
  position 1 for an empty needle, its unconditional final statement calls `Find::find` and
  overwrites that value. `find` reads `needle[0]`; the released v0.21.1 oracle consistently returns
  position 0 for empty needles on the target platform. The fixture-pinned boolean contract is
  therefore: empty needle false, over-length needle false, otherwise raw byte search. This
  source/oracle discrepancy is resolved in favor of the pinned released oracle and recorded here.
- String hash (`hash_functions.h`): per 8-byte little-endian block `murmurhash64`, combined in
  order with `combineHashScalar(a, b) = (a * 0xbf58476d1ce4e5b9) ^ b`; the trailing partial
  block is zero-extended into the low bytes and combined last; null hashes to
  `NULL_HASH = UINT64_MAX`. The scheme is defined over raw bytes, so it applies unchanged to
  invalid UTF-8.

## Goals / Non-Goals

**Goals:**

- Byte-exact string kernels as the semantic oracle for every later string consumer (scalar
  engine, physical operators, indexes, generated stages), with allocation-free evaluation over
  borrowed views.
- Mandatory ASCII-specialized vector paths for equality and containment, bounded and
  differential-tested against the scalar oracle.
- Dictionary-aware evaluation that pays per distinct value, not per row.
- A checked-in dispatch policy so SIMD enablement is a recorded, reproducible decision rather
  than an accident of JIT behavior.

**Non-Goals:**

- No binder/catalog function wiring: `FunctionDescriptor` stays a placeholder until stage 12.
- No regex, case-changing, collation, or code-point-indexed operations.
- No generated-stage templates or constant-slot codegen plumbing (stage 17 consumes the
  constants and kernels delivered here).
- No JMH deliverable; a focused harness is added only if a policy decision requires it.
- No storage changes beyond publishing what the kernels need from the stage-07 scan outputs.
- No writes, no new durable formats, no native mutation.

## Decisions

### D1: Home and shape in `function`

The kernels live in the `function` subproject under package `function.string`, mirroring the
native `function/string` layer. Small concrete types: `ByteStringView` (retained lease plus
offset, length, encoding fact), `StringEncodingFact` (`ASCII`, `VALID_UTF8_NON_ASCII`,
`UNKNOWN`), `Utf8Constant` (immutable literal encoding with precomputed hash and fact),
`StringKernels` (scalar byte oracle: equals, contains, hash, length), `AsciiVectorKernels`
(Vector API equality/containment), `DictionaryStringFilter` (per-entry evaluation plus index
mapping), `StringKernelMetrics`, and `StringKernelPolicy`. Kernel entry points take
`(MemorySegment, offset, length)` primitives so any view or constant can call them without a
type hierarchy. The change adds one read-only `common` accessor, `ValueVector.utf8Offset`, so
callers can bind the column data segment once and pass row offsets; it is recorded as a small
`common/vector-memory` delta.

Alternative considered: placing kernels in `common` next to `ValueVector`. Rejected: they are
function semantics, not representation; the dependency stays `function -> common` only, keeping
`function` consumable by storage, expression, processor, and codegen in later stages without a
cycle.

### D2: Views borrow; bounds are re-checked

A `ByteStringView` retains its lease for its lifetime; closing the lease invalidates access
through the existing stage-05 lease semantics. Kernels re-check the passed offset and length
against the segment's size before access (native bytes stay hostile), including the validated
UTF-8 offsets carried from stage-07 scan output. Vector tails use masks bounded by the segment,
never partial-vector overreach. Failure paths leave no outstanding leases (scope leak checks in
tests).

Alternative considered: trusting producer-side validation only. Rejected: the kernels are the
reusable oracle layer and later callers are untrusted plumbing.

### D3: Scalar oracle first, vector second

`StringKernels` implements the native byte semantics exactly - prefix-short-circuited equality,
`Find`-shaped containment, the block hash scheme with `NULL_HASH` - and every vector path is
differential-tested against it in this change, mirroring the repository invariant that scalar
execution is the semantic oracle. The hash is a faithful port, not `Objects.hash` or a
`String.hashCode`, so later hash/index stages can rely on native-consistent values.

Alternative considered: using `Arrays.equals`/`String.hashCode` and accepting different bytes.
Rejected: compatibility with the native oracle is a fixture-tested contract, and stage 10/18
consumers need matching hash values.

### D4: Encoding facts computed where bytes are already held

Constants compute their fact at encode time. Dictionary entries compute the fact once per referenced
entry at first kernel use and memoize it in a caller-owned `DictionaryStringFilter.EncodingFacts`
cache keyed by entry-set identity and the explicitly supplied dictionary generation; providers
cannot omit the generation. Plain (non-dictionary) chunk-level facts are
computed at first use per explicit batch generation unless the stage-07 scan publishes them first;
the cache key includes vector identity and generation so pooled shell reuse cannot carry an ASCII
fact into later bytes. Either way the `UNKNOWN` default is conservative. The ASCII test itself is the vectorized high-bit check (lane
compare against zero on signed bytes) over full blocks plus a scalar tail, independent of value
boundaries because it inspects raw bytes only.

Alternative considered: validating full UTF-8 well-formedness to separate `VALID_UTF8_NON_ASCII`
from malformed bytes. Rejected: native comparison kernels never validate encoding, so the
distinguisher that matters for dispatch is only "is ASCII"; malformed sequences keep
fixture-pinned byte behavior.

### D5: Vector ASCII equality by block compare with masked tails

Per row: length compare first (native prefix short-circuit), then block comparisons of the two
ranges using the preferred `ByteVector` species for the running machine, reducing lane equality to a
per-row boolean; the final partial block uses an in-range lane mask. The caller binds
`ValueVector.dataSnapshot()` once and passes per-row `utf8Offset` and `utf8Length`, so the loop
creates no `MemorySegment` per row. Short values (most benchmark data) resolve in the first
block. Species and loop shape stay inside `AsciiVectorKernels` so incubator API churn touches one
class.

Alternative considered: vectorizing across rows (fixed-width lane packing of variable-length
values). Rejected: variable lengths would force staging copies that the no-copy invariant
forbids; within-value vectorization plus allocation-free row loops is the honest shape.

### D6: Vector ASCII containment as candidate scan plus bounded verify

`CONTAINS` vectorizes the candidate scan for the needle's first byte over the haystack with
in-range masks, then verifies the needle at each candidate reading only inside the haystack
range. Candidate and verification loads use the original segments plus offsets with lane masks,
not per-block slices. The one-byte needle path is a pure candidate scan; the short-needle path
(needle fitting one block) verifies with a single block load; longer needles dispatch to the
scalar oracle.
Algorithm choice between first-byte and a different candidate byte stays a policy decision
(open question), pinned by agreement tests, not by algorithm identity.

Alternative considered: a fully vectorized multi-block search automaton. Rejected as
over-engineering for benchmark needles of a few bytes; the bounded hybrid already avoids
per-row `String` materialization and bounds verification work.

### D7: Dictionary-aware filter over a generic entry contract

`DictionaryStringFilter` takes an entry count, entry byte views (offset plus data buffers with
per-entry null markers), and the per-row dictionary index, evaluates the predicate once per
distinct entry, and maps results through the index into a caller-owned nullable Boolean
`ValueVector` whose logical window starts at base 0. The caller may supply a reusable
`DictionaryStringFilter.EncodingFacts` cache; it resets on entry-set identity or generation
changes. Storage, scan, and generated callers wire their stage-07 outputs into this generic
shape in later stages; no `function -> storage` dependency is created. Null entries short-circuit
to null rows. If entry bytes cannot stay readable for the mapping (lease lifetime), the filter
falls back to per-row scalar evaluation and counts the fallback.

Alternative considered: pushing the filter into `storage` where the dictionary lives. Rejected:
it would invert the layer direction for a semantic kernel and duplicate it later in expression
and generated paths anyway.

### D8: Policy as checked-in data plus code

`StringKernelPolicy` records the baseline machine facts (CPU, JDK, species) and a dispatch
table over the benchmark matrix dimensions - haystack and needle length buckets, selection and
null density - each row naming the chosen path, the measured median improvement that justified
it, and the minimum margin. Decisions are deterministic per machine facts and shape. The
shipped default is conservative (scalar wherever no measurement meets the margin); vector rows
are enabled by measured runs on the baseline machine. A small bounded measurement harness
(JMH or micro-harness) is added only if implementation needs it to pick the `CONTAINS`
candidate-byte strategy or density thresholds, and its scope is recorded in the change.

Alternative considered: always-on vector dispatch. Rejected by the proposal: unmeasured SIMD
regresses short strings, and the proposal requires a margin-gated, reason-reporting policy.

### D9: Constants and the no-user-text invariant

`Utf8Constant` is created once per distinct query literal - the parser-boundary conversion the
proposal allows - and exposes bytes, length, fact, and precomputed native hash. The pool is explicitly
plan-owned and closeable, so it preserves exact object identity for its lifetime without retaining
arbitrary query text process-wide. Generated classes (stage 17) will reference constants through
typed constant slots; nothing in this change or later ones interpolates literal text into source.
The immutability and one-object-per-literal guarantees are what make slot references safe.

### D10: Integration, metrics, and cancellation

Kernel entries are per-morsel bounded so pipeline callers (stages 16/17) can interleave
cancellation checks between entries; kernels themselves carry no thread state. Output adapters hold
a checked `WritableRegion` for the produced rows, reject output windows whose logical base is not
zero, and reset publication count to zero on failure. Dense
`ALL`/`BITMASK` selections may take vector paths; `INDEXED` selections dispatch scalar per row
to preserve order and bounds trivially. Null validity yields null outputs (hash yields
`NULL_HASH`). `StringKernelMetrics` counts rows by path, bytes examined, and comparisons
avoided, and reports the dispatch decision reason. A bounded multi-morsel driver checks cancellation
before each invocation and publishes only after a complete morsel; exposure in inspection reports
lands with the stages that consume the kernels.

### D11: Fixtures and differential harness

Extend the stage-07 fixture pattern: a fixture database with string columns covering ASCII and
multibyte values, multibyte chunk-boundary tails, page-crossing dictionaries, and adversarial
values (repeated-prefix haystacks); captured oracle CLI outputs for equality and `CONTAINS`
queries, including empty-needle-style edge cases expressible in Cypher, recorded with hashes in
the manifest. Captured constant hashes cover the 0-25 byte alphabet prefixes so every hash block
and tail length is oracle-backed. Kernel-level invalid-byte and slice/tail cases are pure-JVM
fixtures (raw byte segments), since the oracle cannot ingest invalid UTF-8. A seeded randomized
differential harness compares scalar, vector, and dictionary paths against each other and against
captured oracle outputs; failing seeds must reproduce.

### D12: Support metadata and gates

`function` gains string-kernel support entries (`IMPLEMENTED` with explicit scope: byte-view
equality/length/hash/containment, ASCII vector paths, dictionary reuse; case/collation/code-point
operations remain stable placeholders). `FunctionDescriptor` stays placeholder. `support-matrix.json`
and `build-manifest.json` regenerate; docs gain the kernel contracts; `checkFormat` and `check`
gate the change.

## Risks / Trade-offs

- [Vector API incubator churn] -> species/loop shapes are isolated in `AsciiVectorKernels`; the
  convention plugin and JDK are pinned.
- [An `ASCII` fact computed wrong routes multibyte data to the fast path] -> the fact is always
  computed from the bytes by the kernels themselves (producers may only supply `UNKNOWN`), and
  differential tests include multibyte and high-bit data; `UNKNOWN` never dispatches vector.
- [Adversarial needles cause quadratic re-verification] -> verification is bounded inside the
  haystack; long or pathological needles dispatch scalar per policy; differential tests pin
  agreement on repeated-prefix shapes.
- [Dictionary mapping needs entry bytes for the whole mapping] -> guarded with an explicit
  per-row fallback and a recorded counter, so correctness never depends on lease lifetime luck.
- [Hash port diverges on edge cases (empty string, tail alignment, long strings)] -> fixture
  and property tests pin the native scheme including `NULL_HASH` and zero-extended tails.
- [Policy defaults regress benchmark strings to scalar] -> acceptable by design; correctness
  gates performance, and measured rows are the mechanism to unlock vector paths.

## Implementation measurement record

No focused JMH or micro-harness was added. Correctness does not require choosing a candidate-byte
strategy or density threshold, and no bounded baseline measurement was run in this change. The
checked-in matrix therefore records both equality and containment as unmeasured (0% improvement
against a 10% required margin) and dispatches scalar conservatively. The mandatory ASCII Vector
API implementations remain directly callable and differential-tested; a later measured policy
update may enable them without changing semantics.

## Migration Plan

No durable formats change. The change adds `function.string` code, may publish optional facts
from scan output, flips support entries, and adds fixtures with manifests. Rollback is a source
revert; no callers exist yet beyond tests.

## Open Questions

- Candidate-byte strategy for short-needle `CONTAINS` (first byte versus a later/rarer byte):
  deferred to the policy measurement task; both candidates agree with the oracle, so the choice
  is a measured performance decision only.
- Whether per-chunk ASCII facts for plain columns are published by the scan or computed at
  first kernel use: resolved during implementation; both keep `UNKNOWN` conservative and the
  spec requirement is satisfied either way.
