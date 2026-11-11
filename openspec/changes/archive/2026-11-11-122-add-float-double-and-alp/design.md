# Design

## Context

See proposal.md for motivation and scope. Change 121 is archived and committed. An inspection on 2026-11-10 found the starting points below. Java paths are under each module's main package; native paths are under `ladybug/` at `v0.22.1`.

Starting points in Java:
- **Contract.**
  - `Types.java`: `DOUBLE` and `FLOAT` are `SCAN` with provenance `07`. They are the last `SCAN` rows (P6).
  - `NativeFormat.CompressionType.ALP` is `METADATA_ONLY` with provenance `06`.
  - `ALP_EXCEPTION_FLOAT`/`_DOUBLE` are physical types with widths 8 and 12.
- **Storage.**
  - `StorageMetadataReader.readCompressionMetadata` (`:327-351`) already parses `AlpMetadata(exponent, factor, exceptionCount, exceptionCapacity)` and the one child `CompressionMetadata`. Nothing reads them.
  - `Codecs.requireKnown` and `Codecs.open` (`:133`) reject ALP. `CsrGroup` (`:338-349`) rejects ALP for header columns.
  - `Column.pairing` (`:602-605`) pairs `DOUBLE`/`FLOAT` as `ValueForm.INTEGER`, signed, so an integer-bit-packed float segment would decode as integers. Native never writes one.
  - **Latent bug.** `Codecs.Constant` (`:377`) takes the low `valueWidth` bytes of the 16-byte statistic. Native stores a float minimum as a `double` (`StorageValue.floatVal`) and decodes a constant `FLOAT` segment as `(float) floatVal` (`compression.cpp:530-552`). So a constant `FLOAT` segment decodes to garbage today. No fixture has one, because `FLOAT` is only read in CSR table `S`, whose columns are uncompressed.
- **Parser.** `Transformer.transformNumberLiteral` (`:1095-1122`) already builds `DoubleValue`, with native's leading-zero error and `Double.parseDouble`.
- **Binder.**
  - `ExpressionBinder.bindLiteral` (`:1408`) rejects `DoubleValue` with `LBJ-binder-unsupported-literals`.
  - `castTo` (`:1496-1536`) handles only integer pairs, `INT128` constant folding and `STRING` → `DATE`.
  - `castTarget` (`:1608-1609`) already resolves `DOUBLE`/`FLOAT8` and `FLOAT`/`FLOAT4`/`REAL`.
  - `CastRules` already carries the float cost rows (`DOUBLE` 105, `FLOAT` 110) and `tryGetMaxLogicalType`.
  - `BoundValue` and `ParameterValues` have no floating variant.
- **Registry.**
  - `numerical()` (`:508-536`) implements `KERNEL_INTEGERS` only. `^` is registered as an unimplemented `DOUBLE` overload (`:492-497`).
  - `comparison()` implements an overload iff its type is `QUERY`.
  - `sumOrAvg` (`:1019-1050`) already gives the native result types, but implements integers only.
  - There are no `TO_FLOAT` or `TO_DOUBLE` descriptors.
  - `VERSION` is `…-change121`.
- **Kernels.**
  - `ComparisonDefinitions.equalsFloat`/`equalsDouble` (`:95-103`) and `HashDefinitions.hashFloat`/`hashDouble` (`:36-46`) exist. Change 106 left `equalsFloat`/`equalsDouble` for change 122 to name in its `=` descriptors.
  - `ArithmeticDefinitions`, `CastDefinitions` and `OrderKeyDefinitions` are integer-only.
  - `KernelDescriptors` is keyed by `PhysicalTypeId`, so `FLOAT` and `DOUBLE` get distinct descriptors.
  - `InterpreterKernelGenerator` throws for floating types.
- **Codegen.**
  - `StageIR.SlotType` has no floating slot. `valueSlotType` returns null for them.
  - `StageEmitter`, `GeneratedRegionStage.outputLayout`, `Capabilities.caseClass` and `VerifyingRegionStage.compareRow` all reject floating types.
