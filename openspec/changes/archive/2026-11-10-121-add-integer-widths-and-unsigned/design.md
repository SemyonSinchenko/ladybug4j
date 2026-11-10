# Design

## Context

See proposal.md for motivation and scope. Change 120 is archived. An inspection on 2026-11-10 found the starting points below. Java paths are under each module's main package; native paths are under `ladybug/` at `v0.22.1`.

Starting points in Java:
- **Contract.** `Types.java:27-40`:
  - `SERIAL` is `CATALOG` (provenance `06`).
  - `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16` and `UINT8` are `SCAN` (`07`).
  - `INT64` and `DATE` are `QUERY` (`19`); `INT128` is `RESULT` (`42.1`); `UINT128` is `CATALOG`.
  - `NativeFormat.IndexKeyType` (`:263-267`) holds `INT64`, `DATE` and `STRING`.
- **Storage.**
  - `Codecs.open` (`:105-186`) already decodes widths 1–8, signed and unsigned, with native `getPackingInfo` and sign extension (`:624-625`).
  - `Column.pairing` (`:571-646`) pairs every integer width but rejects `SERIAL` with `INT128`.
  - `IndexKeyEncoding.of` (`:60-80`) selects by physical code, so a `SERIAL` key (physical `INT64`) already maps to the `INT64` row. `INT32` keys that are not `DATE` and every other width map to rejected forms.
  - No fixture has a `SERIAL` column. The narrow and unsigned widths exist only in the CSR-scan fixture `graph-values-db`, table `S` (`tools/generate-csr-scan-fixtures.py:1488-1502`).
- **Parser.** `Transformer.java:923-925` throws `UnsupportedSyntax.CAST` (88). The corpus pins `unsupported-cast` (`parser/corpus.yaml:650-654`).
- **Binder.**
  - `TypeAdmission.admitsLeaf` (`:414-417`) requires `QUERY` for query use.
  - Literals bind as `INT64` or `INT128` (`ExpressionBinder.bindLiteral`, `:1353-1386`).
  - `implicitCast` (`:1412-1445`) and `CastRules` (`:27-899`) already carry native's cost table, including `joinDifferentSignIntegrals` (`:850`). `forceCast` (`:1452-1478`) folds only `INT32` literal → `INT64` and `STRING` literal → `DATE`; everything else is `LBJ-binder-unsupported-casts`.
  - `BoundValue` (`:18-97`) has no narrow integer variant.
- **Registry.**
  - `FunctionRegistry.comparison` (`:518-555`) implements an overload iff its type is `QUERY`, so raising support turns comparisons on by itself.
  - `numerical()` (`:476-498`) implements arithmetic only for `INT64`.
  - `sumOrAvg` (`:979-1001`) and `minOrMax` (`:1008-1027`) are `INT64`-only and `QUERY`-gated respectively.
  - RANGE (`:675-682`) is `INT64`-only. No `CAST` or `TO_*` descriptor exists.
- **Kernels.**
  - `ComparisonDefinitions`, `ArithmeticDefinitions` and `OrderKeyDefinitions` cover `INT64`, `INT32` and `BOOL`.
  - `KernelDescriptors` is keyed by physical type (`:88-93`, `:943-971`), so a logical `INT32` would reuse the signed `DATE` kernels and a `UINT32` would wrongly reuse them too.
  - `InterpreterKernelGenerator` handles `BOOL`, `INT64`, `INT32` and `STRING` (`:309-461`).
- **Codegen.** `StageIR.SlotType` (`:88-94`) is `LONG, INT, BOOLEAN, UTF8, SOURCE_REF`. `valueSlotType` (`:788-813`) maps only `INT64`, `INT32`, `BOOL` and `STRING`. `Capabilities.java:40-45` limits fused CASE results to `BOOL`, `INT32` and `INT64`.
- **Processor.**
  - `OrderKeys.formOf` (`:58-71`) admits `BOOL`, `INT64`, `DATE` and `STRING`. `FixedWidthValues.encodeOrderKeys` (`:275+`) always flips the sign bit.
  - `KeyShape.orderableLeaf` (`:148-153`) has the same list.
  - `AggregateFunction` (`:92-131`) restricts SUM/AVG to `INT64` and MIN/MAX to `BOOL`, `INT64`, `INT32` and `STRING`.
  - `KeyType` (`:12-70`), the hash and the equality kernels already cover every integer width.
