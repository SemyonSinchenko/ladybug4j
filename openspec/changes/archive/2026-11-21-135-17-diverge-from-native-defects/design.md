# Design

Every item below departs from native `v0.22.1` on purpose. The departure is recorded in its owning
requirement as a divergence with corpus intent `beyond-native` (change 135.15 design D1). Native
captures stay committed as evidence: a generator keeps native's value and adds Ladybug4j's, or a test
computes the Ladybug4j expectation from the capture. No native capture was rewritten to Ladybug4j's
value.

Fixture generator modes added for this change (all offline, none loads `liblbug`):
- `tools/generate-expression-fixtures.py --rewrite-cases`: rewrites the cases file and its manifest
  checksum from the recorded oracle results.
- `tools/generate-string-kernel-fixtures.py --rewrite-resolution`: rewrites only the
  `NATIVE_SEMANTIC_RESOLUTION` object of the string-kernel manifest.
- `tools/generate-binder-fixtures.py --rewrite-skeletons` and
  `tools/generate-parser-fixtures.py --rewrite-skeletons`: rewrite corpus fields (intent,
  `native-failure`, note) over the recorded oracle; they refuse changes to query, parameters, schema
  or query file.
- `tools/generate-binder-fixtures.py --capture-new`: captures only corpus entries that have no oracle
  record yet, through the released `v0.22.1` `liblbug` (checksum verified by the generator's library
  loader). New entries were captured this way; no existing capture changed.

## D1. IEEE ordered floating comparisons

- Native: `<` is `!(>=)` and `<=` is `!(>)`, so a NaN operand makes both true. Zone maps skip NaN in
  min/max, so `WHERE d < 0.0` returns a NaN row only when a neighbour lowers the chunk minimum.
- Rule: every ordered comparison with a NaN operand is false, `<>` is true, -0.0 equals 0.0
  (scalar-engine "Floating comparisons are IEEE"). Nested `LIST`/`ARRAY`/`STRUCT` comparisons keep
  native's composition; `NestedValues.compareLeaves` now composes native's greater-than and equals
  directly, so its result is unchanged.
- Enforced in: `ComparisonDefinitions.lessThan{Float,Double}` / `lessThanEquals{Float,Double}`
  (descriptor kernel version 2).
- Zone maps: none exist for floats (`PhysicalMapper.columnPredicate` pushes integer, date, timestamp
  and string equality only); with IEEE comparisons a floating zone map that skips NaN becomes sound.
  Not added here.
- Fixtures: `float-compare-beyond-native` records in `expression-cases.tsv` keep native's result and
  add the IEEE value; the generator checks that every difference is a `<`/`<=` with a NaN operand.
  `floating-native-facts.md` §4 notes the divergence.
- Tests: `FloatingDefinitionsTest`, `KernelDescriptorsTest`, `ScalarFunctionsTest`,
  `FloatingQueriesTest.nanFiltersFollowIeeeComparisons`, `ScalarDifferentialTest` (NaN constant
  shapes in every tier).

## D2. One NaN group key