- **Execution.**
  - `LiteralExpressionEvaluator`, `ConstantExpressionEvaluator`, `ExpressionMapper.constant` and `ExecutionParameters` have no floating forms.
  - `AggregateFunction` writes `AVG` through `X87` (`:655-686`) and rejects floating inputs (`:128-144`).
  - `RowReferenceEvaluator` has no floating values.
- **Keys.**
  - `KeyType` already has `FLOAT(FIXED_4)` and `DOUBLE(FIXED_8)`, and `KeyHashing`, `VectorKeyEquality` and `HashTable` already hash and compare them.
  - `OrderKeys.formOf`, `KeyShape.orderableLeaf` and `NestedValues` ordered comparison (`:1543-1544`) reject them.
- **Main and Python.**
  - `ArrowExport` maps `g`/`f` zero-copy.
  - `NativeValueText.appendFixed` already renders C `%f`, including sign-bit `nan`/`inf`.
  - `QueryParameters`, `ClientSession` and Python `_parameter_values` have no floating setter.
  - `MainContracts.CLIENT_PARAMETER_TYPES` names floating point as unsupported.
- **Fixtures.**
  - No fixture records an ALP segment. `generate-node-scan-fixtures.py` names code 4 but requires codes 0–3 only.
  - CSR table `S` is deliberately stored uncompressed (`generate-csr-scan-fixtures.py:1484-1487`).
  - `tools/lbug_capi.py` has no `bind_float` or `bind_double`.
  - The expression fixture has no floating tables.

Native facts at `v0.22.1` (to be re-verified while capturing fixtures):
- **Codec choice** (`GetFloatCompressionMetadata`, `column_chunk_metadata.cpp:246-283`), in this order:
  1. `CONSTANT` when min = max and the buffer is bitwise constant. So -0.0 next to 0.0, or two NaN payloads, never become constant.
  2. `UNCOMPRESSED` for an empty chunk, when sampling picks ALP_RD, or when `exceptionCount * 4 >= numValues`.
  3. `ALP` otherwise.
- **ALP layout.**
  - The metadata is `exp u8, fac u8, exceptionCount u32, exceptionCapacity u32`, followed by one child: `CONSTANT` when the encoded min equals the encoded max, otherwise `INTEGER_BITPACKING`. The child's min/max are encoded `int32` for `FLOAT` and `int64` for `DOUBLE` (`compression.cpp:130-215`).
  - Data pages come first, then exception pages at the end of the segment's page range (`compression_flush_buffer.cpp:168-197`).
  - An exception record is the packed pair (value `T`, `uint32` position): 8 bytes for `FLOAT` and 12 for `DOUBLE`, `floor(4096 / size)` records per page, never straddling a page. Positions strictly increase (`column_reader_writer.cpp:269-310`).
  - An exception slot holds encoded 0.
- **ALP decode** (`third_party/alp/include/alp/decode.hpp:378-390`):
  - `product = (int64)((uint64)encoded * (uint64)FACT_ARR[fac])`;
  - `value = (T)(product * FRAC_ARR<T>[exp])`, computed in `T` arithmetic.
  - The tables are in `constants.hpp`: float `MAX_EXPONENT` 10 with `FRAC_ARR` 1 … 1e-10; double `MAX_EXPONENT` 18 with `FRAC_ARR` 1 … 1e-20; `FACT_ARR` 10^0 … 10^18.
  - -0.0, NaN and ±inf are always exceptions.
- **Statistics.** Float zone-map min/max skip NaN and are stored as `double` (`compression.cpp:34-63`).
- **Literals.**
  - Every decimal or exponent literal is `DOUBLE` (`transform_expression.cpp:690-701`). There is no `FLOAT` literal.
  - `1e400` → +inf, inferred from the vendored fast_float.
- **Implicit casts.**
  - Every integer type casts to `FLOAT` (110) and `DOUBLE` (105), and `FLOAT` → `DOUBLE` (105). Nothing casts from `DOUBLE` except to `STRING` (`built_in_function_utils.cpp:179-412`).
  - The common type of an integer and `FLOAT` is `FLOAT`, and of `FLOAT` and `DOUBLE` it is `DOUBLE` (`types.cpp:1693-1745`).
