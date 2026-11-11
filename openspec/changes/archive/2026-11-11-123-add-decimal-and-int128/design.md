# Design

## Context

See proposal.md for motivation and scope. Change 122 is archived. An inspection on 2026-11-11 found the starting points below. Java paths are under each module's main package; native paths are under `ladybug/` at `v0.22.1`.

Starting points in Java:
- **Contract.**
  - `Types.java:37`: `INT128` is `RESULT`/`42.1`, Arrow `DECIMAL128_38_0`. It is the only `RESULT` row. `:48`: `DECIMAL` is `CATALOG`/`06`, Arrow `DECIMAL` (parameterized `d:`). `:51`: `UINT128` is `CATALOG`/`06`, Arrow `NOT_EXPORTABLE`. `:61`: `UUID` shares physical `INT128` and stays `CATALOG`.
  - `Types.java:234-239`: `TypeSupport` has `QUERY`/`SCAN`/`RESULT`/`CATALOG`/`NONE`. No row is `SCAN` since change 122.
  - `RESULT` is read only by `ExpressionBinder.requireNotResultOnly` (`:2007-2017`, called from `ExpressionBinder:203,306,1148`, `QueryBinder:574`, `GraphPatternBinder:138,284,341`). Tests pin it in `TypesTest:225,243` and `ArrowExportTest:386`.
- **Types.** `LogicalType` already models `DECIMAL(p, s)` (`:81`, `:128-137`, physical type by precision `:281-301`, name `DECIMAL(p, s)` `:343`). `VectorLayout:169` maps `INT128` to `fixedWidth(16)`; `UINT128` is unmapped (`:177`). `TypeAdmission:340-341` rejects `DECIMAL` ("has no decoder").
- **Catalog.** `CatalogReader:763-780` decodes decimal precision and scale.
- **Storage.**
  - `Column.pairing` (`:633-641`) refuses `INT128`, `UINT128` and `DECIMAL`. `ValueForm` (`:48-60`) has no 16-byte form.
  - `Codecs.open` (`:113`) rejects value widths above 8. `bitpackInfo` (`:190-195`) and `Constant` (`:425-427`) narrow the 16-byte statistic to a `long`.
  - `StorageMetadataReader` (`:57`, `:330-354`) already reads statistics as 16-byte `Int128`.
- **Parser.** `Transformer.transformIntegerLiteral` (`:1095-1142`) already tries `INT64`, `INT128`, then `UINT128`. `LiteralValue` has `Int128Value` and `Uint128Value` (`:35`, `:44`). `iC_DecimalType` is returned as raw text (`:995`).
- **Binder.**
  - `bindLiteral` (`:1427-1433`) binds `INT128` and routes `UINT128` to `UnsupportedLiterals`, the only category left there.
  - `castTarget` (`:1628-1648`) rejects names with `(`, and maps bare `DECIMAL`/`NUMERIC` to an unparameterized type.
  - `castTo` (`:1520-1525`, `:1583-1604`) and `TO_*` (`:850-856`) fold `INT128` constants to numeric and floating targets only. `rejectArithmetic` (`:907-912`) rejects 128-bit overloads. Decimal properties are rejected at first use (`:1347-1355`).
  - `BoundValue.Int128Value(long low, long high)` (`:75-88`) exists; there is no decimal or `UINT128` constant. `ParameterValues.typeOf` (`:72`) rejects `Int128Value`. `ConstantFolder` folds `INT128` only to `DOUBLE`/`FLOAT` (`:233-238`).
  - `CastRules` already carries native's rows: `INT128` → `FLOAT`/`DOUBLE`/`DECIMAL` (`:219`), `DECIMAL` → `FLOAT`/`DOUBLE` (`:370`), `UINT128` undefined (`:386`), costs 103 and 104 (`:443-444`). `tryGetMaxLogicalType` returns `null` for decimals (`:655`).
- **Registry.** `VERSION` is `…-change122` (`:49-50`). `KERNEL_INTEGERS` excludes the 128-bit types (`:136-150`). The 128-bit and decimal arithmetic, comparison, `MIN`/`MAX` and `SUM` overloads are registered unimplemented (`:466-545`, `:576-610`, `:1040-1073`, `:1206-1227`). There is no `TO_INT128` or `TO_UINT128` (`:153-165`).
- **Kernels.** No 128-bit or decimal definitions exist. 128-bit helpers are scattered: `compat.ser.Int128` (serialization only), private checked add and `multiplyHigh128` in `AggregateFunction` (`:500-565`), and `FloatingScalars.int128ToDouble`/`int128ToFloat` (`:209-220`). `X87.loadInt128`/`loadUInt128` (`:50-61`) already reproduce native's `long double` conversions for `AVG`.
- **Codegen.** `StageIR.SlotType` has no 128-bit slot (`:88-100`), and every 16-byte case in `StageEmitter`, `GeneratedRegionStage` (`:107-148`), `VerifyingRegionStage` (`:327-332`) and `Capabilities` (`:40`) is rejected.
- **Execution.** `LiteralExpressionEvaluator` already fills `INT128` literals (`:86`, `:122`). `ExecutionParameters.of` and `ConstantExpressionEvaluator` have no 128-bit form. `AggregateFunction` keeps a 16-byte sum column for `SUM`/`AVG` (`:25-44`, `:109-111`). `AggregateMerge:206` rejects `FIXED_16`. `RowReferenceEvaluator` already represents `INT128` as `BigInteger` (`:76-91`, `:124`).
- **Keys.** `row.ValueForm.FIXED_16` exists and `FixedWidthValues` stores and gathers it (`:42`, `:143`, `:189`), but there is no 16-byte key type (`KeyType:13-26`), order key (`FixedWidthValues:415`, `OrderKeys:63-113`) or nested leaf.
- **Main and Python.** `ArrowExport:114-115` maps `INT128` to `d:38,0` zero-copy; `DECIMAL` and `UINT128` are unmapped (`:136-137`, `:298`). `NativeValueText:133-141` throws for all three types. `QueryParameters`, `ClientSession` and Python's `_parameter_values`/`_set_parameter` have no 128-bit or decimal path; Python rejects `int` beyond `INT64` (`connection.py:23-61`) and `Decimal` as unsupported (`test_execute.py:81`).
- **Fixtures.** Only the catalog fixture `typed-decl-db` declares decimals (`DECIMAL(18,3)`, `DECIMAL(38,10)`). No node-scan, CSR or expression fixture holds a 128-bit or decimal column. `tools/lbug_capi.py` has no `lbug_value_create_int128`/`_decimal` binding. The binder corpus marks `INT128` comparisons, keys and casts and `UINT128` literals unsupported (`corpus.yaml:995-1030`, `:1311`, `:1990`, `:2375-2387`).

