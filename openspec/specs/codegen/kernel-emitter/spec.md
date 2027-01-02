# kernel-emitter Specification

## Purpose

Derives, from the one per-value definition of each operation, both the build-time generated interpreter kernels and the run-time fused query stages, including their loops, null handling and deferred error reporting.

## Requirements

### Requirement: Build-time generated interpreter kernels
Each built-in scalar overload SHALL run through a build-time generated kernel: one class per operation family, each overload with its own loops, dispatching once per batch on the overload's index and exact facts (operand flatness, nulls, selection form) to a counted dense loop over final local segments or a per-row loop over selected positions. No hand-written per-operation batch loop SHALL exist; the one hand-written kernel is the generic kernel of plugin scalar overloads, which are not known when the kernels are built and which names no built-in definition. Loops SHALL write Boolean and validity words 64 bits at a time, a filter its selection in the same pass.

#### Scenario: Interpreter kernels are generated
- **WHEN** the expression module is built from a clean checkout
- **THEN** every implemented built-in scalar overload's kernel is a generated build output, and no main source file of the expression module other than the generic plugin kernel implements a kernel

#### Scenario: Every fact combination agrees
- **WHEN** each implemented scalar overload is evaluated over every combination of operand flatness, nulls and selection form, with tails of 0, 1 and 63 rows and an unaligned sliced base
- **THEN** every value, null, selection and error equals the row reference evaluator's

#### Scenario: One-pass filter loop
- **WHEN** the generated `INT64` less-than kernel filters an unflat column against a flat constant over an `ALL` selection
- **THEN** it writes the surviving positions in one pass without a separate Boolean vector or selection pass, and the result equals the row reference evaluator's

#### Scenario: No class per overload
- **WHEN** the expression module's generated kernels are compiled
- **THEN** there is one kernel class per operation family, every overload of the family runs its own loop methods, and each family has at most one synthetic switch-map class

### Requirement: Reproducible kernel generation
Generated kernel sources and extracted definition bodies SHALL be build outputs that are never committed or hand-edited. Generating them twice from the same definitions SHALL produce byte-identical files, and the build's verification SHALL fail otherwise.

#### Scenario: Regeneration is byte-identical
- **WHEN** the kernel generation and body extraction run twice from the same sources
- **THEN** both runs produce byte-identical files, and the verification task passes

#### Scenario: No committed generated kernel
- **WHEN** the repository tree is listed
- **THEN** no generated kernel source or extracted body file is tracked

### Requirement: Emitted null rules
The emitter SHALL apply each descriptor's null rule, as expression/scalar-engine "Null propagation" defines it, identically in the interpreter kernels and the fused stages: a propagating rule skips the definition for a row with a null input, the three-valued rules derive validity from both inputs' values and validity, and the null-sensitive rule passes input validity to the definition.

#### Scenario: Propagating rule skips a failing body
- **WHEN** `TO_DATE` receives a null row holding `"x"`, and `INT64` division a null dividend over a zero divisor, through a build-time kernel and a fused stage
- **THEN** both result rows are null and no error is recorded, in both outputs

#### Scenario: Three-valued rules in both outputs
- **WHEN** `AND` combines false with null and true with null, and `OR` combines true with null and false with null, through a build-time kernel and a fused stage
- **THEN** both outputs give false, null, true and null

### Requirement: Deferred first-error protocol in fused stages
A fused stage SHALL evaluate its rows without throwing, evaluate each fallible node only where expression/scalar-engine "Short-circuit row needs" needs it (or speculatively, discarding the outcome), record per fallible node its lowest failing row, and skip only the rest of a failing row. After its loop it SHALL raise exactly the error expression/scalar-engine "Deferred first-error order" defines.

#### Scenario: Short-circuited node records no error
- **WHEN** a fused filter `TO_DATE(a) < d AND TO_DATE(b) < d` fails for `b` only at a row where `TO_DATE(a) < d` is false
- **THEN** the fused stage records no error for that row, and the selection equals the row reference evaluator's

#### Scenario: Error within one step
- **WHEN** a fused projection's date conversion fails at rows 4 and 7 of a batch
- **THEN** the error reports row 4