- Native: `GROUP BY` and `DISTINCT` make one group per NaN row; `RETURN DISTINCT` returns duplicates.
- Rule: grouping, `DISTINCT` and `COUNT(DISTINCT)` treat every NaN as one value with one canonical
  hash and emit the canonical NaN; join equality stays IEEE (hash-table "Join and grouping key
  equality", "Grouping equality makes every NaN one key"; hash-aggregate "Group key equality").
- Enforced in: the `KeyEquality { JOIN, GROUPING }` choice per table (replacing the null-key flag),
  `ComparisonDefinitions.groupingEquals{Float,Double}` and `HashDefinitions.hash{Float,Double}`
  (canonical NaN bits). The null policy and the NaN policy are coupled on purpose: no caller needs
  another combination.
- The hash departure follows hash-table "One key hash definition per key type": it serves every
  execution hash path at once; no native-compared consumer hashes floats (native index probes hash
  their own integer and string keys). The delta restates the pinned NaN hashes.
- `collect(DISTINCT)` is not implemented (support matrix); a later implementation over the distinct
  hash table inherits grouping equality. Value-keyed hash joins are unreachable from Cypher, so join
  equality on NaN is pinned at hash-table and key-equality level.
- Side effect fixed: a NaN group key with `COUNT(DISTINCT)` could not find its group in the merge;
  grouping equality finds it.
- Fixtures: two `float-hash-beyond-native` records keep native's raw-bit NaN hashes.
- Tests: `KeyHashTest`, `VectorKeyEqualityTest`, `HashTableEqualityAgreementTest`, `HashTableTest`,
  `AggregateOperatorTest.everyNaNIsOneGroupKeyAndDistinctValueAcrossWorkersAndPartitions` (1/4
  workers, 1/16 partitions, directory resets), `FloatingQueriesTest.everyNaNIsOneGroupingKey`.

## D3. Floating ORDER BY in the total order

- Native: the encoded key orders -0.0 before -inf and a NaN with the sign bit set among the negatives.
  This also differs on NaN-free input: native puts -0.0 before every negative value.
- Rule: `Double.compare` / `Float.compare` total order, the order `MIN`/`MAX` already use; nulls keep
  their place (order-by "Key ordering", "One order-key encoding per value form").
- Enforced in: `OrderKeyDefinitions.normalize{Double,Float}`, branch-free: NaNs are first replaced by
  the canonical NaN, then the usual sign transform. The encoder and the top-k pre-filter both call it.
- Fixtures: the node-scan `order-by-S-*` captures stay native evidence; tests compute the expected
  order and assert that the native capture differs. `floating-native-facts.md` notes the divergence.
- Tests: `FloatingOrderKeyNormalizationTest` (against a branching reference and `Double.compare`,
  200k random pairs), `FloatingOrderKeysTest`, `OrderKeysPrefilterTest`, `OrderByOperatorTest`
  (30k-row sweep with reductions), `FloatingQueriesTest.orderByFollowsTheTotalOrder`,
  `topOneAgreesWithMinAndMax`.

## D4. Empty needle in `CONTAINS`

- Native: `'abc' CONTAINS ''` is false (`Find::operation` overwrites the result; fixed upstream in
  `b786c7ea4`).
- Rule: true for every non-null haystack, null operands stay null (byte-strings "Scalar byte-oracle
  kernels"; query-binding "A constant empty needle binds as a null-preserving test").
- Enforced in: `StringKernels.contains` and `AsciiVectorKernels.contains` (`needleLength == 0`
  returns true; `CONTAINS` kernel version 2), and `ExpressionBinder.simplifyEmptyNeedle` for a
  constant needle over a non-constant haystack. The rewrite keeps the call's unique name and
  rendering through a fixed rendering on the bound function, not an alias, so an unaliased `WITH`
  item still fails the alias check. A parameter needle is decided per row.
- C2 shape: `javap -c` of both kernels differs from the previous tree in one instruction each (the
  prologue's return constant); the candidate loops are byte-identical, and no branch was added.
- Fixtures: the string-kernel manifest keeps native's `emptyNeedleContained: false` and adds
  `ladybug4jEmptyNeedleContained: true`; `contains-beyond-native` expression records; binder corpus
  `fold-contains-empty` is `beyond-native`, `native-failure: defect`.
- Tests: `StringKernelsTest`, `StringFixtureCoverageTest`, `DefinitionsTest`, `ScalarKernelsTest`,
  `BinderScenarioTest.aConstantEmptyNeedleBindsAsANullPreservingTest`, `EmptyNeedleQueriesTest`,
  `WithBindingTest.unaliasedExpression`, `ScalarDifferentialTest`.

## D5. Exact comparisons of mismatched exact types

- Native: a comparison whose common exact type exceeds precision 38 or mixes a decimal with a 128-bit
  type binds over `DOUBLE`, so `CAST(2^53+1 AS UINT128) = 2^53` is true.
- Rule: exact comparison over the exact operands, result `BOOL` (query-binding "Exact comparisons of
  mismatched exact types"). Arithmetic common types are unchanged; `UINT128` against `UINT64` keeps
  native's binder error.
- Enforced in: `ExpressionBinder.bindComparison` (integers of at most 64 bits cast to `INT128`,
  decimals of precision at most 18 to `DECIMAL(38, s)`), new overloads and definitions over
  (`INT128`, `UINT128`) and decimal pairs with scale factors, computed by `Int128Math.compareScaled`
  (sign test, word compares, one side scaled by `10^k` where unsigned overflow decides).
- Column names show the exact casts (`EQUALS(n.g,CAST(n.i64, INT128))`) where native shows
  `DOUBLE` casts. Keeping native's names through an alias would let an unaliased `WITH` comparison
  pass the alias check.
- Key-equality guard (planner/logical-query "Mixed exact comparisons are no key equalities"): such an
  equality is no primary-key lookup candidate, optional-leg lookup, secondary index key or pushed
  column predicate. Without it `UINT128 pk = -1` became a lookup whose `INT128` words equal the
  `UINT128` maximum (a mutation test confirmed). The estimator may now see the raw property where
  native saw a cast; that changes estimates only.
- Fixtures: binder corpus `exact-common-double`, `exact-common-128`, `exact-literal-uint128-compare`
  are `beyond-native`, `native-failure: defect`. No expression records: the expression fixture has
  same-type exact comparisons only. `exact-numeric-native-facts.md` §2 notes the divergence.
- Tests: `Int128MathTest`, `FunctionRegistryTest`, `KernelDescriptorsTest`, `KernelCoverageTest`,
  `ExactNumericBindingTest` (binding, folding, alias check, no lookup candidate),
  `ExactComparisonQueriesTest` (14 pairs, 6 operators, every mode, 1/3 workers, against
  `BigDecimal`), `ScalarDifferentialTest.mixedExactShapes`.

## D6. Repeated projection items

- Native: `WITH a AS k, a AS j RETURN k, j` returns the columns `j, j`.
- Rule: each item keeps its own alias and shares the unique name (query-binding "Projection items
  keep their own alias").
- Enforced in: `ProjectionBinder.bindProjectionBody` (each item gets its own aliased copy).
- Two execution failures of repeated items, present before this change, were fixed with it:
  a projection computed every item, so two items with one unique name wrote one slot twice
  ("slot N is already filled"); and a repeated aggregate or grouping key reached a null layout entry.
  Now the projection computes each unique name once (pipeline-runtime "Projection items sharing a
  unique name are computed once", in `PhysicalMapper.projection`), and the planner keeps one
  aggregate per unique name (logical-query "Projection body operators", in
  `Planner.planProjectionBody`).
- Fixtures: binder corpus `with-renamed-node-twice` is `beyond-native`, `native-failure: defect`;
  `with-clause-native-facts.md` notes the divergence.
- Tests: `WithBindingTest.itemsProjectingOneObjectKeepTheirOwnAliases`,
  `BinderDivergenceQueriesTest.twoAliasesOfOneNodeKeepTheirNames`, `repeatedItemsShareOneValue`.

## D7. Simplification keeps aggregates

- Native: `CASE WHEN true THEN 0 ELSE count(*) END`, `false AND count(*) > 0` and
  `true OR count(*) > 0` simplify to a literal and drop the aggregate, one row per input (fixed
  upstream in `7896b8c5d`, #1484).
- Rule: a `CASE`, `AND` or `OR` simplification that would drop the clause's last aggregate keeps the
  original (query-binding "Simplification keeps the clause's aggregates").
- Enforced in: `ExpressionBinder.simplifyCase` / `simplifyBoolean` through `keepingAggregates`.
- Aggregates reaching the clause as scope expressions of an earlier clause do not count, unlike
  upstream, which counts any aggregate node: `WITH count(*) AS c RETURN CASE WHEN true THEN 0 ELSE c
  END` still simplifies as native, with the same value. Arithmetic simplification never drops a
  non-literal and needs no change.
- Fixtures: new corpus entries `simplify-keeps-aggregate-{case,boolean,with,grouped}`
  (`beyond-native`, `defect`) and `simplify-drops-scope-aggregate` (`bound`), captured with
  `--capture-new`.
- Tests: `BooleanArithmeticCaseBindingTest.simplificationKeepsAnAggregate`,
  `BinderDivergenceQueriesTest.aSimplificationKeepsTheAggregate` (also over no input).

## D8. List functions over `ARRAY`

- Native: `list_append`, `list_prepend`, `list_distinct` and `list_concat` over an `ARRAY` return the
  `ARRAY` type with the wrong length, and a `list_prepend` mismatch names `LIST_APPEND` (fixed
  upstream in `52e341de1`, `0a65a7c7c`).
- Rule: `LIST(child)`, and the mismatch names `LIST_PREPEND` (query-binding "Declared list function
  tranche").
- Enforced in: `ListFunctionBinder` (`lengthChangingResult`, `append` with the function name).
- Visibility: an `ARRAY` operand of these functions is rejected right after binding with the
  unsupported-cast diagnostic (no runtime `ARRAY` to `LIST` cast exists), so the `LIST(child)` type is
  visible only in binder unit tests until that cast exists. `list_distinct` is not implemented.
- Fixtures: corpus `list-append-mismatch` is `beyond-native` with the new kind
  `native-failure: error-message` (query-binding "Beyond-native native-failure kinds", "Rejecting
  beyond-native entries").
- Tests: `ListFunctionBinderTest`, `ListBindingTest.lengthChangingFunctionsOverArrays`,
  `BinderOracleCorpusTest`.

## D9. Property lookup on a number literal

- Native: `RETURN 5.x` silently returns `5`.
- Rule: the lookup is kept and the binder rejects it with native's message for `RETURN (5).x`
  (parser/cypher "Recorded parser divergences"). `NULL.x` still binds, as native.
- Enforced in: `Transformer.transformUnaryAddSubtractOrFactorialExpression`.
- Fixtures: parser corpus `variant-property-on-number-literal` gets the new parser intent
  `beyond-native` with `native-failure: defect`; no binder corpus entry, because beyond-native binder
  entries must bind in Ladybug4j.
- Tests: `LiteralTransformTest.aPropertyLookupOnANumberLiteralIsKept`, `OracleCorpusTest`,
  `NestedBindingTest.aPropertyLookupOnANumberLiteralFails`.

## D10. Checked unsigned negation

- Native: `-CAST(1 AS UINT64)` wraps to 18446744073709551615 while `0 - 1` fails.
- Rule: negating a non-zero unsigned value fails with the message of `0 - x`; `UINT128` with
  `UINT128 is out of range: cannot subtract.`; negating 0 gives 0 (scalar-engine "Checked unsigned
  negation", "128-bit arithmetic is checked", "Arithmetic error messages").
- Enforced in: `ArithmeticDefinitions.negateUInt{8,16,32,64}` and `Int128Definitions.negateUInt128High`
  with error sinks (kernel version 2, overloads with overflow behaviour).
- Fixtures: `int-negate-beyond-native` and `exact-negate-beyond-native` records; binder corpus
  `int-width-arith-folded` is `beyond-native` with the new kind `native-failure: wraps`, and
  `int-width-arith-folded-checked` (`bound`, new capture) keeps the folded part native answers.
  `integer-widths-native-facts.md` and `exact-numeric-native-facts.md` §4 note the divergence.
- Tests: `IntegerDefinitionsTest`, `ExactDefinitionsTest`, `IntegerKernelsTest`, `ExactKernelsTest`,
  `ExactNumericBindingTest.checkedNegationAndExactAnswersFold`,
  `ExactDivergenceQueriesTest.unsignedNegationIsChecked`, `unsignedNegationKeepsTheErrorOrder`.

## D11. Exact answers where native fails

- Native: (a) `INT128` arithmetic with an `INT128_MIN` operand or result fails although the result
  is representable; (b) a decimal with precision above 18 never casts to `UINT128`; (c) a floating to
  integer cast checks the range before rounding, so `CAST(-128.4 AS INT8)` fails.
- Rule: exact results where representable; errors become answers only, and the remaining errors keep
  native's messages (scalar-engine "INT128_MIN operands and results", "Decimal casts to UINT128
  round", "Floating cast evaluation", "128-bit cast evaluation").
- Enforced in: `Int128Definitions` subtract/multiply/divide/modulo (exact overflow tests only),
  `DecimalDefinitions.castDecimal128ToUInt128{Low,High}` (negative fails before rounding, else round
  half away from zero), `CastDefinitions.cast{Double,Float}To*` (round half to even, then check).
  Consequences: -0.5 to `UINT8` is 0, -128.5 to `INT8` is -128.
- Fixtures: `exact-arith-error-beyond-native`, `exact-cast-error-beyond-native` and
  `float-cast-error-beyond-native` records; corpus `float-cast-fold-overflow-uint32`,
  `exact-arith-fold-modulo-min` and others are `beyond-native` with the new kind
  `native-failure: overflow-error`; new captures `float-cast-fold-overflow-uint32-rounded` (-0.6
  still fails) and `exact-arith-fold-minimum-{product,difference}` (`beyond-native`, `overflow-error`).
  `exact-numeric-native-facts.md` §4/§6 and `floating-native-facts.md` §5 note the divergence.
- Tests: `ExactDefinitionsTest`, `FloatingDefinitionsTest` (rounding-first `BigDecimal` reference),
  `ExactReferenceTest`, `KernelCoverageTest`, `ExactDivergenceQueriesTest`,
  `ScalarDifferentialTest` divergence shapes.

## D12. GQL `ACYCLIC`

- Native: `ACYCLIC` compares only `v0 … v(L-2)`, so it returns `[1,2,3,2]` and `[1,2,3,2,3]`, which
  its own `is_acyclic` rejects, the second reusing an edge.
- Rule: no node appears twice in the path, end nodes included; a length-0 path is acyclic and a path
  through a self-loop is not (graph/recursive-runtime "GQL path semantics at enumeration").
- Enforced in: `PathEnumerator.acyclicPasses` (compares the candidate with the destination and the
  kept stack) and `startDestination`, the only place that enforces `ACYCLIC`. `is_acyclic` already
  checked every node and is unchanged.
- Fixtures: no generated fixture changed. The recursive-extend entry `rec-acyclic-1-3` and the path
  value capture `path-likes-acyclic` stay native evidence; tests expect the captured walks whose
  `is_acyclic` is true. `path-values-native-facts.md` notes the divergence.
- Tests: `PathEnumeratorTest` (counts on native's test graphs, seeded multigraph sweep with
  self-loops and parallel edges, self-loop determinism), `PathElementsTest`, `RecursiveExtendTest`,
  `RecursiveExtendInterpreterTest`, `PathValueQueriesTest`, `AcyclicDivergenceQueriesTest`,
  `GraphValueCompatibilityTest.acyclicReturnsTheCapturedRowsThatAreAcyclic`,
  `NativeOracleTest.acyclicCountsTheWalksThatAreAcyclic`.

## D13. Decimal `+`, `-` and integer operands

- Native: `+`/`-` never grow the integer digits (`CAST(9.5 AS DECIMAL(2,1)) + CAST(0.5 AS
  DECIMAL(2,1))` overflows), and an integer operand is cast to the decimal operand's type
  (`CAST(1.5 AS DECIMAL(4,2)) * 100` fails).
- Rule, decided by the maintainer on 2026-11-20 with the resolution below (query-binding "Decimal
  arithmetic result types", "Decimal multiplication result type", "Decimal remainder, negation and
  division types"; scalar-engine "Decimal arithmetic evaluation"):
  - `+`/`-` give `DECIMAL(min(cap, i + s + 1), s)`; the cap is 18 when both operands have precision
    at most 18 (the physical type and its speed stay `INT64`, overflow at the cap is a checked
    error) and 38 otherwise;
  - for `+`, `-` and `*` an integer column or expression operand is `DECIMAL(d, 0)` with its type's
    digit count, an integer constant with its value's digit count;
  - a product with an integer operand past precision 38 is `DECIMAL(38, s1 + s2)` with a checked run
    time overflow when native binds it (twice the decimal precision plus one at most 38), never a
    bind failure where native binds;
  - `%`, `NEGATE` and `/` keep native's types.
- Enforced in: `ExpressionBinder.decimalArithmetic` / `integerDecimal`; the capped product is the
  refinement `DECIMAL_MULTIPLY_CAPPED`, chosen by `KernelDescriptors.forTypes` when the output
  precision is below `p1 + p2 + 1`.
- Fixtures: corpus `exact-arith-decimal-result-types`, `exact-arith-decimal-integer`,
  `exact-arith-fold-decimal`, `exact-param-typed` (`defect`) and
  `exact-arith-fold-decimal-add-overflow` (`overflow-error`) are `beyond-native`; new capture
  `exact-arith-fold-decimal-add-overflow-cap` (both engines overflow at the precision-18 cap).
  Decimal expression records keep native's result types (kernel tests pass types explicitly).
  `exact-numeric-native-facts.md` §3 notes the divergence. The benchmark type `dec18-expr` is now
  `DECIMAL(18, 4)` backed by `INT64` (native `DECIMAL(19, 5)`, `INT128`).
- Tests: `ExactNumericBindingTest` (result types, caps, integer digits, folding),
  `ExactDefinitionsTest.cappedProductsAreChecked`, `KernelDescriptorsTest`, `KernelCoverageTest`,
  `ExactDivergenceQueriesTest.decimalArithmeticGrowsTheIntegerDigits`, `ScalarDifferentialTest`.

## D14. Timestamp offsets for every unit

- Native: `timestamp('2020-01-01 00:00:00+05')` ignores the offset for `TIMESTAMP` while the other
  units apply it.
- Rule: the offset is applied for every timestamp type; `TIMESTAMP` keeps native's acceptance of a
  date followed by a lone `T` or space (query-binding "TIMESTAMP literal conversion").
- Enforced in: `TimestampText.parseMicros` (offset always subtracted with the existing overflow
  check; semantics version 2). Parsing is bind-time only.
- Fixtures: `temporal-parse-offset-beyond-native` records (8 strings, two forms) and one
  `temporal-parse-beyond-native` record for the overflowing offset; corpus `temporal-literal-offsets`
  and `temporal-literal-offset-forms` are `beyond-native`, `defect`. `timestamp-native-facts.md` §3
  notes the divergence.
- Tests: `TimestampTextTest.everyTimestampTypeAppliesTheOffset`, `TimestampBindingTest.offsets`,
  `offsetFormsApplyToTimestamp`, `stringConstantComparedWithATimestampAppliesTheOffset`,
  `offsetOverflowFailsForTimestamp`.

## Decisions taken overnight for the maintainer

1. **Kernel-emitter clause replaced.** codegen/kernel-emitter "Value-semantic row operations are
   definitions" said "no existing definition body SHALL change" and pinned it with the scenario
   "Descriptor versions unchanged". That was the introducing change's promise and contradicts D1-D3,
   D10 and D11, which change bodies under "Definition bodies are versioned". It is removed and
   re-added as "Value-semantic row operations are kernel definitions" without the clause and with
   the version-line scenario renamed; the grouping equality bodies are added to it.
2. **Nested NaN keys unchanged.** `LIST`/`ARRAY`/`STRUCT` values holding NaN keep native's leaf
   comparison and native's one group per row; only top-level `FLOAT`/`DOUBLE` keys follow D2
   (hash-table "Native nested key semantics" now says so). Changing it needs a grouping state in the
   nested value operations.
3. **D3 differs from native on NaN-free input too**: native orders -0.0 before -inf. The proposal
   classifies the whole native order as the defect; change 135.15 N2 had kept the order-by order for
   this reason.
4. **D5 column names show the exact casts**, not native's `DOUBLE` casts (accepted).
5. **D8 is visible only in unit tests** until an `ARRAY` to `LIST` runtime cast exists, except the
   `LIST_PREPEND` message; `list_distinct` is not implemented.
6. **D13 resolution**: integer constants take their value's digit count (so `n.dec + 1` stays
   `INT64`-backed), and products past 38 are capped at 38 with a checked run-time overflow instead of
   failing at binding where native binds.
7. **D7**: aggregates that come from an earlier clause's scope still simplify as native.
8. **D12 wording**: the proposal says native checks `v1 … v(L-2)`; the main spec and the facts file
   say `v0 … v(L-2)`, which matches the code. The fix is the same either way.
9. **Generators**: the binder and parser generators gained offline rewrite modes, and
   `--capture-new` used the released `liblbug` to capture the new corpus entries; the binder corpus
   gained the `native-failure` kinds `error-message`, `wraps` and `overflow-error` (query-binding
   "Beyond-native native-failure kinds"), and the parser corpus the intent `beyond-native`.
10. **Not edited**: the order-by Purpose line still says "native `v0.22.1` key ordering"; a Purpose
    is not a requirement and cannot be changed by a delta.

## Measurement

String kernel JMH (task 3.1, D4), AWS c7i.4xlarge, 2026-11-21, `make jmh-smoke` preset `smoke`
with the GC profiler, `StringKernelBenchmark.scalarPath` and `vectorPath`, shapes `CONTAINS:15:3`,
`32:12`, `63:20`, `128:3`, `128:40`, forms `ALL` and `BITMASK`, 0 and 10 % nulls (40 cells), HEAD
and the change interleaved twice on one host, minimum of the two runs per cell. Smoke scope, not a
full benchmark.

| Measure | Change / HEAD |
|---|---|
| Geometric mean time per operation, 40 cells | 0.998 |
| Range per cell | 0.65-1.08 (largest moves on `BITMASK` cells in both directions) |
| Allocation per operation | equal in every cell (32-36 B/op) |

None of the cells uses an empty needle; they confirm the loop is unchanged. In bytecode, the only
difference in `StringKernels.contains` and `AsciiVectorKernels.contains` is the constant returned
by the length check before the loop (`iconst_0` to `iconst_1`), so C2 sees the same loop. The fast
path is kept.