Native facts at `v0.22.1` (code reading; task 1 re-verifies each through captures):
- **Types.**
  - Physical type by precision: ≤ 4 `INT16`, ≤ 9 `INT32`, ≤ 18 `INT64`, ≤ 38 `INT128` (`types.cpp:865-881`). Bare `DECIMAL`/`NUMERIC` is `DECIMAL(18, 3)` (`types.h:445`, `types.cpp:1434-1435`).
  - Type-name errors are `Only found 1 parameter for NUMERIC/DECIMAL type, expected 2`, `Precision of DECIMAL/NUMERIC must be a positive integer no greater than 38` and `Scale of DECIMAL/NUMERIC must be a nonnegative integer no greater than the precision` (`types.cpp:1431-1456`).
  - `int128_t` is `{uint64 low; int64 high}`, `uint128_t` is `{uint64 low; uint64 high}`.
- **Storage.**
  - `INT128`, and decimals through their physical type, use integer bit-packing (`column_chunk_data.cpp:97-138`). `UINT128` is always uncompressed, and its statistics are placeholders (`compression.cpp:1274-1285`, `:1323-1334`).
  - `getPackingInfo<int128_t>` (`compression.cpp:600-652`) uses a frame of reference only when all values share a sign and it saves a bit. The offset is min for positive values, max for negative ones, which also adds a sign bit. A minimum of `-2^127` or a width of 128 gives a full-width layout, which the metadata layer turns into `UNCOMPRESSED` (`column_chunk_metadata.cpp:160-162`).
  - The 128-bit packer (`bitpacking_int128.cpp`) writes 32-value chunks as one LSB-first bit stream over little-endian 32-bit words: value `i` occupies bits `[i·w, (i+1)·w)`. Widths 0, 32, 64, 96 and 128 are special-cased with the same layout.
  - A constant segment decodes from `metadata.min` as the physical type, all 16 bytes for `INT128` (`compression.cpp:528-548`).
- **Literals.** Integer literals are `INT64`, then `INT128`, then `UINT128` (`transform_expression.cpp:669-688`). There is no decimal literal; decimal text is `DOUBLE`.
- **Implicit casts and common types.**
  - Costs: `INT128` 103, `DECIMAL` 104, `DOUBLE` 105, `FLOAT` 110 (`built_in_function_utils.cpp:179-207`). Every integer up to 64 bits casts to `INT128`, `DECIMAL`, `FLOAT`, `DOUBLE`. `INT128` casts to `DECIMAL`, `FLOAT`, `DOUBLE`; `DECIMAL` to `FLOAT`, `DOUBLE`. Nothing casts to `UINT128`, and `UINT128` only to `STRING` (`:210-412`).
  - Decimal common types (`types.cpp:1752-1814`): see the binder delta. An integer's digit count is 3, 5, 10, 19 or 20; `INT128`, `UINT128` and floating types count 39, so they always give `DOUBLE`.
  - `INT128` with `UINT128` gives `DOUBLE`. `UINT128` with `UINT64` or `DOUBLE` has no common type (`:1643-1729`).
- **Arithmetic.**
  - 128-bit overloads use the checked `Int128_t`/`UInt128_t` operators. Messages: `INT128 is out of range: cannot add.`/`subtract.`/`multiply.`, `cannot negate INT128_MIN`, the `UINT128` forms, `Divide by zero.`, `Modulo by zero.` (`int128_t.cpp:201-371`, `int128_t.h:117`, `uint128_t.cpp:101-241`). `UINT128` negation wraps (`uint128_t.h:109-112`).
  - Decimal overloads exist for `+ - * %`, negate, abs, floor and ceil, not for `/`, which is commented out so `/` binds `DOUBLE` (`vector_arithmetic_functions.cpp:99-285`, `:209-215`).
  - Result types and checks (`:490-607`, `genericBinaryArithmeticFunc` `:720-765`): `+`, `-` and `%` cast both operands to the result type (`matchToOutputLogicalType`). `*` keeps operand types and computes in the result's physical type. A non-decimal operand takes the other operand's decimal type. `+`/`-`/`*` fail when `|result| >= 10^p`.
- **Casts** (`cast_decimal.h:20-130`):
  - To decimal: floats `(DST)(10^s · v ± 0.5)`, integers `(DST)(10^s · v)`; between decimals the rescale adds `±5 · 10^(k−1)` before dividing; decimal to integer rounds the same way; decimal to floating is `(DST)v / (DST)10^s`.
  - The range check runs after the `(DST)` narrowing, so a value that wraps inside the narrower physical type passes silently (P5).
  - Messages: `To Decimal Cast Failed: {} is not in {} range`, `Decimal Cast Failed: input {} is not in range of {}`, `Cast Failed: {} is not in {} range`, all `OverflowException`.
  - 128-bit casts: `Value {} is not within <T> range` (narrowing), `Cannot cast negative INT128 value {} to UINT128` (`int128_t.cpp:827`), `Cannot cast negative value to UINT128.` (`uint128_t.cpp:373`), `Value {} is not within INT128 range.` (`uint128_t.cpp:661`). `CastToInt128`/`CastToUInt128` ignore `tryCastTo`'s result for floating sources (`cast_functions.h:141-153`, P5).
  - `TO_INT128`, `TO_UINT128` exist; there is no `TO_DECIMAL`, and `TO_*` take no decimal argument (`vector_cast_functions.h:110-188`, `vector_cast_functions.cpp:1046-1120`).
- **Aggregates.** `SUM` over signed integers and `INT128` returns `INT128`, over unsigned integers and `UINT128` returns `UINT128` (`aggregate_function.cpp:36-56`). `AVG` returns `DOUBLE` through `long double`. `MIN`/`MAX` cover `INT128`/`UINT128` but not `DECIMAL`, and aggregate matching allows no implicit cast, so `SUM`/`AVG`/`MIN`/`MAX` over `DECIMAL` fail at binding (`types.cpp:1246-1253`, `built_in_function_utils.cpp:513-625`, P7).
- **Hash and ORDER BY.** A 128-bit value hashes as `murmurhash64(low) ^ murmurhash64(high)` (`hash_functions.h:111-118`). Decimals hash and sort by their physical type. The `INT128` order key is the high word with its sign bit flipped then the low word, and the `UINT128` key is high then low, both big-endian (`order_by_key_encoder.cpp:338-347`).
- **Value text.** `insertDecimalPoint` (`types.cpp:60-79`): scale 0 gives the integer; otherwise leading zeros are padded (`0.05`, `-0.005`). `Int128_t::toString` and `UInt128_t::toString` give plain decimal text.
- **Arrow.** `INT128` is `d:38,0`, `DECIMAL` is `d:p,s`, both in 16-byte slots; `UINT128` raises `UINT128 cannot be exported to arrow.` (`arrow_converter.cpp:153-191`, `:288-289`). Narrow decimals are copied through the `INT128` path without sign extension (`arrow_row_batch.cpp:461-463`, P4).
- **C API.** `lbug_value_create_int128` and `lbug_value_create_decimal(text, p, s)` with `bind_value`; `lbug_value_get_int128`, `lbug_value_get_decimal_as_string`. There is no `UINT128` binding (`lbug.h:288-324`, `value.cpp:321-370`, `:1023-1256`).
- **Primary keys.** `INT128`, `UINT128` and decimals of any precision may be primary keys (`bind_ddl.cpp:136-152`).

