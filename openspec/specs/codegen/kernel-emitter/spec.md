# codegen/kernel-emitter Specification

## Purpose
Defines every scalar operation once, as a per-value method, and derives from that one definition both the build-time generated interpreter kernels and the run-time fused query stages, including their null handling and native error order.

## Requirements

### Requirement: One per-value definition per scalar overload
Each implemented scalar overload SHALL have exactly one definition: a public static per-value method over the overload's physical input types. Fixed-width values SHALL be primitives, internal IDs a (table ID, offset) pair of longs, and strings a (segment, offset, length) triple. LIST, ARRAY, STRUCT, MAP and UNION operands and outputs SHALL use bounded borrowed structural access plus primitive positions, resolved from complete types before the loop. A fallible definition SHALL take an error sink as its last argument and SHALL NOT throw for a value error.

#### Scenario: Every overload has its definition
- **WHEN** the kernel descriptors of all implemented scalar overloads are listed
- **THEN** each one names exactly one definition method, and that method exists with the parameter list its physical input types prescribe

#### Scenario: Strings are byte ranges
- **WHEN** the definition of `CONTAINS(STRING, STRING)` is inspected
- **THEN** its parameters are two (segment, offset, length) triples, and no parameter is a `String` or a byte array

#### Scenario: Fallible definitions use the error sink
- **WHEN** the `TO_DATE` definition is evaluated on `"1990-13-01"`
- **THEN** it returns without throwing and the error sink reports one failure

#### Scenario: Structural definition has no ownership
- **WHEN** the definition parameters of a list, struct, map or union operation are inspected
- **THEN** they contain only primitive values and positions, bounded borrowed structural access, existing byte-range arguments and an optional error sink, with no owning vector or per-row Java value object

### Requirement: Failure messages from a companion method
Every fallible definition SHALL have one companion failure method that takes the same value arguments and returns the native error for them. Generated code SHALL call it only on the failure path, and the error it returns SHALL carry the native `v0.22.1` message unchanged.

#### Scenario: Native date message
- **WHEN** a build-time kernel and a fused stage each fail to convert `"2021-02-29"`
- **THEN** both raise the error whose message equals the native conversion message for that input

#### Scenario: No message on success
- **WHEN** a `TO_DATE` kernel converts a batch of valid dates repeatedly
- **THEN** no error object is created and the steady-state allocation budget holds

### Requirement: Checked definition shape
A definition body SHALL consist of statements followed by one final `return`, with no other `return`. It SHALL NOT create objects, throw, use lambdas, switches, labels, `try` or unqualified method calls. Its identifiers SHALL NOT contain `$`. The build SHALL fail, naming the method and the rule, when a definition breaks this shape.

#### Scenario: Forbidden construct
- **WHEN** a definition body contains a `switch` statement or an object creation
- **THEN** the build fails with a message naming the definition method and the violated rule

#### Scenario: Early return
- **WHEN** a definition body contains a `return` before its last statement
- **THEN** the build fails with a message naming the definition method