- **Arithmetic.**
  - Each type has a same-typed overload for `+ - * / %` and `NEGATE`; `%` is `fmod`, and `^` is `DOUBLE` only, using C `pow`.
  - No floating operation checks anything, so division by zero gives IEEE ±inf or NaN (`vector_arithmetic_functions.cpp:93-240`).
- **Comparisons.** `<` is `!(>=)` and `<=` is `!(>)`, so a NaN operand makes `<`, `<=` and `<>` true (`comparison_functions.h:82-116`). The SIMD filter does the same.
- **Casts.**
  - Float → integer fails unless `min <= v < max`, then rounds with `nearbyint` (half-even) (`numeric_cast.h:55-149`).
  - The message is `Value {} is not within <T> range`, with the value rendered by `std::to_string` (`%f`) (`cast_functions.h:165-325`).
  - `DOUBLE` → `FLOAT` is unchecked, so it can give ±inf.
  - `TO_FLOAT`/`TO_DOUBLE` cover every numeric type and `STRING` (`vector_cast_functions.cpp:1024-1044`).
- **Hashing.** A floating key hashes as `murmurhash64(0)` when it equals 0, otherwise as `murmurhash64` of its bits zero-extended (`hash_functions.h:120-138`).
- **ORDER BY.** The key bytes are the value's big-endian bits; if `value < 0` all bits are inverted, otherwise the top bit is flipped (`order_by_key_encoder.cpp:355-424`). Derived consequences:
  - -0.0 encodes as all zeros and sorts first, before -inf.
  - A NaN with the sign bit clear sorts after +inf.
  - A NaN with the sign bit set sorts among the negative subnormals.
- **Aggregates.**
  - `SUM` and `AVG` over floats keep a `double` sum, add values naively and apply multiplicity by repeated addition (`sum.h:39-65`, `avg.h:30-36`).
  - `MIN` uses `<` and `MAX` uses `>` (`min_max.cpp:32-42`).
- **Value text.** `std::to_string` gives `%f`, including `inf`, `-inf`, `nan` and `-nan` (`type_utils.h:45-58`).
- **Arrow.** `DOUBLE` exports as `g` and `FLOAT` as `f` (`arrow_converter.cpp:181-186`).
- **C API.**
  - `lbug_prepared_statement_bind_float`/`_double` (`prepared_statement.cpp:247-279`) bind exact types.
  - `lbug_value_get_float`/`_double` require the exact type.
- **Primary keys.** `FLOAT` and `DOUBLE` primary keys are allowed, with a `HashIndex<T>` using C++ `==` (`bind_ddl.cpp:147-148`, `hash_index.cpp:505-506`).

## Goals / Non-Goals

**Goals:**
- `FLOAT` and `DOUBLE` are `QUERY` types with native values, NaN behavior, names, types and errors on every tier.
- Native's ALP segments decode bit-exactly in node and relationship property columns.
- One definition per operation and type feeds the interpreter kernels and fused stages; the row reference evaluator checks both.

**Non-Goals:** the proposal's list. Also excluded:
- Zone-map pruning of floating predicates: `PhysicalMapper.columnPredicate` keeps `INT64` and `DATE`.
- Primary-key lookups over floating keys. Such a key stays `SCAN` under the existing "Accepted index key matrix".
- Bit-exact reproduction of native's ALP *encoder* and sampler. Only decoding is needed.

## Decisions

### D1. Contract and support levels
- The maintainer changes `Types.java` rows `DOUBLE` and `FLOAT` to `QUERY`/`122`, and the `NativeFormat.CompressionType.ALP` row to `DECODED`/`122`, and updates `contract.sha256` (P9). No other contract file changes.
- ALP tables (`FRAC_ARR`, `FACT_ARR`, maximum exponents) and the exception record sizes stay next to the decoder in `storage`. They are structure-specific constants, not contract.
- Every switch over `LogicalTypeId`, `PhysicalTypeId`, `KeyType` and `ValueForm` gets explicit floating arms. The non-switch lists change too: `OrderKeys.formOf`, `KeyShape.orderableLeaf`, `LiteralExpressionEvaluator`, `ConstantExpressionEvaluator`, `Capabilities`, `AggregateFunction`, `InterpreterKernelGenerator`, `StageEmitter`, `GeneratedRegionStage`, `VerifyingRegionStage` and `ArrowExport`. Task 2.1 starts with an inventory of the 121-style type-switch sites, kept in `.agents-memory/122/`.