## Goals / Non-Goals

**Goals:**
- `DECIMAL`, `INT128` and `UINT128` are `QUERY` types with native values, names, types and errors on every tier.
- Native's 128-bit bit-packed, constant and uncompressed segments decode exactly in node and relationship property columns.
- One definition per operation and physical type feeds the interpreter kernels and fused stages, with no object per value, including for 128-bit results.

**Non-Goals:** the proposal's list. Also excluded:
- Zone-map pruning on 128-bit or decimal predicates: `PhysicalMapper.columnPredicate` keeps `INT64` and `DATE`.
- Primary-key lookups over these keys; such a key stays `SCAN` under the existing "Accepted index key matrix".
- Reproducing native's silent wraps (P5) and native's Arrow sign bug (P4).

## Decisions

### D1. Contract and support levels
- The maintainer changes `Types.java`: rows `DECIMAL`, `INT128` and `UINT128` to `QUERY`/`123`, and removes `TypeSupport.RESULT`; then updates `contract.sha256` (P2). The Arrow format column stays as it is, so `UINT128` remains `NOT_EXPORTABLE` (P6). No other contract file changes.
- With `RESULT` gone, `requireNotResultOnly` and its seven call sites are removed, and `TypeAdmission` admits decimal leaves.
- Every switch over `LogicalTypeId`, `PhysicalTypeId`, `KeyType`, `ValueForm` and `SlotType` gets explicit arms. Task 2.1 starts with an inventory of the type-switch and type-list sites from change 122's inventory, kept in `.agents-memory/123/`.

### D2. One 128-bit word library
- A new `common` class `Int128Math` holds the static, allocation-free 128-bit steps over `(low, high)` words: compare (signed and unsigned), add/subtract with carry, the high word of a product (`Math.multiplyHigh`/`unsignedMultiplyHigh` plus cross terms), division and remainder (Knuth D with 64-bit limbs, or `Long.divideUnsigned` when the divisor fits), overflow predicates, power-of-ten tables `10^0 … 10^38` as word pairs, and decimal text.
- The private helpers in `AggregateFunction`, `compat.ser.Int128` arithmetic and `FloatingScalars.int128ToDouble` move onto it, so there is one 128-bit implementation.
- Alternative: `BigInteger` on the execution path. Rejected, because it allocates per value.

### D3. Storage
- **Value forms.** `Column.pairing` maps `INT128`, `UINT128` and `INT128`-backed decimals to a new `ValueForm.WIDE` of width 16, signed except for `UINT128`. Narrow decimals pair as their physical integer (`ValueForm.INTEGER`, signed), so the existing codecs decode them unchanged.
- **Constant.** A `WIDE` constant keeps both 16 bytes of the statistic.
- **Bit-packing.** A new `Codecs.WideBitpacking` decodes the LSB-first 32-value chunk stream (Context) into the destination's two words, sign-extends from width `w` when the sign flag is set, and adds the offset with carry. Width, sign flag and offset are derived from the 16-byte statistics exactly as `getPackingInfo<int128_t>`, including the full-width rule. It reuses a per-codec `long[64]` scratch for one chunk. Per-value work is shifts and masks over two words, with no division.
- **Validation.** `UINT128` admits only `UNCOMPRESSED`. A `WIDE` bit-packed width above 127 is rejected before page reads, because native turns it into `UNCOMPRESSED`. `UINT128` statistics are never read.
- **CSR.** Relationship property columns use the same `Column.pairing` and `Codecs`. `CsrGroup` header admission is unchanged.

### D4. Binder values, types and overloads
- **Constants.** `BoundValue` gains `Uint128Value(long low, long high)` and `DecimalValue(long low, long high, LogicalType type)`, holding the scaled integer in two words for every precision. `bindLiteral` binds `UINT128` literals, and `UnsupportedLiterals` is deleted.
- **Type names.** `castTarget` parses `DECIMAL(p, s)`/`NUMERIC(p, s)` with native's errors and defaults (Context). The parser already passes the text through.
- **Common types.** `CastRules.tryGetMaxLogicalType` implements the decimal rules and the 128-bit mixed-sign rules. The comparison binder casts both operands to the common type.
- **Arithmetic.** A decimal overload's bind step computes the result type with native's `resultingParams` and chooses operand casts by `matchToOutputLogicalType`. This mirrors `genericBinaryArithmeticFunc`, including the integer operand taking the decimal type, and `*`'s binding error.
- **Casts.** `castTo` and the `TO_INT128`/`TO_UINT128` descriptors cover the numeric pairs native defines. `ConstantFolder` folds through the cast definitions (D5), raising native's messages with the binder's exception prefix.
- **Registry.** The 128-bit and decimal overloads are implemented, aggregates follow the binder delta, and `VERSION` becomes `…-change123`.
- **Parameters.** `ParameterValues.typeOf` maps `Int128Value` to `INT128` and `DecimalValue` to its type. The parameter signature includes precision and scale, so a different decimal type plans again.

### D5. Definitions and kernels
- **Word split.** Each 128-bit operation is a pair of definitions, `xxxLow` and `xxxHigh`, over operand words (kernel-emitter delta). The high-word definition takes the error sink when the operation can fail. Both call `Int128Math` qualified, which satisfies the checked shape. The interpreter generator writes the low word, then the high word, of the 16-byte slot. Division evaluates the quotient twice, once per word. That costs about twice a single division, but keeps the one-return shape. Alternative: an out-parameter `long[2]`. Rejected, because the checked shape forbids it, and a shared scratch would hide state from fused stages.
- **Decimals.**
  - Definitions are per physical type (`short`, `int`, `long`, word pair), not per precision or scale. They take the precision bound `10^p` and the rescaling factor as `long` (or word-pair) arguments. The interpreter kernel passes them from the bound type once per batch, and a fused stage inlines them as constants (D6).
  - `+`/`-`/`*` check `|r| < 10^p` after an overflow-free computation in the result width, as native does. Rescaling casts implement native's `±5 · 10^(k−1)` rounding. Narrowing checks the full value before narrowing (P5).
- **Comparisons and keys.**
  - 128-bit comparisons compare high words signed (`INT128`) or unsigned (`UINT128`), then low words unsigned.
  - Hash definitions are `murmurhash64(low) ^ murmurhash64(high)`.
  - Order-key normalization is two definitions, one per word: the high word gets a sign flip for `INT128`, the low word none.
- **Companions.** Failure methods build native's message, with decimal text from `Int128Math`, only on the failure path.
- **Version pin.** Only new lines are added.