### Requirement: Generated-stage coverage rule
Every implemented scalar overload SHALL be fusable unless its descriptor states a non-empty reason why not. A region with a node whose overload is not fusable, or that has no definition, SHALL run on the scalar evaluators with that reason recorded in the explain report and the profile, and with the interpreted result.

#### Scenario: Every fusable overload compiles
- **WHEN** a one-node filter region is compiled for every implemented scalar overload whose descriptor states no reason, with flat and unflat inputs
- **THEN** each region compiles, runs generated, and returns the scalar evaluators' result

#### Scenario: Stated reason falls back
- **WHEN** a test descriptor states a reason that its overload is not fusable, and a region using it is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, and the explain report names the node and that reason

#### Scenario: Overload without a definition
- **WHEN** a region whose predicate uses an operation with no kernel definition is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, the report names the node and the fallback reason, and the result equals interpreted mode

#### Scenario: Computed temporal strings stay interpreted
- **WHEN** a query computing `dayname(n.d)` and `year(n.d)` is explained with code generation
- **THEN** `dayname` is reported as not fused with a reason, and `year` is fused

### Requirement: Structural operations remain single source
List, struct, map and union operations SHALL have checked per-value definitions and build-time generated selected-row loops that compose shared nested operations and scalar leaf definitions; lambda children use the ordinary kernels. No hand-written nested interpreter or duplicate leaf semantics SHALL exist. A structural region needing child traversal, output growth or a lambda row-domain change beyond the fused ABI SHALL run its generated interpreter with a specific unfusable reason.

#### Scenario: Extract definition coverage
- **WHEN** list extraction, struct field extraction or map extraction runs in a generated batch loop and in the row reference evaluator
- **THEN** both call the one definition of that operation, including its validation, while their row/null loop handling remains independent

#### Scenario: Shared comparison
- **WHEN** lists, structs, maps or unions are compared in an expression and used as grouping keys
- **THEN** their structural helpers compose the shared nested comparison, equality and hash operations and scalar definitions, without a second implementation of leaf semantics

#### Scenario: Eager structural fallback
- **WHEN** eager execution prepares a `LIST_FILTER` region requiring a separate child domain, and `STRUCT_PACK` and `MAP_EXTRACT` regions next to an `INT64` comparison
- **THEN** results equal interpreted mode, each structural region reports its specific fusion boundary, and the independent comparison region still compiles

#### Scenario: No unsafe captured state
- **WHEN** generated classes and cache metadata for a query containing nested operands are inspected
- **THEN** classes contain no retained views, segments, raw addresses or structural contexts, type-dependent keys distinguish child types and array sizes, and struct field names and union members are resolved per evaluator, not in a class or cache key

### Requirement: Stages call the definition methods
Fused and generated operator stages SHALL compute each node, key hash, combine, order-key normalization and aggregate step by `invokestatic` of its definition method (`MIN`/`MAX` by the comparisons), the one build-time kernels call, resolved by owner, name and the node's physical parameter and return types; one not resolving to exactly one public static method fails the region with reason `EMIT_FAILED`. The one exception is a node whose descriptor has a reciprocal divisor overload and whose divisor is a stage constant: it calls the definition's `ByMagic` overload (see "Constant divisors use their reciprocal"). Stages hold no other per-operation code, copy no body and choose no kernel path.

#### Scenario: Operation comes from the definition
- **WHEN** a fused stage for `p.id < 100` is emitted
- **THEN** its run method calls the `INT64` less-than definition method, and contains no comparison instruction of its own for that operation

#### Scenario: String predicates use the string definitions
- **WHEN** a filter `t.name = "Jamaica"` runs generated over an ASCII column, and a containment filter over values with bytes above `0x7F`
- **THEN** each region runs the same definition as the interpreted kernel, and results equal scalar

#### Scenario: No copied bodies in operator stages
- **WHEN** the constant pools of operator stage classes are inspected
- **THEN** every hash, normalization, comparison and aggregate step is a call of a definition method, and no class references a processor or storage type

#### Scenario: Unresolvable definition fails the region
- **WHEN** a descriptor names a definition method that does not exist with the node's parameter types
- **THEN** the region runs on the scalar evaluators with the reason `EMIT_FAILED`, and the result equals interpreted mode