### D2. Storage
- **Floating value form.** `Column.pairing` gives `DOUBLE` and `FLOAT` a new `ValueForm.FLOATING` with the type's width. A floating column admits `UNCOMPRESSED`, `CONSTANT` and `ALP`. `INTEGER_BITPACKING` and `BOOLEAN_BITPACKING` on a floating column are rejected before page reads, as is `ALP` on any other column.
- **Constant.** A constant floating segment takes `double` bits from the statistic's low 8 bytes. For `FLOAT` it narrows them with `(float)`. This fixes the latent bug, and the existing `DOUBLE` decoding is unchanged.
- **ALP codec.** A new `Codecs.Alp` codec, built only for a floating pairing, holds:
  - the child codec, `Constant` or `IntegerBitpacking` over `int32` (`FLOAT`) or `int64` (`DOUBLE`), signed, built from the child's metadata exactly as an integer column's;
  - the exponent and factor;
  - the exception geometry.

  Decoding a run:
  - unpack the encoded integers into a reused per-codec `long[]` scratch of at most one 2,048-value batch;
  - compute `(double)(encoded * FACT[fac]) * FRAC_D[exp]`, or in `float` for `FLOAT`: `(float)(encoded * FACT[fac]) * FRAC_F[exp]`. Java's `long` multiplication wraps like native's `uint64` multiplication, and Java's `long` → `float`/`double` conversion rounds to nearest-even like C++ on x86-64 SSE;
  - write little-endian `float`/`double` bits into the destination;
  - patch exceptions.
- **Exceptions.**
  - The column scanner pins the segment's exception pages: the last `ceilDiv(capacity, floor(4096 / recordSize))` pages of the segment.
  - Exception records for a run are found by binary search on position over the record index. Positions are validated strictly increasing and below the value count once per segment, when the segment's exception pages are first read. The validation result is cached with the segment's other per-segment state, so the per-batch path is a merge walk.
  - Data pages are the segment's pages minus the exception pages, and values per page come from the child.
- **Validation** (storage delta "ALP metadata is validated before reading pages"):
  - `exp <= MAX_EXPONENT(T)`, `fac <= exp`, `count <= capacity`, and the exception pages fit `numPages`;
  - the child codec is 1 or 3;
  - the child's bit width is at most the encoded width.
- **CSR.**
  - Relationship property columns use the same `Column.pairing` and `Codecs`, so they need no new code.
  - `CsrGroup` keeps rejecting ALP in header columns.
- **Hot path.** One dispatch per run selects `float` or `double` decode. The inner loop is a counted primitive loop over the scratch array, and the exception patch loop runs only over the exceptions in range. The allocation-budget test covers an ALP scan.

Alternative: decode ALP into a temporary `double[]` page cache. Rejected, because it needs an extra copy and a heap array per page.

### D3. Binder values, casts and overloads
- **Constants.** `BoundValue` gains `DoubleValue(double)` and `FloatValue(float)`. `bindLiteral` binds `DoubleValue` literals, and `UnsupportedLiterals` keeps `INT128`/`UINT128` only. Literal unique names use native's value text (`NativeValueText`-equivalent `%f`). Task 1.2 confirms the text from the corpus.
- **Implicit casts.** `implicitCast` already consults `CastRules`. `castTo` gains integer → floating, `FLOAT` → `DOUBLE`, floating → integer (explicit only) and `DOUBLE` → `FLOAT` (explicit only), all through the one cast constructor of change 121.
- **Explicit casts.** `CAST`, `TO_FLOAT`, `TO_DOUBLE` and the integer `TO_*` over floating sources bind through the same path. `STRING` sources and targets stay `LBJ-binder-unsupported-casts`.
- **Folding.** `ConstantFolder` folds a floating cast through the cast definition. A failure raises native's overflow message with the binder's exception prefix. An `INT128` constant folds to `DOUBLE` with native's `Int128_t` → `double` conversion (P4). `X87.loadInt128` is not that conversion; the correct one is chosen in task 4.1 and recorded in an I-note.
- **Registry.**
  - `numerical()` implements `FLOAT` and `DOUBLE`.
  - `^` is implemented.
  - New `TO_FLOAT`/`TO_DOUBLE` descriptors cover numeric sources other than `DECIMAL` and the 128-bit types.
  - `integerCasts` accepts floating sources.
  - `sumOrAvg` implements floating inputs, and `minOrMax` and comparisons follow `QUERY`.
  - `VERSION` is bumped to `…-change122`.