### D6. Generated stages
- `SlotType` gains `INT128` and `UINT128`. A slot is two `long` locals named by the emitter, and loads and stores read and write two little-endian words.
- A narrow decimal uses the existing integer slot of its physical type. `valueSlotType` maps `DECIMAL` by physical type, so a precision of 18 or less never takes a 128-bit slot unless its operation's result type is 128-bit.
- Precision bound and rescaling factor are constants of the stage. The cache key already holds the logical types, and precision and scale are part of `LogicalType`.
- `VerifyingRegionStage` compares both words. A fused `CASE` with a 128-bit result stays scalar under "CASE forms that stay scalar", because `Capabilities` admits only fixed-width results up to 8 bytes; widening that is not needed for the gates.

### D7. Execution values and the oracle
- `ExpressionMapper.constant`, `ExecutionParameters`, `LiteralExpressionEvaluator` and `ConstantExpressionEvaluator` carry 128-bit and decimal constants as words, and fill 2-, 4-, 8- or 16-byte layouts.
- `RowReferenceEvaluator` implements the new types independently with `BigInteger`/`BigDecimal`: native's result types, rounding (`RoundingMode.HALF_UP` on the magnitude, which is half away from zero), range checks and messages. `RowReferenceEvaluatorIndependenceTest` keeps it free of the definitions.

### D8. Keys and aggregates
- **Keys.** `KeyType` gains `INT128` and `UINT128` (`FIXED_16`). Decimals use the key type of their physical type and are told apart by schema (hash-table delta). `KeyHashing`, `VectorKeyEquality`, `HashTable`, `AggregateMerge`, `OrderKeys.formOf`, `FixedWidthValues.encodeOrderKeys`, `KeyShape.orderableLeaf` and `NestedValues` get 16-byte and decimal arms.
- **SUM.** The existing 16-byte sum column holds signed or unsigned 128-bit sums. Unsigned inputs and `UINT128` accumulate with unsigned carry checks and native's `UINT128` message. Multiplicity multiplies through `Int128Math`, with an overflow check.
- **AVG** over the 128-bit types finalizes through the existing `X87.loadInt128`/`loadUInt128`.
- **MIN/MAX** over the 128-bit types fold through the D5 comparison definitions.

### D9. Client surfaces
- **Setters.**
  - `QueryParameters` gains `withInt128(String, BigInteger)` and `withDecimal(String, BigDecimal)`, with the precision and scale rule of the client-session delta.
  - `ClientSession` gains `setInt128(handle, name, low, high)` and `setDecimal(handle, name, low, high, precision, scale)`, primitive-in as the session rule requires.
  - `MainContracts.CLIENT_PARAMETER_TYPES` names the new types.
- **Arrow.**
  - `ArrowExport` maps `DECIMAL(p, s)` to `d:p,s`. Precision above 18 is zero-copy. Narrower decimals are widened into a 16-byte result buffer with sign extension, counted under a new `DECIMAL_WIDENING` copy reason (P3).
  - `UINT128` stays unmapped, and preparation fails with the existing diagnostic (P6).
  - `ResultStreamReader` and `ResultBatch.getBigDecimal` read decimals back.
- **Value text.** `NativeValueText` renders `INT128`, `UINT128` and decimals with native's text, through `Int128Math`.
- **Python.**
  - `_parameter_values` maps `int` beyond `INT64` to `INT128` and `decimal.Decimal` to `DECIMAL` (P8). `_bridge._set_parameter` gains the `int128` and `decimal` kinds, passing words as two Python `int`s.
  - `_output.py` already writes decimals; its scale-0 path covers `INT128`.

### D10. Fixtures
- **Node-scan.** A fixture database `exact-db` is built with the released CLI (`CALL threads=1`, `header=false`, change 122 I6). It has:
  - node tables whose chunks give every case of the coverage requirement: `INT128` packed at widths below 64, between 64 and 127, with positive and negative frames of reference, with mixed signs, constant with a non-zero high word, and uncompressed through `-2^127`; `UINT128` with nulls; decimals of precisions 4, 9, 18 and 38, each bit-packed with negative values and constant;
  - a relationship table with the four property kinds of the CSR delta;
  - an `INT128` primary-key table, to show the index stays `SCAN`.

  The manifest records each segment's codec, width, sign flag and offset, values as decimal text from `lbug_value_get_int128`/`_get_decimal_as_string`, and an `ORDER BY` capture.
- **Binder corpus.**
  - A schema `exact-types` is added, with a catalog fixture `exact-types-schema-only-db`.
  - `tools/lbug_capi.py` gains `lbug_value_create_int128`/`_create_decimal` with `bind_value`.
  - The existing `unsupported-int128-*`, `unsupported-uint128-literal`, `arith-int128-unsupported`, `list-of-int128-unsupported` and 128-bit cast entries are re-intended to their native captures.
- **Expression fixture.** Tables `X_INT128`, `X_UINT128` and decimal tables of each physical width hold the pairs of the scalar-engine delta. Every operator and cast pair is captured as a value (decimal text) or an error message. The P5 inputs carry the `beyond-native` intent with native's value recorded.
- **Arrow capture.** A `liblbug` Arrow export of negative narrow decimals settles P4.
- **Provenance.** A new `fixtures/native-v49/provenance/exact-numeric-native-facts.md` records the Context's native facts with commands and captured output.

## Plan findings for the maintainer gate

- **P1. Scope beyond the draft's capability list.** As in change 122, the work reaches the catalog, CSR columns, codegen, the processor's key and aggregate specs, the client session and Python. The proposal was amended to fifteen capabilities, with the type's functions and non-goals made explicit. Recommended: approve the amended proposal.
- **P2. Contract edit and removal of `RESULT`.** D1 changes three `Types.java` rows and removes one `TypeSupport` constant, which change 42.1's risk section anticipated. The contract-surface delta pins exactly that, and the binder delta removes "Result-only types are never inputs". Recommended: the maintainer makes the edit and updates `contract.sha256`.
- **P3. Decimal export copies, against AGENTS.md.** AGENTS.md says "Export must not copy fixed-width or offsets+data buffers". Native exports every decimal as 16-byte `decimal128`, but execution keeps native's 2-, 4- and 8-byte physical types. Options:
  - (a) widen precision ≤ 18 to `decimal128(p, s)` with a counted copy, which keeps native's schema;
  - (b) export precision 5–9 and 10–18 zero-copy as Arrow `decimal32`/`decimal64` (`d:p,s,32`/`d:p,s,64`, supported by the pinned pyarrow 26), widening only precision ≤ 4;
  - (c) store narrow decimals in 16 bytes during execution. Rejected, because it contradicts "Decimal values are scaled integers" and the fused-stage rule.

  Recommended: (a), with an explicit maintainer exception to the no-copy rule for decimal widening. Native-equal schemas matter more than the copy, and the copy is counted and reported. The arrow-export delta is written for (a). Implementation must not start before this is decided.