### Requirement: Plain Java generated stage classes
Fused stages and build-time kernels SHALL be plain Java, one class per region, with no Vector API type, species or mask in kernel sources or stage constant pools; a Vector API kernel exists only as a separate hand-written `codegen.runtime` kernel a stage MAY call as a loop flavour. A stage's loop flavour SHALL be chosen once per batch from exact batch facts (input flatness and may-have-nulls flags, selection form, exact count or density), never per row or from an estimate. A stage's path (generated or interpreted) MAY also be chosen per morsel from known facts: values measured on earlier batches, morsels or executions of stages with the same cache key.

#### Scenario: No Vector API in generated code
- **WHEN** the class bytes of the fused stages of the codegen test regions and every build-time kernel source are scanned
- **THEN** none references `jdk.incubator.vector`

#### Scenario: One form per region
- **WHEN** a fused filter region runs over a dense `ALL` batch and then over a sparse `BITMASK` batch
- **THEN** both batches run loops of the same generated region class, each chosen from the batch's exact facts, and the results equal the scalar evaluators'

### Requirement: Compare-to-bitmask flavour
A compiled filter stage whose run is one signed comparison of a plain 32- or 64-bit column with a constant SHALL evaluate each whole 64-row word of an `ALL` batch with the `VectorFlavors` compare kernel of its operator and width (`compareInt64Word<Op>`, `compareInt32Word<Op>` for `Eq`, `Ne`, `Lt`, `Le`, `Gt`, `Ge`), which takes no operator argument, so a kernel C2 compiles on its own keeps a constant comparison, ANDing one result word with the validity and selection words; partial words and other selections SHALL use the scalar loops. The `SCALAR_FLAVORS` fault mode SHALL compile without Vector API flavours and be part of the stage cache key. Without the `jdk.incubator.vector` module every stage SHALL compile as in the `SCALAR_FLAVORS` mode.

#### Scenario: Flavour equals scalar and forced scalar
- **WHEN** every comparison of an `INT64` or `INT32` column with a constant, in either operand order, runs over every selection form, tails, word edges, sliced bases and nulls, with the flavour and in the forced scalar mode
- **THEN** both equal the scalar evaluators, the flavour evaluates whole words only, and the forced scalar mode never runs it

#### Scenario: Rows per flavour
- **WHEN** a compiled filter stage runs a dense batch of whole words with the flavour
- **THEN** the profile's flavour-row counter of the region counts those rows in multiples of 64

#### Scenario: Forced mode is part of the key
- **WHEN** the stage cache key of one region is computed with and without the forced scalar mode
- **THEN** the two keys differ

#### Scenario: The flavour calls the kernel of its operator
- **WHEN** compiled filter stages for `x < 100` and `x > 100` over an `INT64` column are inspected
- **THEN** the first calls `VectorFlavors.compareInt64WordLt` and the second `compareInt64WordGt`, no operator code is passed, and the two classes differ only in that call and in their definition calls

### Requirement: Constant divisors use their reciprocal
The signed integer division and remainder definitions (`INT64`, `INT32`, `INT16`, `INT8`) SHALL each have a `ByMagic` overload taking, after the operands, the divisor's multiply-shift reciprocal and shift (`DivisorMagic`), equal to the plain definition in value and failure for every operand. A divisor without a reciprocal (0, 1, -1, the 64-bit minimum) SHALL have reciprocal 0, and the overload SHALL then run the plain definition. The `INT128` division and remainder definitions SHALL each have a carrying `ByMagicWide` overload (with its failure method `ByMagicWideFailure`) taking, after the operands, the reciprocal of the divisor's normalized magnitude for a 2-by-1 word division and its normalizing shift (`DivisorMagic.int128Reciprocal`, `int128Shift`), and then the sink, equal to the plain definitions in both words and in failure for every operand; only a divisor whose magnitude is in `[2, 2^63)` SHALL have a non-zero reciprocal, and the overload SHALL otherwise run the plain definition. `StageConstants` SHALL compute the reciprocal of every signed integer slot, `INT128` slots included, when the constants are bound. A fused stage node whose descriptor has the overload and whose divisor is a stage constant SHALL call the overload with its slot's reciprocal, read from the constants once per stage method into locals before any loop; a column divisor and the unsigned widths SHALL call the plain definition. A build-time interpreter kernel with the overload SHALL compute the reciprocal once per batch when its divisor operand is flat and the batch selects at least `KernelLoops.RECIPROCAL_MIN_ROWS` (64) rows, and pass reciprocal 0 otherwise, so the choice is made per batch from exact facts. No divisor value enters the class bytes.