### Requirement: Build-time generated interpreter kernels
The scalar evaluators SHALL run each scalar overload through a kernel generated at build time from its definition: one class per (operation, physical input types). The kernel SHALL dispatch once per batch on exact batch facts (each operand's flatness and may-have-nulls flag, and the selection form) to a loop chosen for them: a counted dense loop that reads final local segments with linear addressing, or, for combinations the generator does not specialize, a per-row loop over the selected positions. Every loop SHALL write Boolean and validity outputs one 64-bit word at a time and, for a Boolean kernel used as a filter, SHALL write the selection in the same pass. The kernel's Javadoc SHALL record which combinations have a dense loop. The interpreter SHALL contain no hand-written per-operation batch loop.

#### Scenario: Interpreter kernels are generated
- **WHEN** the expression module is built from a clean checkout
- **THEN** every implemented scalar overload's kernel class is a generated build output, and no main source file of the expression module contains a per-operation batch loop

#### Scenario: Same native results
- **WHEN** each implemented function is evaluated over the native expression fixture values through the scalar evaluators
- **THEN** every value and null equals the captured native result

#### Scenario: One-pass filter loop
- **WHEN** the generated `INT64` less-than kernel filters an unflat column against a flat constant over an `ALL` selection
- **THEN** it writes the surviving positions in one pass without a separate Boolean vector or selection pass, and the result equals the row reference evaluator's

#### Scenario: Every fact combination agrees
- **WHEN** each implemented scalar overload is evaluated over every combination of operand flatness, nulls, and selection form, with tails of 0, 1, and 63 rows and an unaligned sliced base
- **THEN** every value, null, selection, and error equals the row reference evaluator's

### Requirement: Reproducible kernel generation
Generated kernel sources and extracted definition bodies SHALL be build outputs that are never committed or hand-edited. Generating them twice from the same definitions SHALL produce byte-identical files, and the build's verification SHALL fail otherwise.

#### Scenario: Regeneration is byte-identical
- **WHEN** the kernel generation and body extraction run twice from the same sources
- **THEN** both runs produce byte-identical files, and the verification task passes

#### Scenario: No committed generated kernel
- **WHEN** the repository tree is listed
- **THEN** no generated kernel source or extracted body file is tracked

### Requirement: Null rules belong to the emitter
The emitter SHALL apply each descriptor's null rule identically in both outputs. Propagating rules SHALL skip the definition for a row with a null input and produce null. The three-valued `AND` and `OR` rules SHALL derive validity from both inputs' values and validity. The null-sensitive rule SHALL pass input validity to the definition and produce a valid result.

#### Scenario: Propagating rule skips the body
- **WHEN** `TO_DATE` receives a null input row holding the bytes `"x"`
- **THEN** the result row is null and no error is recorded, in both outputs

#### Scenario: Three-valued AND in both outputs
- **WHEN** `AND` combines false with null, and true with null, through a build-time kernel and a fused stage
- **THEN** both outputs give false and null respectively

#### Scenario: Three-valued OR in both outputs
- **WHEN** `OR` combines true with null, and false with null, through a build-time kernel and a fused stage
- **THEN** both outputs give true and null respectively

#### Scenario: Propagating rule skips a failing body
- **WHEN** `INT64` division receives a null dividend over a zero divisor
- **THEN** the result row is null and no error is recorded, in both outputs

### Requirement: Deferred first-error protocol in fused stages
A fused stage SHALL evaluate its rows without throwing. It SHALL evaluate each fallible node only at the rows where the three-valued short-circuit of expression/scalar-engine requirement "Short-circuit evaluation and first error" needs it, SHALL record, per fallible node, the lowest row where that node fails, and SHALL skip only the rest of a failing row. After its loop it SHALL raise exactly the error the row reference evaluator reports for the same input: the lowest-numbered failing node in the row reference evaluator's post order, at that node's lowest failing row, before any selection result.

#### Scenario: Earlier node wins over earlier row
- **WHEN** a filter `TO_DATE(a) < d AND TO_DATE(b) < d` fails for `a` only at row 9 and for `b` only at row 2, where `TO_DATE(a) < d` is true at row 2
- **THEN** the fused stage reports the conversion error of `TO_DATE(a)` at row 9, as the row reference evaluator does

#### Scenario: Short-circuited node records no error
- **WHEN** a filter `TO_DATE(a) < d AND TO_DATE(b) < d` fails for `b` only at a row where `TO_DATE(a) < d` is false
- **THEN** the fused stage records no error for that row, and the selection equals the row reference evaluator's

#### Scenario: Error before empty selection
- **WHEN** a filter's predicate fails at one selected row and is false at every other selected row
- **THEN** the batch fails with the conversion error, and the empty selection is not reported

#### Scenario: Error within one step
- **WHEN** a projection's date conversion fails at rows 4 and 7 of a batch
- **THEN** the error reports row 4

### Requirement: Generated-stage coverage rule
Every implemented scalar overload SHALL be fusable unless its descriptor states a non-empty reason why not. A region with a node whose overload is not fusable, or that has no definition, SHALL run on the scalar evaluators with that reason recorded in the explain report and the profile.

#### Scenario: Every fusable overload compiles
- **WHEN** a one-node filter region is compiled for every implemented scalar overload whose descriptor states no reason, with flat and unflat inputs
- **THEN** each region compiles, runs generated, and returns the scalar evaluators' result

#### Scenario: Stated reason falls back
- **WHEN** a test descriptor states a reason that its overload is not fusable, and a region using it is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, and the explain report names the node and that reason

#### Scenario: Overload without a definition
- **WHEN** a region whose predicate uses an operation with no kernel definition is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, the report names the node and the fallback reason, and the result equals interpreted mode

### Requirement: Definition bodies are versioned
The extracted definition bodies SHALL have one fingerprint that is part of every fused stage's cache key. A test SHALL pin that fingerprint together with every descriptor version, so that changing a definition body fails the build until the affected descriptor version and the pin change.

#### Scenario: Body edit without version bump
- **WHEN** a definition body changes and no descriptor version changes
- **THEN** the version pin test fails and names the changed fingerprint

#### Scenario: Fingerprint in the key
- **WHEN** two fused stages are keyed under two different body fingerprints
- **THEN** their cache keys differ

### Requirement: Structural operations remain single source
Implemented list, struct, map and union operations SHALL have checked per-value definitions and build-time generated selected-row loops. Structural traversal and byte movement SHALL compose existing shared nested operations and scalar leaf definitions. Lambda child expressions SHALL use the same generated kernels as ordinary expressions. A handwritten nested expression interpreter or duplicate leaf semantics SHALL not be introduced.

#### Scenario: Extract definition coverage
- **WHEN** list extraction, struct field extraction or map extraction runs in a generated batch loop and in the independent row reference evaluator
- **THEN** both call the one definition of that operation, including its validation, while their row/null loop handling remains independent

#### Scenario: Shared comparison
- **WHEN** lists, structs, maps or unions are compared in an expression and used as grouping keys
- **THEN** their structural helpers compose the existing shared nested comparison/equality/hash operations and scalar definitions, without a second implementation of leaf semantics

### Requirement: Structural fusion limits are explicit
A list, struct, map or union region requiring child traversal, output growth or lambda row-domain changes beyond the fused ABI SHALL run through its complete generated interpreter with a specific non-empty unfusable reason in EXPLAIN and profiling. Other eligible scalar regions SHALL remain compilable. Structural contexts SHALL never be stored in generated classes or global caches.

#### Scenario: Eager list fallback
- **WHEN** eager execution prepares a LIST_FILTER region requiring a separate child domain
- **THEN** it returns the same result as interpreted mode, reports the child-domain fusion boundary and still compiles independent eligible scalar regions

#### Scenario: Eager struct fallback
- **WHEN** eager execution prepares `STRUCT_PACK` and `MAP_EXTRACT` regions next to an INT64 comparison
- **THEN** results equal interpreted mode, each structural region reports its specific fusion boundary, and the comparison region still compiles

#### Scenario: No unsafe captured state
- **WHEN** generated classes and cache metadata for a query containing nested operands are inspected
- **THEN** classes contain no retained views, segments, raw addresses or structural contexts, type-dependent keys distinguish child types and array sizes, and struct field names and union members are resolved per evaluator, so no generated class or cache key depends on them

### Requirement: Arithmetic definitions are checked and non-throwing
Each implemented integer arithmetic overload SHALL have one per-value definition over the Java primitive of its type's width (`byte`, `short`, `int` or `long`, with unsigned types held in the same-width primitive, and a 128-bit type as two `long` words) that detects overflow and zero divisors with plain arithmetic, reports a failure through the error sink, and never throws. Its companion failure method SHALL return the native error for the same operands, choosing between the overflow and the zero-divisor message. Integer, 128-bit and decimal casts, decimal arithmetic, casts from a floating type to an integer type, and the multiplying temporal unit conversions SHALL follow the same shape. Floating arithmetic overloads, the other floating casts and the dividing temporal unit conversions SHALL be infallible definitions without an error sink.

#### Scenario: Definition shape
- **WHEN** the arithmetic definitions are checked by the build
- **THEN** each fallible definition passes the checked definition shape, takes an error sink as its last argument, and calls no method that throws, and each infallible floating definition passes the checked definition shape without an error sink

#### Scenario: Companion chooses the message
- **WHEN** the division companion is called with divisor zero and with `INT64` minimum over `-1`
- **THEN** it returns the zero-divisor runtime error and the overflow error respectively, with native's messages

#### Scenario: Both outputs agree on failures
- **WHEN** a build-time kernel and a fused stage evaluate the same overflowing and zero-divisor rows
- **THEN** both raise the same error at the same row

#### Scenario: Unsigned definitions
- **WHEN** the `UINT64` addition, multiplication, division and comparison definitions are evaluated on operands at and above 2^63
- **THEN** they use unsigned semantics, detect `UINT64` overflow, and agree with the row reference evaluator

#### Scenario: Floating-to-integer cast companion
- **WHEN** the companion of the `DOUBLE`-to-`INT8` cast is called with 300.5 and with NaN
- **THEN** it returns native's overflow messages for those values, with the value in `%f` text, and the message is formatted only on the failure path

#### Scenario: Decimal cast companion
- **WHEN** the companion of the `DECIMAL(5, 1)`-to-`DECIMAL(4, 1)` cast is called with the scaled integer 10000
- **THEN** it returns `Decimal Cast Failed: input 1000.0 is not in range of DECIMAL(4, 1)` with native's exception prefix, formatted only on the failure path

#### Scenario: Timestamp conversion companion
- **WHEN** the companion of the `TIMESTAMP_MS`-to-`TIMESTAMP` conversion is called with `Long.MAX_VALUE`
- **THEN** it returns `Value 9223372036854775807 * 1000 is not within INT64 range.` with native's overflow exception prefix, formatted only on the failure path; native wraps this value silently, so the failure is beyond native

### Requirement: One definition per integer operation and type
Every comparison, arithmetic operator and cast over the integer types SHALL be one per-value definition per operation and type, read by the build-time interpreter kernels, the fused stages and, through the row reference evaluator's independent implementation, the differential tests. `SERIAL` SHALL reuse the `INT64` definitions where native semantics are equal, and its own error text where native's differs. Every integer operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented integer overloads and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's results and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

### Requirement: One definition per floating operation and type
Every comparison, arithmetic operator, `^` and cast over `FLOAT` and `DOUBLE` SHALL be one per-value definition per operation and type, read by the build-time interpreter kernels, the fused stages and, through the row reference evaluator's independent implementation, the differential tests. The IEEE `FLOAT` and `DOUBLE` equality definitions SHALL serve the `=` overloads and join key equality, and the grouping equality definitions SHALL serve only grouping key equality. Every floating operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented floating overloads and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's result bit patterns and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: Equality definitions are reused
- **WHEN** the version pin is read
- **THEN** it holds one IEEE equality body and one grouping equality body for each of `FLOAT` and `DOUBLE`, the `=` descriptors of both types name the IEEE bodies, and no descriptor names a grouping body

### Requirement: 128-bit definitions are word-split
Every operation whose result is `INT128` or `UINT128` SHALL be defined as two per-value definitions over the operands' `long` words: one returning the result's low word and one returning its high word, the latter taking the error sink when the operation can fail. Both SHALL be pure functions of the operand words, so a kernel or fused stage may evaluate them in either order. Shared 128-bit steps SHALL be qualified calls to one static helper class that allocates nothing.

#### Scenario: Words agree with the reference
- **WHEN** every 128-bit arithmetic and cast definition pair is evaluated over seeded operands with carries, borrows and both signs
- **THEN** the low and high words equal the `BigInteger` result's two's-complement words, and the failure rows equal the reference's

#### Scenario: No allocation per value
- **WHEN** the allocation-budget test runs a steady-state `INT128` addition, multiplication and division kernel over batches
- **THEN** no bytes are allocated per batch

### Requirement: One definition per exact numeric operation and type
Every comparison, arithmetic operator and cast over `INT128`, `UINT128` and `DECIMAL` SHALL be one definition per operation and physical type, read by the build-time interpreter kernels and the fused stages. A decimal definition SHALL take its precision bound and rescaling factor as arguments; it SHALL NOT read the precision or scale per value from the vector. Every exact numeric operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented exact numeric overloads and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's results and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: Decimal definitions are scale-generic
- **WHEN** the definitions of decimal `+` over `INT64` and a decimal-to-decimal cast are listed
- **THEN** one definition serves every precision and scale of that physical type, taking the bound and factor as arguments

### Requirement: One definition per timestamp operation and type
Every cast among `DATE` and the timestamp types SHALL be composed of per-value unit-conversion definitions over `long` and `int`, one per conversion step native uses, read by the build-time interpreter kernels and the fused stages. Timestamp comparisons, hashes and order-key normalization SHALL reuse the `INT64` definitions, because native compares, hashes and orders the stored `INT64` value. Every timestamp operation SHALL have a build-time interpreter kernel.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented timestamp comparisons and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's results and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: No timestamp-specific comparison body
- **WHEN** the definitions are listed
- **THEN** no comparison, hash or order-key definition exists for a timestamp type, and the timestamp comparison kernels resolve to the `INT64` definitions

#### Scenario: No allocation per value
- **WHEN** the allocation-budget test runs steady-state `TIMESTAMP_NS`-to-`TIMESTAMP` and `TIMESTAMP`-to-`DATE` cast kernels over batches
- **THEN** no bytes are allocated per batch

### Requirement: Hot kernel loops keep rare paths out of the loop
A generated dense kernel loop and every helper inlined into it SHALL contain no branch that depends on the batch end, the end of a buffer, or another fact that changes once per batch; such work SHALL run once, before or after the loop, in a separate method. A test SHALL run steady-state dense loops of representative kernels in a fresh JVM and fail when a kernel method or a bitmap helper is deoptimized more than twice after warm-up. The fresh JVM SHALL compile in the foreground (`-Xbatch`), so every compilation and every trap happens at the same invocation count however busy the machine is, and a compilation that machine load delays never lands after the fixed warm-up.

#### Scenario: Last bitmap word
- **WHEN** a dense loop processes a batch whose row count is not a multiple of 64
- **THEN** no word load or store inside the loop takes a byte-wise path: the loop runs only when every bitmap it reads or writes a word at a time is padded through the batch's last row, which is checked once before the loop, and a batch over an unpadded foreign bitmap runs the per-row loops

#### Scenario: No recompilation storm
- **WHEN** the guard test warms INT64 and DOUBLE compare kernels with and without nulls over `ALL` and `BITMASK` selections
- **THEN** no kernel method or bitmap helper is deoptimized more than twice after warm-up

### Requirement: Value-semantic row operations are kernel definitions
The key hash of every scalar leaf key type, the combine step, the IEEE and grouping equality of `FLOAT` and `DOUBLE`, and the order-key value normalization SHALL be per-value kernel definitions with the checked definition shape, extracted with every other body and covered by the body fingerprint. Key equality of the other key types SHALL reuse the comparison definitions. Nested key traversal SHALL compose the leaf and combine definitions through one shared structural implementation.

#### Scenario: Row-operation bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for the hash of every scalar leaf key type, `INT128` and `UINT128` included, for the combine step, for `FLOAT` and `DOUBLE` IEEE equality and grouping equality, and for the order-key normalization of `BOOL`, every signed integer width (`INT8`, `INT16`, `INT32`, `INT64`), every unsigned integer width (`UINT8`, `UINT16`, `UINT32`, `UINT64`), each word of `INT128` and `UINT128`, `FLOAT` and `DOUBLE`

#### Scenario: No version line for traversal
- **WHEN** the version pin is read
- **THEN** it holds no line for structural traversal, which adds no scalar definition, and each integer-width, floating and exact numeric definition has its own line

#### Scenario: Composite hashing reuses leaf definitions
- **WHEN** a nested key is hashed through scalar-position access, selected-vector hashing and a hash-table probe
- **THEN** all paths call the same structural traversal, leaf hashes and combine definition, without reimplementing scalar semantics or adding a nested expression backend

### Requirement: Definitions read no vector or segment
A per-value definition SHALL NOT read a vector, view, lease or segment itself: its compiled method SHALL name no vector, view or memory-lease type in its descriptor or code, SHALL invoke no `MemorySegment` method, and SHALL take a `MemorySegment` only as the segment of a string's (segment, offset, length) triple. Bounded borrowed structural access of `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` operands stays allowed. Operand access belongs to the loops that call the definition.

#### Scenario: Definitions read no vector or segment
- **WHEN** the architecture test scans the compiled methods of every definitions class
- **THEN** no method names a vector, view or memory-lease type in its descriptor or in any member, type or call-site reference of its code, none invokes a `MemorySegment` method or reads a `MemorySegment` field, and every `MemorySegment` parameter starts a (segment, `long` offset, `int` length) triple

#### Scenario: The scan catches a planted violation
- **WHEN** the same scan runs over a test-only definitions class whose methods read a view, read a byte from a string segment, take a lone segment, and reach the view of a structural access
- **THEN** it reports each of the four methods, and it reports nothing for a test-only class whose definitions only take primitives, pass a string triple on, and use structural access by position

### Requirement: One definition per interval operation
Each `INTERVAL` operation SHALL have one per-value definition over two `long` words per interval operand. A definition with an `INTERVAL` result SHALL be a low and high pair; the high body SHALL detect the failure of all three fields, because the low body has no error sink, and its failure companion SHALL return the error for the same operands. No definition SHALL throw or allocate.

#### Scenario: Definition shape
- **WHEN** the extracted interval definitions are read
- **THEN** each takes two `long` arguments per interval operand, its result pair has the same arguments, and its null rule is propagation

#### Scenario: Failure in a low-word field
- **WHEN** an `INTERVAL` addition overflows only `months`, which only the low body computes
- **THEN** the high body reports the failure, and the companion names the interval overflow

#### Scenario: Both outputs agree
- **WHEN** seeded operands run through the low and high bodies
- **THEN** whenever no failure is reported, the two words equal the row reference result

#### Scenario: Zero divisor is not thrown
- **WHEN** an interval division receives a zero divisor
- **THEN** neither body throws, and the failure companion returns `Runtime exception: Divide by zero.`

### Requirement: Fused stages call the definition methods
A fused query stage SHALL compute each node by an `invokestatic` of the node's definition method, the same static method the build-time kernels call. It SHALL contain no per-operation code other than those calls and the emitter's loop, null-rule and error skeleton, and SHALL NOT copy a definition's body.

#### Scenario: Operation comes from the definition
- **WHEN** a fused stage for `p.id < 100` is emitted
- **THEN** its run method calls the `INT64` less-than definition method, and contains no comparison instruction of its own for that operation

### Requirement: Definition methods resolve exactly
The emitter SHALL resolve each definition method by its owner class, its name, and the parameter and return types of the node's physical types. A definition that does not resolve to exactly one public static method SHALL fail the region with the fallback reason `EMIT_FAILED`.

#### Scenario: Unresolvable definition fails the region
- **WHEN** a descriptor names a definition method that does not exist with the node's parameter types
- **THEN** the region runs on the scalar evaluators with the reason `EMIT_FAILED`, and the result equals interpreted mode

### Requirement: Plain Java generated stage classes
Fused stages and build-time kernels SHALL be plain Java: no Vector API type, species, or mask SHALL appear in the build-time kernels' source or in the constant pool of a fused stage's class. A generated stage SHALL be one class per region. A Vector API kernel SHALL be added only as a separate hand-written kernel with a decision record; a compiled stage MAY call such a kernel of `codegen.runtime` as one of its loop flavours (change 151.3).

#### Scenario: No Vector API in generated code
- **WHEN** the class bytes of the fused stages of the codegen test regions and every build-time kernel source are scanned
- **THEN** none references `jdk.incubator.vector`

### Requirement: Loop flavours from exact batch facts
A generated stage's loop flavour SHALL be chosen once per batch from exact facts of that batch: the flatness of each input, whether each input may hold nulls, the selection form, and the selection's exact count or density over the batch. A flavour SHALL NOT be chosen per row. A choice made from an estimate rather than from an exact batch fact SHALL exist only with a decision record in `docs/not-for-humans/kernel-decisions.md` that shows its measured win over the exact-fact choice.

#### Scenario: One form per region
- **WHEN** a fused filter region runs over a dense `ALL` batch and then over a sparse `BITMASK` batch
- **THEN** both batches run loops of the same generated region class, each chosen from the batch's exact facts, which may include its exact selected count, and the results equal the scalar evaluators'

### Requirement: Compare-to-bitmask flavour
A compiled filter stage whose rows run is one signed comparison of a plain 32- or 64-bit column with a constant SHALL evaluate each whole 64-row word of an `ALL` batch with the `VectorFlavors` compare kernel, as one result word ANDed once with the validity and selection words; partial words and other selections SHALL use the stage's scalar loops. Results, validity and selection SHALL equal the scalar evaluators'.

#### Scenario: Flavour equals scalar and forced scalar
- **WHEN** every comparison of an `INT64` or `INT32` column with a constant, in either operand order, runs over every selection form, tails, word edges, sliced bases and nulls, with the flavour and in the forced scalar mode
- **THEN** both equal the scalar evaluators, the flavour evaluates whole words only, and the forced scalar mode never runs it

#### Scenario: Rows per flavour
- **WHEN** a compiled filter stage runs a dense batch of whole words with the flavour
- **THEN** the profile's flavour-row counter of the region counts those rows in multiples of 64

### Requirement: Forced scalar flavour mode
The `SCALAR_FLAVORS` test mode of `CodegenOptions.Fault` SHALL compile every stage without Vector API flavours, SHALL be part of the stage cache key, and SHALL be selectable in the benchmark runner as the engine option `codegen.vectorFlavors=false`.

#### Scenario: Forced mode is part of the key
- **WHEN** the stage cache key of one region is computed with and without the forced scalar mode
- **THEN** the two keys differ

### Requirement: Aggregate state steps are kernel definitions
The per-value steps of `COUNT_STAR`, `COUNT`, `SUM` and `AVG` (the count steps, a signed and an unsigned integer sum step over the value widened to 64 bits, word-split into the 128-bit state, the floating sum step and the `INT128` and `UINT128` sum steps) SHALL be per-value kernel definitions with the checked definition shape, each with an overflow test definition that the caller evaluates before the step. The interpreted update loops and the generated operator stages SHALL both call them.

#### Scenario: Step bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for each count step, for the signed and unsigned integer sum steps, which serve every integer width, for the floating, `INT128` and `UINT128` sum steps, and for each step's overflow test, each covered by the body fingerprint, as the key hash and order-key normalization bodies are

#### Scenario: Both paths call the step
- **WHEN** the interpreted grouped and one-entry `SUM` loops and a generated aggregate stage over `INT32` are inspected
- **THEN** each calls the same signed sum-step and overflow-test definitions, and no other method adds a value into a sum state

#### Scenario: Overflow test
- **WHEN** the signed sum step's overflow test adds 1 to a state holding the largest `INT128` value
- **THEN** it reports an overflow, and the loop raises native's `INT128` add overflow message

### Requirement: Operator stages call the definition methods
A generated operator stage SHALL compute each key hash, combine, order-key normalization and aggregate step by an `invokestatic` of its definition method, and `MIN` and `MAX` by the comparison definitions, with no per-operation code besides the emitter's loop, null-rule and error skeleton.

#### Scenario: No copied bodies
- **WHEN** the constant pools of the operator stage classes of the benchmark plans are inspected
- **THEN** every hash, normalization, comparison and aggregate step is a call of a definition method, and no class references a processor or storage type