- **P4. Native exports negative narrow decimals wrongly (inferred).** Native copies 16 bytes from a `Value` whose upper bytes are zero for precision ≤ 18, so -1.5 as `DECIMAL(4, 1)` would export as a large positive number. Ladybug4j exports the correct value. Recommended: confirm with the D10 capture and record an I-note; do not reproduce the bug.
- **P5. Native's silent wraps.** Native narrows before its range check in integer → decimal and decimal → decimal casts, and ignores the failure of floating → `INT128`/`UINT128`. Some out-of-range inputs then give wrapped or undefined values. Recommended: fail with native's range message, as change 122's P3 did, and record native's value in the expression fixture with the `beyond-native` intent.
- **P6. `UINT128` is `QUERY` but not exportable.** Native cannot export `UINT128` to Arrow, and Ladybug4j returns results only through Arrow. So `RETURN SUM(n.u32)` binds and runs, but cannot be returned without a cast (`CAST(… AS DOUBLE)`, `TO_INT128`). The class description of `QUERY` says "returned". Options:
  - (a) keep native parity: export fails at prepare, and the support matrix states it;
  - (b) export `UINT128` as `decimal256(39, 0)` with a widening copy, beyond native, which also changes the contract's Arrow column for `UINT128`.

  Recommended: (a), as the deltas are written; revisit if users need unsigned sums returned directly.
- **P7. No decimal aggregates.** Native defines `SUM`, `AVG`, `MIN` and `MAX` over neither `DECIMAL` nor any implicit cast for aggregates. Recommended: reproduce native's binding error, confirmed by the corpus capture in task 1.2. If native does bind them, stop and amend the binder and hash-aggregate deltas.
- **P8. Parameter type for `BigDecimal`/`Decimal`.** Native's C API takes an explicit precision and scale. The native Python API is not in the checkout (submodule not initialized), so its mapping cannot be read. Recommended: the deltas' rule (scale `max(scale, 0)`, precision `max(digits, scale, 1)`, at most 38), and Python `int` beyond `INT64` as `INT128`. `UINT128` parameters stay out (proposal non-goal).
- **P9. `INT128_MIN / -1` and `INT128_MIN % -1`.** Native's behavior is not evident from the source. Recommended: capture it. If native wraps or crashes, fail with `INT128 is out of range: cannot divide.`-style text taken from native's operator, and record an I-note.
- **P10. `ABS`, `FLOOR` and `CEIL` stay out.** Native has decimal-specific overloads, but change 122's P2 left the numeric functions without an owner. Recommended: keep them with that unassigned numeric-function change.
- **P11. `TO_INT64(decimal)` and other `TO_*` over decimals.** `TO_*` has no decimal overload, but `DECIMAL` casts implicitly to `DOUBLE`, so native may bind through `DOUBLE`. The binder delta defers to the capture. Recommended: accept the capture, whichever it is.

## Risks / Trade-offs