#### Scenario: Reciprocal overloads equal the plain definitions
- **WHEN** every signed width's division and remainder runs plain and by reciprocal over edge and random dividends and divisors, the divisors without a reciprocal included
- **THEN** values and failures are equal, and only 0, 1, -1 and the 64-bit minimum have reciprocal 0

#### Scenario: A constant divisor calls the overload
- **WHEN** fused stages are emitted for `x % 97` over `INT64` and `INT32`, `x / -1000000007` over `INT64`, `x % y` over two columns, and `x % 97` over `UINT64`
- **THEN** the first three call the `ByMagic` overload with the reciprocal read from the constants, and the last two call the plain definition

#### Scenario: The reciprocal is read once per stage method
- **WHEN** the methods of a fused stage for `x % 97` over `INT64` are inspected
- **THEN** every method that calls the overload reads the slot's reciprocal from the constants exactly once, however many loops call it

#### Scenario: Results equal the scalar evaluators over every signed width
- **WHEN** divisions and remainders by 7, -3, 16 and 100 run over the full range of every signed width, nulls included, in interpreted, eager and adaptive modes at 1 and 3 workers
- **THEN** every result equals the truncated quotient and the dividend-signed remainder, and the eager stage runs generated

#### Scenario: INT128 divisions by a constant
- **WHEN** `INT128` divisions and remainders run plain and by reciprocal over edge dividends (`INT128_MIN`, `INT128_MAX`, powers of two, word boundaries) and random ones, by divisors inside and outside `[2, 2^63)` in magnitude, and a fused stage computes `x / c` and `x % c` over an `INT128` column for such constants against the interpreter kernels over batches of more than 64 selected rows
- **THEN** both words and failures equal the plain definitions, the stage calls the `ByMagicWide` overloads once per row and reads the low word with `carriedLow()`, its results equal the interpreter kernels', and `INT128_MIN / -1` fails both with the same error

### Requirement: Decimal factor divisions use the factor's reciprocal
Every decimal definition that divides by its power-of-ten factor `10^k` (`FLOOR` and `CEIL` of a decimal, casts between decimals that lower the scale, and casts from a decimal to an integer type) SHALL take the factor's reciprocal as two kernel constants after its other constants, and divide through it: a one-word computation the `DivisorMagic` magic number and shift of the factor (`FACTOR_MAGIC`, `FACTOR_SHIFT`), a two-word computation the factor's `DivisorMagic.int128Reciprocal` and `int128Shift` (`FACTOR_RECIPROCAL`, `FACTOR_RECIPROCAL_SHIFT`). A factor without a reciprocal (the factor 1, and two-word factors of 2^63 or more) SHALL have reciprocal 0, and the definition SHALL then divide as before. Casts from a decimal to a floating type, upscaling casts and casts to a decimal SHALL take no reciprocal. The interpreter kernels, fused stages and constant folding SHALL pass the same constants, so values and failures do not depend on the tier.

#### Scenario: Factor divisions equal plain division
- **WHEN** every power of ten from 10^0 to 10^18 divides edge and random one-word dividends through its magic number, and every power of ten from 10^0 to 10^38 divides edge and random two-word dividends through its reciprocal, remainder test included
- **THEN** every quotient word and remainder test equals the plain division's, and only 10^0 and the two-word factors from 10^19 have reciprocal 0

#### Scenario: The dividing kernels carry the reciprocal
- **WHEN** the kernel descriptors are listed
- **THEN** the 8 `FLOOR`/`CEIL`, 16 downscaling and 40 decimal-to-integer cast kernels end their constants with the reciprocal of their computation's width, the cast of `DECIMAL(18, 4)` to `INT32` binds the constants 10^4, its magic number and its shift, the downscale of `DECIMAL(38, 30)` to scale 5 binds reciprocal 0, and no other kernel carries a reciprocal constant