- **Main.**
  - `ArrowExport.mapping` (`:103-148`) maps every integer width zero-copy, but `SERIAL` maps to null.
  - `NativeValueText` already prints every width.
  - `QueryParameters` and `ClientSession` have no narrow setters.
- **Oracle.** `RowReferenceEvaluator` (`processor/src/testFixtures`) types integers as `Long` and dispatches arithmetic on `(Long)` casts (`:432-497`).
- **Fixtures.**
  - The binder corpus binds against the benchmark schema only (`tools/generate-binder-fixtures.py:461`), which has no narrow integer property.
  - The expression fixture has tables `V`, `W`, `DS`, `DI` and `A` with `INT64` operands (`tools/generate-expression-fixtures.py:226-230`).

Native facts at `v0.22.1` (to be re-verified while capturing fixtures):
- **Storage.**
  - `SERIAL` is a stored `INT64` column filled from a sequence; its primary key uses `HashIndex<int64_t>` (`bind_ddl.cpp:98-154`, `hash_index.cpp:595-624`).
  - Every integer width uses `IntegerBitpacking<T>`, `CONSTANT` when min = max, or `UNCOMPRESSED` when the bit width reaches the full value width (`column_chunk_metadata.cpp:60-165`).
- **Literals.** An integer literal is `INT64`, else `INT128`, else `UINT128` (`transform_expression.cpp:669-688`). It is never narrowed.
- **Implicit casts.**
  - Costs come from `getCastCost` and `getTargetTypeCost` (`built_in_function_utils.cpp:114-423`). SERIAL and INT16 cost 100, INT64 101, INT32 102, INT128 103; INT64 → SERIAL and SERIAL → INT64 cost 0. Only widening casts exist.
  - The common type is `tryGetMaxLogicalTypeID` (`types.cpp:1612-1745`): for example `UINT64` with `INT64` gives `INT128`, and `INT8` with `UINT8` gives `INT16`.
- **Arithmetic.**
  - There is one `T × T → T` overload per numeric type, `SERIAL` included (`vector_arithmetic_functions.cpp:93-218`). By cost, a narrower integer with an `INT64` selects the `SERIAL` overload. This is derived from the code, not tested.
  - Overflow messages are `Value <l> <op> <r> is not within <T> range.` and `Value <v> cannot be negated within <T> range.` (`add.cpp:84-146`, `negate.cpp:46-76`). Unsigned negation wraps (`negate.h:8-13`).
- **Casts.**
  - `CAST(x AS T)` becomes function `CAST` with a type-name literal (`transform_expression.cpp:486-502`).
  - The overflow message has no trailing period, and a `SERIAL` target names `INT64` (`cast_functions.h:165-326`).
  - The `TO_*` functions are at `vector_cast_functions.h:122-188`.
- **Aggregates.** `SUM` returns `INT128` for signed input and `UINT128` for unsigned input; `AVG` returns `DOUBLE`; `MIN` and `MAX` return their input type (`aggregate_function.cpp:32-59`, `min_max.cpp:11-29`).
- **Hashing.** Hashes are `murmurhash64(uint64(key))` (`hash_functions.h:20-108`).
- **Arrow.** Arrow export maps `SERIAL` to `l` (`arrow_converter.cpp:147-178`).
- **C API.**
  - Each `lbug_prepared_statement_bind_{int8..uint64}` binds its exact type (`c_api/prepared_statement.cpp:111-245`). There is no `SERIAL` bind.
  - `lbug_value_get_int64` rejects `SERIAL` values (`c_api/value.cpp:933-948`).

## Goals / Non-Goals

**Goals:**
- Every integer type from `INT8` to `UINT64`, and `SERIAL`, is a `QUERY` type with native names, types, values and errors on every tier.
- One definition per operation and type feeds the interpreter kernels and fused stages; the row reference evaluator checks both.

**Non-Goals:** the proposal's list. Also excluded:
- predicate push-down into storage for narrow types: `PhysicalMapper.columnPredicate` keeps `INT64` and `DATE`, and a comparison through an implicit cast stays in the filter;
- new parameter value types in Python and the benchmark runner;
- `INT32` primary-key indexes.

## Decisions