- [128-bit division per word doubles its cost] → division is rare in the target workloads. Its kernel is measured with the GC profiler in a smoke JMH case. If it matters, a fused stage can share the quotient between the two inlined definitions through common-subexpression elimination by C2, because both are pure.
- [Decimal operations multiply the definition count (4 physical widths × operators × casts)] → the definitions are scale-generic (D5), and the cast matrix is emitted from a width template, as in change 121, and committed as source. The existing generated-interpreter class and bytecode budgets bound it.
- [Native's frame-of-reference rules for `int128` are subtle (`unsignedAbs` saturation, extra sign bit for negative offsets)] → derive the packing info with a direct port of `getPackingInfo<int128_t>`, and check it against every manifest segment's recorded width, sign flag and offset before decoding values.
- [Removing `RESULT` touches the binder's input gate in seven places] → the gate disappears entirely. The tests that pinned `RESULT` are rewritten to the new `QUERY` behavior, and the binder corpus re-intends the old `unsupported-int128-*` entries to native captures.
- [The widening export copy for narrow decimals (P3)] → it is counted per column under its own reason, bounded by the result size, and visible in client profiles.
- [Rounding mode confusion: decimal casts round half away from zero, floating → integer casts round half to even] → each lives in its own definition, and the expression fixture pins ties for both.

## Implementation notes

- **I1. Maintainer gate, 2026-11-11.** P2 approved: the maintainer edits `Types.java` and `contract.sha256` as D1 describes. P3 option (a) accepted: precision ≤ 18 decimals are widened to `decimal128(p, s)` at export with a counted `DECIMAL_WIDENING` copy, an explicit maintainer exception to the AGENTS.md no-copy export rule. P6 option (a) accepted: `UINT128` stays `NOT_EXPORTABLE`, as in native.
- **I2. Binder captures (task 1.2) confirm P7, P9 and P11 and contradict four delta scenarios.** The 80 `exact-*` corpus entries and 21 re-intended entries (now `bound`) are captured. Confirmed: `SUM`/`AVG`/`MIN`/`MAX` over `DECIMAL` fail at binding (P7); `INT128_MIN / -1` and `% -1` fail with `INT128 is out of range: cannot negate INT128_MIN` (P9); `TO_INT64(n.d)` and the other `TO_*` bind through `CAST(n.d, DOUBLE)` (P11). Further native facts: a decimal and an `INT128` operand of `+` bind the decimal overload (`+(CAST(n.d, DECIMAL(19, 4)),CAST(n.h, DECIMAL(19, 4)))`), while their comparison binds `DOUBLE`; `UINT128` explicitly casts to every integer and decimal type; `UINT128` arithmetic binds only with `UINT128` operands; a literal below `INT128` fails with `Could not convert "…" to UINT128.`; parameters are not folded, so an overflow over a parameter fails at execution. Contradictions, awaiting the maintainer:
  - (a) Native rejects `COUNT` over `DECIMAL` with `Function COUNT did not receive correct arguments`, against the binder scenario "No decimal aggregate" (`COUNT` binds with type `INT64`) and the proposal ("no aggregate over `DECIMAL` except `COUNT`"). `COUNT` over `INT128` and `UINT128` binds.
  - (b) Native's `+`/`-` scale adjustment always gives scale `max(s1, s2) + 1` below precision 38, so `DECIMAL(4, 2) + DECIMAL(4, 2)` is `DECIMAL(5, 3)`: -1.10 + 2.25 is 1.150, against "Exact decimal results" (1.15 as `DECIMAL(5, 2)`).
  - (c) For the same reason the integer digits never grow: `99.99 + 0.01` over `DECIMAL(4, 2)` fails with `Decimal Addition result is out of range`, and no `DECIMAL(4, 2)` operands give a `DECIMAL(5, 2)` sum, against "Precision overflow". `99.9 + 0.1` over `DECIMAL(4, 1)` gives 100.00 as `DECIMAL(5, 2)`.
  - (d) Native's `*`, `/` and `%` negate negative operands first, so any of them with an `INT128_MIN` operand fails with `cannot negate INT128_MIN`, including `INT128_MIN * 1`, `* 0`, `/ 1` and `% 3`. This is against "Carries and overflow" (`-2^127 * -1` fails with the multiply message) and the requirement text "SHALL compute exactly".
  - (e) Wording only: in "Decimal comparisons across scales", the `DECIMAL(10, 2)` = `INT32` comparison casts both operands to `DECIMAL(12, 2)`, not only the `INT32` one.
- **I3. Maintainer decisions on I2 and the remaining plan findings, 2026-11-11.** (a) `COUNT` over `DECIMAL` binds and returns `INT64`, beyond native; the corpus entry `exact-aggregate-decimal-count` records native's binder error with the `beyond-native` intent, and the binder generator accepts `binder-error` as a native failure for that intent. (b)–(e) follow native, and the scalar-engine and binder deltas are amended to native's values. P1, P4, P5, P8 and P10 are accepted as recommended.
- **I4. Expression captures (task 1.3).** P4 is confirmed: native exports `-1.5` as `DECIMAL(4, 1)` with the bytes `f1ff` followed by zeros. The generator now checks every exact result against reference rules and records native results that differ as `exact-cast-beyond-native`/`exact-arith-beyond-native`, with the value Ladybug4j returns or `fail`. Following P5, these are: integer → decimal and decimal → decimal wrapping in a narrow physical type; floating → `INT128`/`UINT128` ignoring the failed range check; decimal → unsigned integer wrapping through an unsigned intermediate (`DECIMAL(9, 3)` `-0.001` → `UINT64` gives 18446744073709551, Ladybug4j 0); floating → an `INT128`-backed decimal rounding twice (`CAST(1.0 AS DECIMAL(38, 0))` is 2, Ladybug4j 1); and `UINT128` `(2^128 − 1) + (2^128 − 1)`, which wraps to `2^128 − 2` where Ladybug4j fails with the add message. Three native failures contradict the scalar-engine delta, awaiting the maintainer; the fixture currently reproduces them:
  - (f) `INT128` `-` fails with `cannot subtract.` whenever the exact result is `INT128_MIN` (`int128_t.cpp:193`): `INT128_MIN - 0` and `-1 - INT128_MAX`. This is against "128-bit arithmetic is checked" ("SHALL compute exactly").
  - (g) Every decimal with precision above 18 cast to `UINT128` fails with `Value 340282366920938463463374607431768211455 is not within INT128 range.`, even 0.
  - (h) A negative decimal cast to `UINT128` fails with `Cannot cast negative value to UINT128.` even when it rounds to 0, such as -0.01.

  (g) and (h) are against "Decimal cast evaluation", which divides by `10^s`, rounds, and fails only out of range.
- **I5. Maintainer decisions on I4, 2026-11-11.** (f), (g) and (h) reproduce native's failures. The scalar-engine delta adds the `INT128_MIN` subtraction rule and the requirement "Decimal casts to UINT128", and the expression fixture's reference rules already encode them.
- **I6. `Int128Math` scope (task 2.2).** `common.types.Int128Math` holds the 128-bit word steps; `AggregateFunction`'s private checked add and `multiplyHigh128` now call it. `compat.ser.Int128` has no arithmetic to move. `FloatingScalars.int128ToDouble` stays in `function`: it is the `INT128` → `DOUBLE` cast definition built on `CastDefinitions`' 64-bit conversions, which `common` cannot reach, and moving it would duplicate them. `UINT128` maps to the 16-byte fixed-width layout.
- **I7. `exact-db` (task 2.3).** Native's all-negative frame-of-reference branch of `getPackingInfo` is unreachable for `int128_t`, as change 121 found for the narrower integers: `(U)(min − max)` is never small when `min < max`. So all-negative `INT128` values pack like a mixed-sign range, with a sign flag and no offset (`h_neg`, width 92). The only frame of reference is over positive values (`h_for`, width 13, offset `2^100`). The node-scan delta's "Packed widths and offsets" scenario is reworded to match; D10's "positive and negative frames of reference" means this. The fixture holds widths 9, 10, 13, 15, 18, 31, 61, 91, 92, 96 and 101, the `INT128_MIN` and 128-bit-range fallbacks to `UNCOMPRESSED`, 16-byte constants, `UINT128` (always `UNCOMPRESSED`), the relationship properties, the `INT128` key table and the `ORDER BY` captures, which equal numeric order for every exact type.
- **I8. Contract edit (task 2.1), 2026-11-11.** The maintainer authorized the agent to make the D1 edit. `Types.java` now has `DECIMAL`, `INT128` and `UINT128` as `QUERY`/`123`, with their Arrow columns unchanged, and `TypeSupport.RESULT` is removed. Only the `Types.java` line of `contract.sha256` changed. `ExpressionBinder.requireNotResultOnly` and its ten call sites are gone. `TypeAdmission` admits a `DECIMAL(p, s)` leaf under the `DECIMAL` row. `TypesTest` and `ArrowExportTest` were rewritten to the new classes.
- **I9. Storage (task 2.4).**
  - `Column.ValueForm.WIDE` (16 bytes) pairs `INT128`, `UINT128` and `INT128`-backed decimals. A narrower decimal pairs as its signed physical integer.
  - `Codecs.openWide` admits only `UNCOMPRESSED` for `UINT128`. Its failure names the codec and the column; a `CONSTANT` declaration over pages already fails the zero-page rule.
  - For signed 16-byte values `Codecs.openWide` also admits a 16-byte constant, and `WideBitpacking`, which reads each value as two words from at most 17 bytes of the page's bit stream. `wideBitpackInfo` ports `getPackingInfo<int128_t>`, and a full width is rejected before page reads.
  - 16-byte statistics never feed the 64-bit bounds.
  - `ExactScanFixtureTest` scans every `exact-db` node column against native's text. The relationship-property scenario of the CSR delta is verified end to end in task 6.1 against `api-captures.json`, as change 122 did, because `CsrFixtures` opens only CSR-manifest databases.
  - The wide scan budget test pins the `DataChunkPool` retention ceiling: seven 16-byte columns exceed the default, which would discard the pooled slot on every batch.

- **I10. Definitions and descriptors (task 3.1).**
  - `Int128Definitions` holds the 128-bit comparisons, arithmetic and casts, and `DecimalDefinitions` the decimal arithmetic and casts. `HashDefinitions.hashInt128` and the four `OrderKeyDefinitions.normalize(U)Int128High/Low` word definitions complete the row operations. A 128-bit result is a `…Low`/`…High` pair. A descriptor with an `INT128` or `UINT128` output names the pair's common prefix, and `KernelDescriptor.wideOutput()` marks it.
  - The decimal constants are a new descriptor field, `List<KernelConstant>` (`BOUND`, `FACTOR`, their `_LOW`/`_HIGH` words, `SOURCE_SCALE`). They are trailing `long` arguments after the value arguments. `KernelDescriptors.constants(descriptor, source, result)` derives their values from the bound logical types. A constant is two words when the decimal it describes is `INT128`-backed. A failure method reads `p` and `s` back from the bound and factor through `Int128Math.powerOfTenExponent`.
  - Decimal kernels whose physical inputs collide with the integer kernels are new internal implementations, which no registry overload names: `DECIMAL_ADD`, `DECIMAL_SUBTRACT`, `DECIMAL_MULTIPLY`, `DECIMAL_UPSCALE`, `DECIMAL_DOWNSCALE` and `CAST_FROM_DECIMAL`. The expression mapper refines a bound `+`, `-`, `*` or cast to them from the operand types (task 4.1). `KernelDescriptors.lookup(implementation, inputs, output)` picks the result width. `CAST_TO_INT128`, `CAST_TO_UINT128` and `CAST_TO_DECIMAL` are registry implementations.
  - A decimal's comparison, `%`, negation, hash and order key reuse its physical integer type's definitions. Its stored integers stay below `10^38`, so the integer-only failure branches (`MIN / -1`, an `INT128_MIN` operand) cannot trigger.
  - Decimal `*` has no failure method. Its result precision is `p1 + p2 + 1`, so `|a·b| < 10^(p1+p2)` always fits. The scalar-engine sentence about `Decimal Multiplication Result is out of range` describes an unreachable branch.
  - Messages where native fails only through a wider intermediate follow native's 128-bit operations: an `INT128` source → decimal fails with `cannot negate INT128_MIN` or `cannot multiply.` before the range check; a `UINT128` source fails with `UINT128 is out of range: cannot multiply.`, or with `Value … is not within INT128 range.` for an `INT128`-backed target; floating → an `INT128`-backed decimal fails with `INT128 is out of range` beyond ±2^127, and NaN fails with the `To Decimal` message; a negative `INT128` → unsigned narrow cast within -2^64 fails with `Cast failed. Cannot cast … to unsigned type.`.
  - Floating → `INT128`/`UINT128` has no native failure (P5). Ladybug4j fails with `Value <%f> is not within INT128 range.` and `… UINT128 range`, by analogy with the narrowing messages.
  - `Int128Math` gains native's two-step `toDouble`/`unsignedToDouble`, truncating `fromDouble…` conversions, `magnitudeBelow` and `powerOfTenExponent`. `FloatingScalars.int128ToDouble` now delegates to `Int128Definitions.castInt128ToDouble`, so the conversion has one implementation in `common`, superseding I6's last point.
  - The definitions were produced once from the per-width combinations and are maintained as source. `ExactDefinitionsTest` runs every `exact-*` fixture record through them by name: values, native messages, and the beyond-native outcomes. It also checks seeded 128-bit words against `BigInteger` and random decimal rescales against `BigDecimal`. The version pin appends the new lines; every earlier line is unchanged.
- **I11. Row oracle and interpreter kernels (task 3.2, part of 4.1).**
  - `RowReferenceEvaluator` holds `INT128` and `UINT128` values as `Int` and decimals as `BigDecimal` at the type's scale; an `INT128` literal is now an `Int`, not a bare `BigInteger`. The exact semantics live in the package-private `ExactReference` beside it:
    - native's result types from the bound expression;
    - exact results with range checks;
    - native's messages, including those from native's 128-bit intermediates;
    - native's two-step 128-bit → `DOUBLE` conversion, implemented with `BigDecimal`.
  - `ExactReferenceTest` runs the oracle over every `exact-*` arithmetic, negation and cast record. `RowReferenceEvaluatorIndependenceTest` also checks that both files avoid `Int128Definitions`, `DecimalDefinitions`, `Int128Math` and `CastDefinitions`.
  - Adding the descriptors made the build-time interpreter generator meet 128-bit types, so its part of task 4.1 is done here:
    - two-word operand loads;
    - `out.setInt128` stores of `resultLow`/`resultHigh`;
    - `KernelEmitter` renders the `Low` definition and then the `High` definition, the failure belonging to `High`, under the propagating rule only;
    - a kernel with constants is built per evaluator from `KernelDescriptors.constants`, with `final` fields that are read into locals once per batch;
    - the generated lookup is keyed by implementation, inputs and output type.
- **I12. Registry (task 3.3).**
  - `VERSION` is `…-change123`.
  - `+ - * / % NEGATE` over `INT128` and `UINT128`, and the decimal overloads of `+ - * % NEGATE`, are implemented. A decimal overload's result type comes from the binder.
  - The comparisons over `INT128`, `UINT128` and `DECIMAL` are implemented. `TO_INT128` and `TO_UINT128` are registered over the numerical sources.
  - The internal `CAST` set gains the casts to, from and between decimals.
  - `SUM` and `AVG` are implemented over every integer type: an unsigned width sums to `UINT128`. `MIN`/`MAX` over the 128-bit types follow from their `QUERY` support.
  - `KERNEL_INTEGERS` keeps the widths up to 64 bits, because `isKernelInteger`'s callers assume them. A separate `WIDE_INTEGERS` list adds the 128-bit types. `IntegerRanges.unsigned` now counts `UINT128` as unsigned.
  - `COUNT` over a decimal is not in `COUNT`'s overload list, because native's mismatch messages enumerate that list. It is the internal pair `FunctionRegistry.COUNT_DECIMAL`/`COUNT_DISTINCT_DECIMAL`, which only the binder's decimal special case reaches (I3).
  - `KernelDescriptors.forTypes(implementation, logical inputs, logical output)` chooses a kernel from bound types, refining decimal `+ - *` and decimal casts to the I10 implementations. `KernelDescriptorsTest` resolves every decimal overload through it, for each physical width and both scale directions, and every descriptor still has exactly one registry route.
- **I13. Binder (task 3.4).**
  - `BoundValue` gains `Uint128Value` and `DecimalValue`, with every switch updated: folding, the zero/one identity literals (`UINT128` counts, decimals do not, as native), parameter types, the planner's Boolean folding, the optimizer's literal ranges, zone-map predicates, and the mapper's runtime constants. A narrow decimal constant takes its physical width's primitive.
  - `UINT128` literals bind, and `UnsupportedLiterals` with its catalog entry is deleted. An out-of-range literal keeps the parser's native `ConversionException`.
  - The parser's `NEGATE` span now ends with its operand's source text, so `-(…)` includes the closing parenthesis.
  - `castTarget` ports `parseDecimalType`, including `strtoll(…, 0)`.
  - `CastRules` ports `tryCombineDecimalTypes` and `tryCombineDecimalWithNumeric`. Its `hasImplicitCast` lets decimals through to native's numerical-to-numerical rule. Comparisons with a decimal operand combine complete types.
  - The decimal arithmetic bind step ports `genericBinaryArithmeticFunc`, including `*`'s precision error.
  - `COUNT` over a decimal binds to the internal overload (I12).
  - Casts among the integer, 128-bit, decimal and floating types go through the internal `CAST` overloads. The old `INT128`-constant folding shortcut is gone. Constants fold through `function.scalar.ExactScalars`, which calls the definitions. It uses the widest definition whose results and messages are identical for narrower operands, so folding needs only a few dozen call sites.
  - Parameters: `INT128` and `DECIMAL(p, s)`. A `UINT128` parameter stays rejected, as native has no such bind.
  - The corpus harness reads the `exact-types` schema, the `INT128`/`DECIMAL` parameter forms and a decimal column's type text. It compares an out-of-range literal's parser error like a binder error. It leaves aggregate values to execution tests, and accepts a successful bind for an execute-phase overflow over a parameter, which execution raises.
  - All corpus entries agree, and the 30 benchmark goldens changed only in their registry version line.
  - `ExactNumericBindingTest` covers the binder-delta scenarios over an in-memory catalog. To support it, `TestCatalog` admits `INT128`/`UINT128` properties, and `InMemoryTables.withPropertyType` takes a decimal's physical type from the complete type.
  - Tests that pinned the pre-123 limits now assert the new behavior.
- **I14. Maintainer decisions on the phase 3 report, 2026-11-11.**
  - Ladybug4j need not copy questionable native behavior. `COUNT` over a decimal is therefore an ordinary registered overload, `DISTINCT` and plain, appended after native's `COUNT` overloads, which supersedes I12's internal pair and the binder's special case. A `COUNT` argument mismatch now lists the two decimal overloads last. The binder delta says so, and `FunctionMatcherTest` and the corpus harness add those two lines to native's captured message (`count-mismatch-arity`).
  - Decimal `*` stays unchecked (I10).
  - The floating → 128-bit failure messages (I10) are accepted.
  - The `NEGATE` span fix (I13) is accepted.
  - The early interpreter-kernel work (I11) is accepted. The existing 16-byte support was deliberately minimal and served `SUM` over `INT64` (an `INT128` result). It may change, as long as `SUM` over `INT64` keeps working.
- **I15. Execution and generated stages (tasks 4.1 and 4.2).**
  - The physical mapper chooses a call's kernel with `KernelDescriptors.forTypes` whenever an operand or the result is a decimal. A function description may therefore pair a registered overload with the refined decimal kernel; `ScalarImplementation.evaluates` states which refinements serve which registered implementation.
  - Literals, parameters and folded constants carry `UINT128` as its words and a decimal as its scaled integer in its physical width's wrapper. `ExecutionParameters` accepts the words of a 128-bit parameter.
  - `StageIR` nodes and columns carry the complete logical type. D6 says the cache key "already holds the logical types". It did not: the canonical form held physical types only. The canonical form now appends a decimal's precision and scale to every decimal column and node, and the values of a decimal kernel's constants to its call. Two regions that differ only in a decimal's precision or scale therefore get different keys. The emitter passes the constants to the inlined definition as `long` literals. They are type facts, not literal values, so no constant slot holds them.
  - Two-word values: the `INT128` and `UINT128` slot types, `StageConstants.highAt`, `StageFrame.batchHigh` for flat values, `VectorOps.int128LowAt`/`int128HighAt`/`setInt128` (helper version 5), and `<result>Low`/`<result>High` locals. `VerifyingRegionStage` compares both words. A `CASE` with a 128-bit result stays scalar with its own stated reason.
  - The codegen delta scenario "Decimal filter and projection" said the sum runs over `DECIMAL(12, 4)`. Under I3(b), native's sum type of `DECIMAL(9, 2)` and `DECIMAL(9, 4)` is `DECIMAL(12, 5)`, so the scenario now names that type, and its constant 100 is the comparison's rescaling of `d`.
  - Test infrastructure: `InMemoryColumn` freezes `INT128`, `UINT128` and decimal properties; `RandomBatch` generates them with carries, extremes and ties; `RegionHarness` writes and renders 16-byte values.
- **I16. Keys and aggregates (tasks 4.3 and 4.4).**
  - `KeyType` gains `INT128` and `UINT128` (`FIXED_16`). A decimal key is the key type of its physical width, so a precision above 18 is an `INT128` key; nested schemas keep the complete decimal type, so precision and scale still separate schemas.
  - The hashing, equality, hash-table, aggregate-merge and nested-leaf arms all call `HashDefinitions.hashInt128` and the `Int128Definitions` comparisons. An order key of 16 bytes encodes as 17 bytes: the null flag, then the normalized high word and the low word, both big-endian.
  - `OrderKeys.formOf` takes the complete type, so a decimal key has the form of its physical width. The physical mapper's aggregate check and state layout now take an argument's physical type from its complete type; before, `COUNT(DISTINCT)` over a decimal failed in the mapper.
  - `SUM` over any unsigned type accumulates through unsigned 128-bit arithmetic, which is checked and fails with native's `Overflow exception: UINT128 is out of range: cannot add.`. `SUM` and `AVG` over the 128-bit types add row by row, with the multiplicity product checked first. So overflow is detected in native's processing order. `SUM` over `INT64` keeps its batch-total path unchanged.
  - The pipeline fixture's `aggregateEdgeValues` gains `typedValues` and `typedOverflows`, captured through the released `liblbug`, with each list element cast on its own. A literal list that mixes a value above the `INT128` range with small values loses the large value in native's list type, so a cast of the whole list is no test.
  - Native fails `(2^128 − 1) + 1` with the `UINT128` add message, but its check misses `(2^128 − 1) + (2^128 − 1)`, which wraps to `2^128 − 2`. Ladybug4j fails that sum too, as it does the scalar `+` under I4. The manifest records it with `ladybug4j: "fail"`.
- **I17. Client surfaces (task 5.1).**
  - The main-spec requirement "Zero-copy and counted copies" named `BOOL` packing as the only export copy, which contradicted I1's decimal widening. The maintainer approved, on 2026-11-11, a MODIFIED copy of that requirement in the arrow-export delta. It adds the widening of decimals of precision 18 or less, counted under the new `CopyReason.DECIMAL_WIDENING` (stable code 7), and the scenario "Decimal widening is counted". `MemoryMetrics.Snapshot` gains `decimalWideningCopyBytes`, and the memory status counts the widened bytes among export copied bytes, not interop bytes.
  - `ArrowExport.mapping(LogicalType)` gives a decimal its own `d:p,s`. The bare `DECIMAL` mapping, which the support matrix reads, has the format `d:p,s`, no Arrow type and the copy class `DECIMAL_WIDENING`.
  - `DECIMAL` and `UINT128` leaves inside nested values have no export. Nested values cross without a copy, and a narrow decimal leaf would need its own widening. `requireExportable` rejects such a column at prepare with the Arrow-export diagnostic. An `INT128` leaf exports as the same 16 bytes.
  - The client-session delta's rule gave `BigDecimal("0.05")` precision 2: one digit in the scaled integer 5, and scale 2. Its scenario said `DECIMAL(3, 2)`. On 2026-11-11 the maintainer accepted the rule, so the scenario now says `DECIMAL(2, 2)`, and the requirement states that `digits` counts the digits of the scaled integer. Python's `decimal.Decimal` follows the same rule, using the digits and exponent of `as_tuple()`.
- **I18. Fat-jar budget, 2026-11-11.**
  - The exact-type interpreter kernels added 454 classes, about 600 KB compressed. That made `ladybug4j-0.1.0-all.jar` 11,176,498 bytes, over the 10,485,760-byte budget.
  - The maintainer accepted raising `fat-jar-budget-bytes` in `runtime-dependencies.json` to 11,796,480: the measured size plus 5%, rounded up to 64 KiB, the change 35.2 rule. `build-manifest.json` was regenerated.