- **Parameters.** `ParameterValues.typeOf` maps `Double` → `DOUBLE` and `Float` → `FLOAT`.

### D4. Definitions and kernels
- **Comparisons.**
  - `ComparisonDefinitions` gains `float` and `double` bodies for `<>`, `<`, `<=`, `>` and `>=`.
  - `<` is `!(a >= b)` and `<=` is `!(a > b)`, written exactly in native's form, so NaN behavior is structural.
  - `=` names the existing `equalsFloat`/`equalsDouble`.
- **Arithmetic.**
  - `ArithmeticDefinitions` gains infallible `float`/`double` bodies for `+ - * / %` and negation. Java's floating `%` is C `fmod`.
  - `^` is `StrictMath.pow` (P5).
- **Casts.** `CastDefinitions` gains:
  - integer → `float`/`double`, with `UINT64` going through an exact unsigned conversion. Java has no unsigned → `double` conversion, so this uses the two-step `(double)(x >>> 1 | x & 1) * 2` form, which rounds to nearest-even once;
  - `float` → `double` and `double` → `float`;
  - floating → each integer width, with a range check before rounding (native's bounds), `Math.rint` for half-even, a check of the rounded value (P3) and a failure companion rendering `%f` through a definition-local formatter that is called only on the failure path.
- **Order keys.** `OrderKeyDefinitions` gains `normalizeDouble`/`normalizeFloat`: raw bits, then `value < 0 ? ~bits : bits ^ SIGN`, as native does, with descending inversion as for integers.
- **Interpreter generator.** `InterpreterKernelGenerator` gains `float`/`double` argument, result and store forms (`LE_FLOAT`/`LE_DOUBLE` layouts), so every floating operation has a build-time kernel.
- **Version pin.** Only new lines are added.

### D5. Generated stages
- `SlotType` gains `FLOAT` and `DOUBLE`. `valueSlotType` maps them, and constant slots store the bits.
- `StageEmitter`'s loads and stores gain floating layouts, and fused CASE admits floating results.
- `VerifyingRegionStage` compares floating outputs with `floatToRawIntBits`/`doubleToRawLongBits`.

### D6. Execution values and the oracle
- `ExpressionMapper.constant`, `ExecutionParameters`, `LiteralExpressionEvaluator` and `ConstantExpressionEvaluator` carry `Double`/`Float` constants and fill 4- and 8-byte layouts with the exact bits.
- `RowReferenceEvaluator` gains floating values. It implements comparisons from IEEE primitives in native's operator form, arithmetic in Java `float`/`double`, and casts with `BigDecimal` range checks plus `Math.rint`. This is independent of the definitions, and `RowReferenceEvaluatorIndependenceTest` keeps guarding that.

### D7. Keys and aggregates
- **ORDER BY.** `OrderKeys.formOf` maps `FLOAT`/`DOUBLE` to `FIXED_4`/`FIXED_8` with a floating flag, and `FixedWidthValues.encodeOrderKeys` applies the D4 normalization. The existing pins are unchanged.
- **Grouping and DISTINCT.** `KeyShape.orderableLeaf` admits floating leaves. Hashing and equality are unchanged, and the new scenarios pin them. `NestedValues` ordered comparison uses the D4 comparison definitions for floating leaves.
- **SUM/AVG.**
  - The floating state is one `double` sum and the existing count.
  - Updates add `(double) value` once per unit of multiplicity, as native does: a loop of `m` additions per tuple. The loop is bounded by the multiplicity, which the operator already counts.
  - Merge adds partial sums. `AVG` writes `sum / (double) count`.
  - No `X87` path is used, because native's floating average is a `double` division.
- **MIN/MAX.** These fold with the D4 `<`/`>` definitions, dispatched once per update call.

### D8. Client surfaces
- **Setters.**
  - `QueryParameters` gains `withDouble(String, double)` and `withFloat(String, float)`.
  - `ClientSession` gains `setDouble`/`setFloat`.
  - `MainContracts.CLIENT_PARAMETER_TYPES` drops floating point from its list.
- **Python.**
  - `_parameter_values` maps `float` → `DOUBLE` (after the `bool` and `int` checks).
  - `_bridge._set_parameter` gains the `double` kind.
- **Unchanged.** `ArrowExport` and `NativeValueText` stay as they are. The runner's `BenchmarkParameters` keeps rejecting fractional JSON numbers (P7).

### D9. Fixtures
- **Node-scan.** A fixture database `floats-db` is built with the released CLI. It has:
  - tables whose chunks give every case of the coverage requirement for both types:
    - uncompressed (more than 25% exceptions);
    - constant;
    - constant -0.0 next to 0.0, which stays non-constant;
    - ALP with a bit-packed child, and with a constant child (one repeated value plus a few NaNs);
    - ALP without exceptions;
    - ALP with exceptions spanning several pages: more than 341 `DOUBLE` and more than 512 `FLOAT` exceptions while staying under 25%;
    - nulls;
  - a relationship table with `DOUBLE`/`FLOAT` properties stored as ALP;
  - a `DOUBLE` primary-key table, to show the index stays `SCAN`.

  The manifest records, per segment, its codec, exponent, factor, exception count, capacity and child codec, read from the native metadata. It also records the expected values as raw bits, captured through `lbug_value_get_double`/`_float`, and an `ORDER BY` capture over the special values.
- **Binder corpus.**
  - A schema `float-types` is added, with a catalog fixture `float-types-schema-only-db`.
  - `tools/lbug_capi.py` gains `bind_float`/`bind_double`. Python's `float` is passed through `c_double`/`c_float`.
  - The entries are those of the binder delta's "Floating-type corpus entries" requirement.
- **Expression fixture.**
  - Tables `F_FLOAT(l, r)` and `F_DOUBLE(l, r)` hold pairs over NaN, ±0.0, ±inf, subnormals, extremes, halves (±0.5, ±1.5, ±2.5, 127.4, 127.6, 255.5) and null.
  - Each pair is captured for every operator, `^` and cast as a value (raw bits) or an error message, in the `to-date-error` style.
  - Cast captures cover every integer target.
- **Provenance.** A new `fixtures/native-v49/provenance/floating-native-facts.md` records:
  - the codec choice, ALP layout and decode formula;
  - comparisons, casts, hashing and the ORDER BY encoding;
  - the aggregate accumulation;
  - the commands and captured output.

## Plan findings for the maintainer gate

- **P1. Scope beyond the proposal's capability list.** Like change 121, the work reaches codegen, the processor's key and aggregate specs, the client session, Python and CSR property columns. The proposal was amended accordingly: twelve capabilities, `^`/`POW` named as the type's function, and non-goals made explicit. Recommended: approve the amended proposal.
- **P2. Numeric functions stay without an owner.** Native defines `ABS`, `FLOOR`, `CEIL` over every numeric type, and about twenty `DOUBLE` functions: `SQRT`, `LN`, `LOG`, the trigonometric functions, `ROUND`, `SIGN`, `PI`, `RANDOM` and others. They extend change 121's P5 gap and do not depend on floating storage. `^` is included, because change 119 deferred it as an arithmetic operator to the type change. Recommended: keep the rest out, and let the maintainer assign a numeric-function change.
- **P3. Rounding past native's range check.** Native checks `min <= v < max` before `nearbyint`. So `127.6` → `INT8` passes, rounds to 128, and converts with undefined behavior in C++ (on x86-64 it probably wraps to -128). Recommended: fail with native's overflow message, as the scalar-engine delta says, and record native's captured output in the expression fixture. If native returns a wrapped value, the fixture entry carries the `beyond-native` intent with the native value recorded.
- **P4. `INT128` and floating types.** The native common type of an `INT128` literal and a `DOUBLE` is `DOUBLE`. Without a cast, `RETURN 9223372036854775808 * 1.5` would stay unsupported. Recommended: fold `INT128` constants into `FLOAT`/`DOUBLE` at binding, and leave runtime `INT128` casts to change 123.
- **P5. `^` is C `pow`, Java has `Math.pow`.** glibc's `pow` is nearly always correctly rounded. Java's `Math.pow` is allowed 1 ulp, and the HotSpot intrinsic may differ from `StrictMath.pow` (fdlibm). Recommended: implement `^` with `StrictMath.pow`, which is deterministic across tiers, and test it against the fixture pairs. Where a pair differs by an ulp, record an I-note and the native value, and keep `StrictMath`. Matching glibc's `pow` bit for bit is not worth a port.
- **P6. The `SCAN` class becomes empty.** After this change no type row is `SCAN`. The class stays in the vocabulary (contract), but the tests that used `FLOAT` as the scan-only example (`TypeAdmissionTest:102-370`, from change 121's I2) have no real type left. Recommended: test the scan-only rule through `TypeAdmission`'s support-function seam with a synthetic support assignment, and reword nothing in the contract spec. Its scenario "exactly the other scalar types … are `SCAN`" then names the empty set.
- **P7. Python and runner.** Python's `float` becomes `DOUBLE`, as native's Python API does. There is no `FLOAT` mapping, because Python has no single-precision scalar. The runner's JSON numbers stay integer-only, because the temporal workload forbids floating output and LDBC parameters are integers. Recommended: accept.
- **P8. Floating aggregates are order-dependent.** Native's `SUM`/`AVG` add naively, and `MIN`/`MAX` with NaN depend on processing order. Both are nondeterministic across worker counts in native too. The hash-aggregate delta narrows "Results independent of workers" to pin single-worker results only. Recommended: follow native (no Kahan summation, no NaN canonicalization), since a more stable sum would differ from native on one worker.
- **P9. Contract edit.** D1 changes two `Types.java` rows and one `NativeFormat.java` row. The maintainer makes the edits and updates `contract.sha256`. The contract-surface delta pins exactly which fields change.
- **P10. NaN sign bits.** On x86-64 a NaN produced by arithmetic (`0.0 / 0.0`) has the sign bit set, and native prints it as `-nan`. Java computes these at run time on the same hardware, so the bits agree. Java constant folding (`javac` or C2) would produce the canonical positive NaN. Definitions never fold over constant operands, and `^`'s `StrictMath` is pure Java. Recommended: require bit equality, as the deltas do, and treat a fold-induced difference as a defect.

## Risks / Trade-offs

- [ALP decode bit-exactness depends on matching native's evaluation order and rounding] → decode exactly the two-step formula in the type's arithmetic, with no fused multiply-add. Java never contracts `a * b` into an FMA, and native compiles with SSE (no x87) on x86-64. The fixture compares raw bits for every value of every segment.
- [Exception lookup costs per batch] → exceptions are capped below 25% of values by native. The merge walk touches only records in range, and the per-segment validation happens once.
- [NaN-dependent semantics surprise readers (`x < NaN` is true)] → they are native semantics, pinned by the expression fixture and scenarios. The comparison bodies are written in native's negated form so they cannot be "fixed" by accident without breaking the version pin.
- [Repeated addition per multiplicity is O(m)] → native does the same. Factorized multiplicities are bounded by the batch's unflat sizes, and the cost is visible in the aggregate profile. A multiply would change results.
- [The combinatorial number of definitions grows again: 2 types × 6 comparisons, 6 arithmetic operators, `^`, and 2 × 9 × 2 casts] → the cast bodies are emitted from a width template as in change 121 and committed as source. The generated-interpreter class and bytecode budgets are checked by the existing tests.
- [`ValueForm.FLOATING` touches every switch over `ValueForm`] → this is compiler-checked by the no-`default` rule. The `INTEGER` form's doc stops mentioning floating bit patterns.
- [An ALP fixture may not produce every requested case, because native's sampler picks the exponent and factor] → the generator checks the native metadata after each build and fails with the missing case. Chunk contents are tuned by hand, for example the ratio of decimals to random doubles.

## Implementation notes

- **I1. P3 confirmed.** Native turns `127.6` and `127.5` → `INT8` into -128, `255.5` → `UINT8` into 0, and likewise for `INT16`, `UINT16` (both types) and `INT32`, `UINT32` (`DOUBLE`): twelve `float-cast-beyond-native` records. Ladybug4j fails these with native's overflow message. Native binds them, so the binder corpus has no entry for them.
- **I2. NaN results need explicit rules.** The expression fixture shows x86-64 behavior that Java does not guarantee:
  - with two NaN operands, SSE `+ - * /` return the left one quieted, but the JIT may swap commutative operands; the arithmetic bodies return `left + left` for a NaN left operand;
  - C `fmod` propagates the left NaN, or the positive one when both are NaN, and returns the default NaN (sign bit set) for an infinite dividend or zero divisor;
  - glibc `pow` returns 1 for `pow(x, ±0)`, `pow(1, y)` and `pow(-1, ±inf)`, NaN operands included; a NaN base with an odd integer exponent gives the positive NaN.
  `FloatingMath` implements `%` and `^` with these rules; `FloatingDefinitionsTest` pins them against every fixture pair.
- **I3. `pow` ulp differences (P5).** `StrictMath.pow` differs from glibc by one ulp on nine fixture pairs: `x ^ -0.5`, `x ^ 1.5` and `x ^ -2.5` for `x` the smallest `FLOAT` subnormal and 0.5, `127.6f ^ -2.5`, `127.6 ^ 127.6` and `0.1 ^ 127.6`. Every special case and NaN is bit-exact. `FloatingDefinitionsTest.powerEqualsTheNativeBits` lists the pairs, so a new difference fails.
- **I4. Codec rejection text.** The contract-surface scenario "Codec support is unchanged" says an unknown code fails "with the same diagnostic text as before this change". The text lists the decoded codes from the compression table, which the same requirement makes authoritative, so it now ends `CONSTANT(3), ALP(4)`; the message shape is unchanged. Flagged to the maintainer.
- **I5. Floating relationship properties** are verified end to end over `floats-db`'s `R` (`FloatingQueriesTest`, task 6.1) against the liblbug capture `rel-projection-R`, in every mode with 1 and 3 workers; the storage tests cover the same `Column` and `Codecs` path through node tables.
- **I6. `floats-db` build.** Native `COPY` drops a first CSV row it takes for a header unless `header=false`, and places 2,048-row batches in a nondeterministic order unless the session runs with `CALL threads=1`. Non-finite column-statistics bounds are recorded only as raw bits, because JSON has no NaN or infinity.
- **I7. P6 seam.** `TypeAdmission` gained package-private `firstRejectionPath(type, storage, support)` and `firstNonQuery(type, support)` overloads taking a support function; the scan-only tests run under a synthetic assignment that makes `FLOAT`/`DOUBLE` scan-only.
- **I8. Contract edit.** On 2026-11-11 the maintainer authorized the agent to make exactly the P9 edit: the `DOUBLE`/`FLOAT` rows to `QUERY`/`122`, the `ALP` row to `DECODED`/`122`, and `contract.sha256`. No other contract file changed.
- **I9. One `%f` renderer.** Native's `std::to_string` text is `function.scalar.FloatingText`, used by literal names, cast failure messages and the client's value text, which previously had its own copy.
- **I10. Floating order keys and aggregates.** `OrderKeys` takes a per-key floating flag next to the unsigned one, and `FixedWidthValues.encodeFloatingOrderKeys` applies `OrderKeyDefinitions.normalizeDouble`/`normalizeFloat`. The `SUM`/`AVG` floating state keeps the `double` sum in the first word of the existing 16-byte sum column, so the state layout of every kind is unchanged.