#### Scenario: Results do not change
- **WHEN** the native cast fixtures, the decimal rounding cases and 4,000 random decimal-to-decimal casts run through the definitions, and the decimal query tests run in every tier with 1 and 4 workers
- **THEN** every value and failure equals its expectation from before the change

### Requirement: A two-word result may be computed once per row
A 128-bit kernel result SHALL be either a pair of definitions (`Low`, pure, and `High`, with the sink when the kernel is fallible) or one carrying definition `Wide`: a fallible definition that computes the result once, returns the high word and hands the low word to its `ErrorSink` (`carryLow`), with the failure companion `WideFailure`. The interpreter kernels, fused stages and constant folding SHALL call a carrying definition once per row and read the low word back with `ErrorSink.carriedLow()` right after the call. A kernel SHALL be carrying exactly when its definition has a `Wide` body (`KernelDescriptor.carriesLowWord`), and then no `Low` or `High` definition of that name SHALL exist. The decimal quotient and remainder kernels with a 128-bit result (`divideDecimal128To128Wide`, `moduloDecimal128To128Wide`), the `INT128` division and remainder kernels (`divideInt128Wide`, `moduloInt128Wide`) and the downscaling casts to `DECIMAL128` from every decimal width (`downscaleDecimal<w>ToDecimal128Wide`) SHALL be carrying; `DecimalDivision`, `Int128Math.divide` and `remainder`, and `DivisorMagic.int128Quotient`, `int128Remainder` and `divideByFactorWide` SHALL compute a two-word quotient or remainder once and hand its low word to a `LowWordSink`, which `ErrorSink` implements. An infallible two-word kernel SHALL stay a `Low` and `High` pair.

#### Scenario: The emitter calls a carrying definition once
- **WHEN** the 128-bit decimal quotient kernel is rendered for the interpreter, compiled, and run for -2.00 / 3.00 at 7 digits and for a zero divisor
- **THEN** the rendered code calls `divideDecimal128To128Wide` once and reads the low word with `carriedLow()`, with no `Low` or `High` call, and the results are -0.6666667 and `Divide by zero.`

#### Scenario: Carrying kernels exist as one definition
- **WHEN** the kernel descriptors are checked against the definition classes
- **THEN** each carrying descriptor has one public static `Wide` definition taking its operands, constants and the sink and returning `long`, and no `Low` or `High` definition of the same name

#### Scenario: Results do not change
- **WHEN** the seeded quotient and remainder cases, the decimal coverage regions of every tier and the decimal query tests run
- **THEN** every value and failure equals the `BigInteger` and `BigDecimal` expectations, as before the change

#### Scenario: INT128 quotients and remainders are computed once
- **WHEN** `Int128Math.divide` and `remainder` and `DivisorMagic.int128Quotient` run over edge and random dividends by divisors inside and outside `[2, 2^63)` in magnitude, and the `INT128` kernels are rendered for the interpreter with a constant divisor and compiled
- **THEN** the carried and returned words equal the per-word `Int128Math` and `DivisorMagic` results, the rendered code calls `divideInt128ByMagicWide` or `moduloInt128ByMagicWide` once and reads the low word with `carriedLow()`, with no `ByMagicLow` or `ByMagicHigh` call, and a zero divisor fails with `Divide by zero.` or `Modulo by zero.`

### Requirement: Vector arithmetic flavour of interpreter dense loops
The build-time interpreter kernels of `INT64` `+`, `-`, `*` over two unflat operands SHALL evaluate each whole 64-row word of their dense loop with the `VectorArithmetic` word kernel when `VectorArithmetic.ENABLED` holds, and partial words, flat operands and per-row loops SHALL use the scalar loops. `ENABLED` SHALL hold only when the preferred `LongVector` species is at least 512 bits wide or the test-only system property `ladybug4j.forceVectorArithmetic` is `true`. The `INT64` word kernel SHALL store the definitions' wrapped values and return exactly the lanes on which the definition records a failure; a word with any such lane SHALL raise, through the dense loop's per-word re-run of the selected valid lanes in position order, the error the per-row loop raises, and SHALL discard a failure on a null or unselected lane.