### D1. Contract and support levels
- The maintainer changes the support and provenance fields of the rows `SERIAL`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16` and `UINT8` to `QUERY`/`121`, and updates `contract.sha256`. No other contract file changes.
- `IndexKeyType` stays as it is: a `SERIAL` key reads through the `INT64` row because index encoding selects by physical type.
- Every switch over `LogicalTypeId`, `PhysicalTypeId`, `KeyType` and `ValueForm` gets explicit arms, as do the 42 type-switch sites and the non-switch lists that the inventory found:
  - `OrderKeys.formOf`, `KeyShape.orderableLeaf`, `LiteralExpressionEvaluator`, `ConstantExpressionEvaluator`, `Capabilities`;
  - `AggregateFunction`, `InterpreterKernelGenerator`, `StageEmitter`, `ArrowExport`.

### D2. Storage
- `Column.pairing` moves `SERIAL` to the signed `INT64` arm. Its values are decoded as stored.
- No codec change is planned. The new fixtures (D11) are the test that the existing width-generic codecs follow native for every packing case.
- A narrow or unsigned primary-key index stays unavailable. `INT32` keys keep their existing rejected form.

### D3. Parser
- `transformFunctionInvocation` turns `CAST` into `ParsedFunctionExpression("CAST", …)`:
  - for the `AS` form, the second child is a `STRING` literal holding native's `transformDataType` text;
  - for the comma form, it gets the two parsed parameters.
- `UnsupportedSyntax.CAST` is removed and code 88 retired. The corpus replaces `unsupported-cast` with accepted shapes.

### D4. Binder values, casts and overloads
- **Integer constants.** `BoundValue.Int64` becomes `BoundValue.Integer(LogicalTypeId type, long bits)` for every integer type from `INT8` to `UINT64` and `SERIAL`. Unsigned values are held as bits. Callers move to the one variant; `INT128` keeps its own variant.
- **Implicit casts.** `implicitCast` keeps using `CastRules`. When source and target are both integer types and the cast is allowed, it emits a `CAST` function expression with native's rendering instead of rejecting.
- **`forceCast` and explicit casts.**
  - `forceCast` becomes the one constructor of integer casts.
  - The `CAST` binder resolves the type-name literal with native's parser of type names. It reports native's error for an unknown name and binds the `CAST` overload when source and target are integer types; any other pair is `LBJ-binder-unsupported-casts`.
  - `TO_INT8` … `TO_SERIAL` bind through the same path, with their native names.
- **Folding.** `ConstantFolder` folds a cast over a constant through the cast definition (D5). On a failure it raises native's overflow message with the binder's exception prefix.
- **Registry.**
  - `numerical()` implements every integer type and `SERIAL`; `INT128`, `UINT128` and the floating types stay unimplemented.
  - New `CAST` and `TO_*` descriptors are added.
  - SUM/AVG are implemented for the D8 inputs. `minOrMax`, `COUNT` and comparisons follow `QUERY`.
  - RANGE is implemented over every integer type except the 128-bit ones.
  - `FunctionRegistry.VERSION` is bumped.
- **Result types and failures.**
  - Result types come from overload resolution, unchanged. A combined type of `INT128` reaches the existing result-only check, and `SUM` over unsigned widths fails because `UINT128` is not `QUERY`.
  - `UNION_EXTRACT(u, 'tag')` loses its special rejection and reads the union's tag as `UINT16`.

Alternative: type literals by their context (`n.i8 = 1` binding `1` as `INT8`). Rejected: native never narrows literals, and column names and overloads would differ.

### D5. Definitions and kernels
- **Definitions.**
  - Comparison, arithmetic and cast definitions per type use the same-width Java primitive: `byte`, `short`, `int` or `long`.
  - Signed narrow arithmetic computes in `int` and range-checks.
  - Unsigned definitions use `Byte.toUnsignedInt`, `Short.toUnsignedInt`, `Integer.toUnsignedLong`, `Long.compareUnsigned`, `Long.divideUnsigned` and `Long.remainderUnsigned`. `UINT64` multiplication detects overflow with `Math.unsignedMultiplyHigh`.
  - Every definition keeps the checked shape: error sink, no throw, and a failure companion that formats native's message, with `Long.toUnsignedString` for unsigned operands, only on the failure path.
- **`SERIAL`** reuses the `INT64` comparison and arithmetic bodies through its descriptor. Its failure text comes from the native capture (P3).
- **Descriptors** are keyed by logical type for integer operations, so `INT32`, `DATE` and `UINT32` get distinct descriptors. The existing `DATE` comparison descriptors keep their names and bodies.
- **Order-key normalization** gets one definition per width with and without the sign flip.
- **The interpreter kernel generator** gains 1- and 2-byte loads and stores and a signedness argument from the descriptor.

### D6. Generated stages
- `SlotType` gains `BYTE` and `SHORT`, and `valueSlotType` maps every integer width by its byte width.
- The node's descriptor name carries signedness into the canonical form and the cache key. The emitter reads and writes through the existing typed loads, extended to 1 and 2 bytes.
- Fused CASE admits every integer result type.

### D7. Execution values and the oracle
- `ExpressionMapper.literalValue` and `ExecutionParameters` produce the width's runtime form; literal and constant evaluators allocate the width's fixed-width layout.
- `RowReferenceEvaluator` gains an integer value that carries its logical type and a `BigInteger`. Its arithmetic, comparison and cast are implemented with `BigInteger` and an explicit range check, independent of the definitions; `RowReferenceEvaluatorIndependenceTest` keeps guarding that.

### D8. Keys and aggregates
- **ORDER BY.** `OrderKeys.formOf` maps each width to `FIXED_1/2/4/8` with a signedness flag, and `FixedWidthValues.encodeOrderKeys` applies the matching normalization definition. The pinned `INT64` and `DATE` bytes stay unchanged.
- **Grouping.** `KeyShape.orderableLeaf` admits the integer widths. `KeyHashing` is checked against native hash values for sign- and zero-extension (scalar-engine delta).
- **SUM.** Signed widths and `SERIAL` widen into the existing 128-bit state.
- **AVG.** Unsigned widths accumulate in an unsigned 128-bit state (two `long`s), and the result is converted to `DOUBLE` as native does.
- **MIN/MAX** dispatch once per update call to the width's comparison definition.

### D9. Client surfaces
- **`QueryParameters`** gains `withInt32`, `withInt16`, `withInt8`, `withUInt64(long bits)`, `withUInt32`, `withUInt16` and `withUInt8`. The narrow and unsigned setters take a `long` and reject an out-of-range value with `IllegalArgumentException`. There is no `SERIAL` parameter, as in the C API.
- **`ClientSession`** gains the matching primitive setters, which fail with the invalid-argument client error.
- **Unchanged surfaces.** Python, the runner and the `ClientParameterTypes` placeholder entry stay unchanged (P7).
- **`ArrowExport`** maps `SERIAL` to `INT64` zero-copy, and the support matrix A0 text names it.

### D10. Planner
- `requireQueryKey` follows support levels. Cardinality estimation already lists the narrow widths.
- The primary-key lookup candidate already requires a bare property and a constant of the property's type. A `SERIAL` key compared with an `INT64` literal binds over a folded `SERIAL` constant (native's common type for `SERIAL` and `INT64` is `SERIAL`), so the candidate forms.
- A narrow key's comparison goes through a cast on the property side and forms no candidate, as native does.

### D11. Fixtures
- **Node-scan.** A fixture database `int-widths-db` is built with the released CLI. It has:
  - table `I`, with one column per integer width plus a `SERIAL` primary key;
  - chunks holding a positive range, an all-negative range, a mixed-sign range, a full-width range, a constant and nulls per width;
  - rows deleted and checkpointed in the `SERIAL` table.

  The manifest records each chunk's codec, bit width and offset as read from the native metadata. It also records the expected values, which are captured through `lbug_value_to_string`, because `lbug_value_get_int64` rejects `SERIAL`.
- **Index.** Index fixtures add a `SERIAL` primary-key table, plus an `INT16` and a `UINT32` primary-key table for the unavailable case.
- **Binder corpus.** Entries may name a schema, either `benchmark` (the default) or `int-widths`. The generator creates the named DDL, and `BinderOracleCorpusTest` binds against a matching catalog fixture `int-widths-schema-only-db`. The entries are listed in the binder delta's "Integer-width corpus entries" requirement. Typed parameters use the C API `bind_int8` … `bind_uint64` signatures, which are added to `tools/lbug_capi.py`.
- **Expression fixture.** It gains one table per width with pairs of minimum, maximum, 0, ±1, ±2 and null. Every pair is captured for each operator and cast, as a value or an error message in the `to-date-error` style, and the `SERIAL` overflow message is captured through a `SERIAL` column.
- **Provenance.** A new `fixtures/native-v49/provenance/integer-widths-native-facts.md` records the cast cost table, common types, the `SERIAL` arithmetic selection and the `SERIAL` read quirk of the C API, with the commands and captured output.

## Plan findings for the maintainer gate

The maintainer approved P1–P8 as recommended on 2026-11-10, and makes the P9 contract edit before task 2.1.

- **P1. `INT32` is added to the scope.** The proposal lists INT8/INT16, the unsigned widths and SERIAL, and its Why says `INT32` is bound as `DATE` storage. In fact `INT32` is `SCAN`, and no change in the order table raises it; changes 122–125 and 152 do not list it. Its work is the same as for the other widths, and a logical `INT32` must stop sharing the `DATE` descriptors anyway (D5). Recommended: include it. The proposal was amended accordingly, pending approval.
- **P2. `UINT64` with `INT64`, and `SUM` over unsigned widths, wait for change 123.** Native's common type of `UINT64` and `INT64` is `INT128`, so `n.u64 = 5` and `n.u64 + 1` cast both sides to `INT128`, which is result-only here. `SUM` over an unsigned width returns `UINT128`. Both fail with `LBJ-binder-unsupported-types` until change 123 raises `INT128`/`UINT128`. A `UINT64` compared with another `UINT64`, or with a narrower unsigned value, works. Recommended: accept; change 123 removes the limit.
- **P3. `SERIAL` arithmetic result types.** By native's cost table, `n.i8 + 1` binds the `SERIAL` overload and returns a `SERIAL` column. This is derived from the source and will be confirmed by the binder corpus before implementation. Recommended: follow native exactly, as the binder delta requires. If the capture disagrees, the corpus wins, and an I-note records it.
- **P4. Casts are limited to integer pairs.** Native also casts integers from and to `STRING` and the floating types, and implicitly to `STRING` at cost 149. Implementing `STRING` casts would change existing `INT64` behavior: the corpus entries `unsupported-cast-string-to-int64` and `unsupported-cast-int64-to-string` would start to bind. Floating casts need change 122's types. Recommended: keep integer pairs here. `STRING` ↔ integer casts have no owner in the order table; the maintainer may assign them to change 150 or a new change.
- **P5. Numeric functions have no owner.** `ABS`, `FLOOR`, `CEIL`, `SIGN`, `FACTORIAL`, the bitwise operators and `^` are not implemented for any type, `INT64` included. The parser keeps factorial and bitwise operators as unsupported syntax. Recommended: leave them out of 121 and ask the maintainer for an owner.
- **P6. Primary-key indexes over narrow widths.** Native builds `HashIndex<T>` for every integer key width. Ladybug4j reads only the `INT64` layout, which `SERIAL` shares. Other widths stay `SCAN` honestly, and their lookups run through the filter. Recommended: accept; a later index change can add them.
- **P7. Python and runner parameters stay `INT64`.** Python's `int` has no width, and the pinned tree has no Python bindings to follow. The runner's JSON numbers have no width either. Recommended: keep `int` → `INT64` with the existing range error, and expose narrow widths only through Java and the client session. A Python `int` in the `UINT64`-only range keeps failing as out of range.
- **P8. A main-spec contradiction is resolved by this change's delta.**
  - `expression/scalar-engine` "Aggregate inputs: key hashing" says a key of any physical type other than `BOOL`, `INT64`, `DATE`, `STRING` and `INTERNAL_ID` "MUST be rejected".
  - `processor/hash-table` "Supported key types" admits every integer width, `FLOAT` and `DOUBLE`, and `KeyType` follows the hash-table spec.

  The scalar-engine delta admits the integer widths and selects the hash by logical type. `FLOAT` and `DOUBLE` are left to change 122, so the two specs still disagree on them. Recommended: approve the delta, and let change 122 align `FLOAT`/`DOUBLE` in the same requirement.
- **P9. Contract edit.** D1 changes eight rows of `Types.java`. The maintainer makes the edit and updates `contract.sha256`. The contract-surface delta pins exactly which fields change.

## Risks / Trade-offs

- [The combinatorial number of definitions (6 comparisons, 6 arithmetic operators and 9 × 9 casts over 9 types) bloats the generated interpreter and the body fingerprint] → generate cast definitions from a small set of width/sign templates in the kernel tool, not by hand; the build-time generator emits each kernel from its descriptor. The class and bytecode budgets of the generated interpreter are checked by the existing tests.
- [Unsigned values are held in signed Java primitives, and a forgotten unsigned conversion silently gives a wrong order or sum] → each unsigned definition has extreme-value differential tests against the `BigInteger` oracle, and the order-key and aggregate tests use values at and above the sign bit.
- [Logical keying of integer descriptors disturbs `DATE`] → `DATE` descriptor names and bodies are kept; the version pin test shows that only lines are added.
- [Replacing `BoundValue.Int64` touches many call sites] → it is a mechanical, compiler-checked change in one step. Plan goldens must not change for `INT64` queries.
- [Comparisons through an implicit cast lose zone-map skips for narrow columns] → correct but slower; the non-goal is recorded, and change 127 measures scan predicates.
- [Native behavior derived from source (P3, common types) may differ at runtime] → the corpus captures run before the binder work, and a disagreement stops the change for an I-note.

## Implementation notes

- **I1. The binder corpus confirms the native facts, except one scenario (task 1.2, 2026-11-10).** The 70 `int-width-*` entries and the re-intended `union-extract-tag` entry were captured with the released `liblbug`. Every intent agrees with the native outcome.
  - Confirmed:
    - P3: `n.i8 + 1` binds `+(CAST(n.i8, SERIAL),CAST(1, SERIAL))` with type `SERIAL`, and `n.i8 + 0` is not simplified.
    - Comparisons use the common type, so `n.i8 = 1` binds `EQUALS(CAST(n.i8, INT64),1)`.
    - Mixed-sign comparisons bind `INT8`/`UINT8` → `INT16`, `INT16`/`UINT16` → `INT32`, `INT32`/`UINT32` → `INT64`, and `UINT64` with a signed type → `INT128`.
    - The `SERIAL`/`INT64` common type depends on argument order: `n.s = 5` gives `EQUALS(n.s,CAST(5, SERIAL))`, and `5 = n.s` gives `EQUALS(5,CAST(n.s, INT64))`.
    - Cast messages have no trailing period, and a `SERIAL` target names `INT64`.
    - Unsigned negation wraps.
    - The aggregate result types match the delta, and `SUM` over unsigned types returns `UINT128`.
    - `UNION_EXTRACT(u, 'tag')` returns `UINT16`.
  - Not stated in the deltas:
    - `n.s + n.s` and `n.s - 1` bind the `INT64` overload over `CAST(n.s, INT64)`, but `n.s * n.i8` binds `SERIAL`.
    - A cast to the source's own type folds away (`CAST(n.i8 AS INT8)` is named `n.i8`).
    - A string type name is case-insensitive (`CAST(1, 'uint16')`).
  - **Disagreement.** The binder delta scenario "No implicit narrowing" (`specs/binder/query-binding/spec.md:206-208`) says `RANGE(n.i8, n.id)` "casts `n.i8` up to the `INT64` overload, never casts `n.id` down". Native binds `RANGE(CAST(n.i8, SERIAL),CAST(n.id, SERIAL))` with element type `SERIAL` (entry `int-width-range-no-narrowing`). This is the P3 overload selection: both arguments are cast, to the same-width `SERIAL`, not to `INT64`. The maintainer approved rewording the scenario to native's `SERIAL` overload and `LIST(SERIAL)` result on 2026-11-10.
- **I2. Contract edit (task 2.1, 2026-11-10).** At the maintainer's explicit request, the agent made the D1/P9 edit: the support and provenance of the eight rows became `QUERY`/`121`, and only the `Types.java` line of `contract.sha256` changed. The tests used `INT32` as their example of a scan-only leaf; `TypeAdmissionTest` now uses `FLOAT`, which stays `SCAN` until change 122.
- **I3. Native never packs an all-negative range with an offset (task 2.2, 2026-11-10).** `IntegerBitpacking<T>::getPackingInfo` (`src/storage/compression/compression.cpp:626-635`) takes the maximum-offset branch only if `bitWidth((U)(min - max)) < bitWidth((U)max)`. When `min < max`, `min - max` is negative, so its unsigned value needs the full width, as does `(U)max` for a negative `max`. The branch therefore holds only for `min == max`. An all-negative range falls through to the mixed-sign rule: no offset, sign extension, bit width `bitWidth(max(|min|, |max|)) + 1`. In `int-widths-db`, for example, `int8_neg` over [-50, -1] is bit-packed with width 7 and offset 0.
  - Java's `Codecs.bitpackInfo` computes in unsigned 64-bit arithmetic and reaches the same branches. It needs no change.
  - The Python reference decoder in `tools/generate-node-scan-fixtures.py` (`packing_info`) measured the signed difference and would have used an offset. No earlier fixture reached that branch. It now applies the native unsigned casts, and the existing node-scan fixtures still check clean.
  - Two other fixture fixes: a parallel `COPY` assigned rows to offsets in a nondeterministic order, so the fixture loads with `COPY ... (parallel=false)`. A rolled-back `CREATE` does not advance a `SERIAL` sequence, so `SERIAL` ids equal row offsets, and the gaps come from deletes.
  - **Disagreement.** The storage delta requirement "Integer-width codec coverage" (`specs/storage/native-node-scan/spec.md:27`) named "an all-negative range with the maximum as offset and sign extension". The maintainer approved rewording it to native's rule on 2026-11-10.
- **I4. Index fixtures live in a separate database (task 2.2, 2026-11-10).** The `SERIAL`, `INT16` and `UINT32` primary keys are in `fixtures/native-v49/indexes/index-int-keys-db`, built with `generate-index-fixtures.py --database index-int-keys-db` and recorded under `databases.index-int-keys-db` of the index manifest. Adding the tables to `index-db` would have changed the table IDs and page layout that many index tests pin.
  - The reference decoder gained `INT16` hash keys. The manifest therefore records native's key-to-offset facts for all three tables, and the oracle lookups agree with them.
  - In Java, the `SERIAL` key plans `NATIVE` and its lookups equal the decoder's. The `INT16` and `UINT32` keys plan `SCAN` and have no storage index, so no index page can be read. Their rows through the filter are part of task 7.1.
  - `Column.pairing` decodes `SERIAL` on the signed `INT64` arm.
- **I5. Definitions and descriptor keys (task 4.1, 2026-11-10).**
  - **New definitions.** They extend `ComparisonDefinitions`, `ArithmeticDefinitions` and `OrderKeyDefinitions`, and a new `CastDefinitions` holds the 56 casts between the eight physical integer widths. No existing body changed, and only the `bodies=` fingerprint of the version pin moved. The integer bodies were emitted from one width template (a scratch script) and are committed as ordinary source.
  - **Keying.** Descriptors stay keyed by physical type, and D5's logical keying is not needed. Every integer width has its own physical type, so `UINT32` never reaches the signed `INT32` bodies. A logical `INT32` comparing like `DATE` is correct. `SERIAL` is physical `INT64`, and native's `SERIAL` overflow and cast messages name `INT64`, so `SERIAL` uses the `INT64` definitions unchanged.
  - **Native quirks found by the fixture:**
    - The `UINT64` overflow message of `*` prints the smaller operand first, because `TryMultiply<uint64_t>` swaps its reference operands (`multiply.cpp:45-48`).
    - A signed minimum `% -1` is an overflow at every signed width.
  - **Tests.** `IntegerDefinitionsTest` checks every definition against the expression fixture and against a `BigInteger` reference at the extremes of every width.
- **I6. Binder (task 4.4, 2026-11-10).**
  - **Constants.** `BoundValue.IntegerValue(LogicalTypeId type, long value)` replaces `Int64Value`. D4 called it `Integer`, but that would shadow `java.lang.Integer` in the binder. Unsigned values are held widened, with `UINT64` as its bit pattern.
  - **Casts.** `forceCast` takes the type-literal ID and calls `castTo`, the one cast constructor. `castTo` builds an internal `CAST` overload expression, renders and names it `CAST(child, TYPE)`, and folds it when its argument is constant. `CAST(x AS T)` binds both children, so the type literal takes its ID as native's does, and resolves the name like `tryGetIDFromString`.
  - **`INT128` constants.** A cast of an `INT128` constant to an integer type, by `CAST` or `TO_*`, folds at binding with native's range message. It is the only way to write a `UINT64` constant above the `INT64` range, as in `to_uint64(18446744073709551615)`. No runtime `INT128` cast exists.
  - **Diagnostics.** Unimplemented `TO_*` overloads are unsupported casts. An arithmetic overload over `INT128`/`UINT128` is an unsupported type naming that type, and an unimplemented aggregate names its return type.
  - **`UNION_EXTRACT(u, 'tag')`.** It binds as before. Execution selects the union tag (`ValueAccess.selectTag`) and writes it as `UINT16`.
  - **Corpus test.** `BinderOracleCorpusTest` binds each entry against its schema. A list-valued constant projection has no literal form and stays bound, so the test skips its folded-value check, and execution tests pin those values.
  - **Goldens.** The benchmark binding goldens changed only in their registry version line.
- **I7. Execution, generated stages and keys (tasks 4.2 and 5.1–5.4, 2026-11-10).**
  - **Runtime constants.** Integer literals and parameters take their width's Java wrapper (`Long`, `Integer`, `Short` or `Byte`), with unsigned values as bit patterns. The literal evaluator, `ExecutionParameters` and the generated-stage constant slots accept them. `StageIR.SlotType` gains `SHORT` and `BYTE`.
  - **Generated stages.** The emitter loads and stores 1- and 2-byte values. Janino types `c ? 1 : x` as `int`, so the narrow division definitions cast their literal arm.
  - **`VerifyingRegionStage`.** It had no comparison for 64-bit outputs (`INT64` sat in its failing arm). It now compares `INT64` and `UINT64` with `getLong`, so the fix also covers `INT64`.
  - **Coverage.** All 185 fusable kernels are compiled, flat and unflat, against the interpreter.
  - **Row oracle.** `RowReferenceEvaluator.Int` holds every integer type except `INT64` as an exact `BigInteger`. Arithmetic takes its type from the overload, because `SERIAL + SERIAL` binds the `INT64` overload.
  - **Order keys.** Keys use `FIXED_1/2/4/8` with an unsigned flag. The 3-argument `OrderKeys` constructor stays all-signed, and the existing `INT64`/`DATE` byte pins are unchanged.
  - **Grouping keys.** `KeyShape` admits every integer width as an orderable leaf, and `NestedValues` orders nested integer leaves through the comparison definitions. Key hashing already took a `KeyType`; tests pin its widened values against the source-derived `int-hash` records.
  - **Aggregates.**
    - `SUM` over the signed widths uses the existing `int128` state.
    - `AVG` over the unsigned widths uses an unsigned 128-bit sum, converted as native's `CastUint128ToFloating` does (`X87.loadUInt128`).
    - `MIN`/`MAX` hold each width at its own size and compare through the comparison definitions, dispatched once per call.
- **I8. Client surfaces and claims (tasks 6.1, 7.1 and 7.2, 2026-11-10).**
  - **Setters.** `QueryParameters` and `ClientSession` gain range-checked integer setters; `UINT64` is given as its 64 bits. Python and the runner stay `INT64`-only (P7).
  - **Export.** `ArrowExport` maps `SERIAL` to `int64` zero-copy.
  - **End-to-end tests.** They run over `int-widths-db` and `index-int-keys-db` in all three modes with 1 and 3 workers. Expected values are computed from the fixture's `expected-values.json`. Query memory is checked through the execution and client-result pools, because the page cache keeps the pages it read.
  - **Support texts.** They name the integer widths in every entry that listed `INT64`-only behavior, and A0 names `SERIAL (int64)`.
  - **Result checksums.** Because `SERIAL` is now exportable, `ResultChecksumTest` requires a checksum vector for it. The shared `checksum-vectors.json` gains a `serial` vector, whose word is the two's-complement int64. The native benchmark runner reads `SERIAL` columns through `lbug_value_to_string`, because at `v0.22.1` `lbug_value_get_int64` rejects a `SERIAL` value. A smoke run against the released `liblbug` gave the same checksum for `SERIAL` and `INT64` columns.
  - **Gate fixes (task 7.2).**
    - The `BINDER` and `LOGICAL_TYPE` scope sentences name every `QUERY` integer type, as `SupportMatrixTest` requires.
    - `docs/not-for-humans/architecture-map.md` gains rows for `LBJ-function-integer-scalars` and `LBJ-function-integer-ranges`.
    - `IntegerScalars` maps `ScalarImplementation` once, through exhaustive switches, onto private arithmetic and comparison enums, so no switch over the enum has a `default`.
    - `PerTypeDispatchSitesTest` pins the new aggregate, nested-leaf and order-key sites; each dispatches once per call or batch.
    - `IntegerKernelsTest` and `IntegerDefinitionsTest` are listed in `gradle/semantic-fixture-readers.json`, because native overflow and cast messages are the open question that they check.