#### Scenario: Word kernels equal the definitions
- **WHEN** `int64Word` runs each operation over random, near-2^31, extreme and `Long.MIN_VALUE` operands at unaligned byte offsets
- **THEN** every stored value equals the definition's, and the overflow word has a bit exactly where the definition records a failure

#### Scenario: Dense loops with the flavour equal the per-row loops
- **WHEN** the flavour is forced and `INT64` `+`, `-`, `*` of two columns run over `ALL` and `BITMASK` selections, 0 %, 10 % and 100 % nulls, sliced bases and a tail, with overflowing values under nulls, unselected rows and rows before the base
- **THEN** values and nulls equal the per-row loops' over the same rows, and no error is raised

#### Scenario: A real overflow after garbage lanes
- **WHEN** the flavour is forced and a selected valid row overflows after garbage overflows in earlier lanes and words
- **THEN** the dense loop raises the per-row loop's error, with the same row and message

#### Scenario: The flavour is on only for the measured species
- **WHEN** the preferred species is narrower than 512 bits and the property is not set
- **THEN** `VectorArithmetic.ENABLED` is false and the dense loops run only their scalar lane loops

### Requirement: Dense loops check throw-free fallible kernels once per word
The kernel body extractor SHALL mark a definition body throw-free when it uses no division or remainder and calls only the JDK methods a total body may call and its error sink's `fail()`; a total body is a throw-free body without a sink. A generated interpreter kernel over a fallible overload with the propagating null rule whose bodies are all throw-free SHALL run its dense loops over `ALL` and `BITMASK` selections whether or not an operand may hold a null: it evaluates every lane of a 64-row word without a per-lane check of the error sink, takes the sink once per word, and when the word recorded a failure re-runs the word's selected valid lanes in position order with the per-row failure check. A failure recorded only on null or unselected lanes SHALL be discarded; a failure on a selected valid lane SHALL raise the error the per-row loops raise, at the same row. Other fallible overloads SHALL keep the dense loop only over `ALL` selections without nulls.

#### Scenario: Garbage lanes do not fail
- **WHEN** a checked `INT64` `+`, `-` or `*` runs over an `ALL` or `BITMASK` selection whose null and unselected lanes hold values that overflow, with an unflat or a constant right operand
- **THEN** the results equal those of the same rows evaluated through an `INDEXED` selection, which runs only the per-row loops, and no error is raised

#### Scenario: A real failure raises the per-row error
- **WHEN** a selected valid row overflows after null and unselected lanes overflowed in the same and earlier words, including at the first row of a word and the last row of the batch
- **THEN** the dense loop raises the same error, with the same message and row, as the per-row loops over an `INDEXED` selection of the same rows

#### Scenario: Throw-free marking
- **WHEN** the kernel bodies are extracted
- **THEN** the checked integer `+`, `-` and `*` bodies are throw-free and not total, the integer division and remainder bodies are neither, and every total body is throw-free

### Requirement: Vector DOUBLE arithmetic flavour of interpreter dense loops
The build-time interpreter kernels of `DOUBLE` `+`, `-`, `*` over two unflat operands SHALL evaluate each whole 64-row word of their dense loop with the `VectorArithmetic` word kernel of their operator under the `ENABLED` condition of the `INT64` flavour; other words and loops SHALL stay scalar. The word kernels SHALL store, bit for bit, the values of `addDouble`, `subtractDouble` and `multiplyDouble`, NaN left operands included.

#### Scenario: DOUBLE word kernels equal the definitions bit for bit
- **WHEN** `addDoubleWord`, `subtractDoubleWord` and `multiplyDoubleWord` run over finite values, signed zeros, infinities, extremes, and quiet and signalling NaNs of both signs with payloads, at unaligned byte offsets
- **THEN** every stored value has the raw bits of the definition's result

#### Scenario: DOUBLE dense loops with the flavour equal the per-row loops
- **WHEN** the flavour is forced and `DOUBLE` `+`, `-`, `*` of two columns run over `ALL` and `BITMASK` selections, 0 %, 10 % and 100 % nulls, sliced bases and a tail, with NaN, infinite and negative-zero values
- **THEN** the raw bits of every value and the nulls equal the per-row loops' over the same rows
