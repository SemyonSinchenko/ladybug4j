# registry Specification

## Purpose

Defines the function registry the binder resolves calls against: descriptor families, overload resolution, the implemented built-in overloads, kernel descriptors, and the shape of the one per-value definition every scalar operation and operator row step has. Today the registry is closed and built in; its descriptor and definition contract is the shape a future function extension point would reuse.

## Requirements

### Requirement: Function registry descriptors
The registry SHALL expose scalar, aggregate, table and rewrite descriptor families by upper-cased function name. Each resolved scalar or aggregate overload SHALL declare parameter and return types, null rule, determinism, side effects, error behavior, implementation identity, vector capability and codegen ABI version. A rewrite set SHALL declare only its overloads as parameter-type lists, with no return type and no kernel.

#### Scenario: Resolved overload metadata
- **WHEN** `CONTAINS(STRING, STRING)` is resolved
- **THEN** the overload reports return `BOOLEAN`, null-propagating, deterministic, side-effect free, and its implementation identity and ABI version

#### Scenario: Rewrite function set
- **WHEN** the rewrite set for `id` is looked up
- **THEN** the registry returns `ID` with the overloads `(NODE)`, `(REL)`, `(STRUCT)` in that order

### Requirement: Unimplemented registry entries
The table functions of binder/query-binding "In-query CALL binding" SHALL be implemented; every other table function SHALL fail with `LBJ-function-table-functions` naming it. A rewrite function without a rewrite set, and a function the committed native function-name list knows but the registry lacks, SHALL fail with `LBJ-function-unsupported-builtin` after its arguments are bound. Comparisons and `COUNT` SHALL register every native overload, those over unsupported types marked `UNIMPLEMENTED`.

#### Scenario: Table function placeholder
- **WHEN** a table function outside the implemented set is requested
- **THEN** the registry fails with `LBJ-function-table-functions` naming it

#### Scenario: Known but unregistered functions
- **WHEN** `MATCH (a:Person)-[r:knows]->(b:Person) RETURN start_node(r)` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin`

### Requirement: Overload resolution
Scalar overloads SHALL resolve by cast-cost matching and tie-breaking (function/numeric "Implicit casts and common types"); aggregates SHALL match exact types and the `DISTINCT` flag; comparisons SHALL combine operand types by the common-type rules and force-cast both sides. An unknown function MUST fail with a binder error naming it, an argument mismatch with one naming the function, actual types and expected signatures, and incomparable types with one naming both.

#### Scenario: Unknown function
- **WHEN** a query calls `dummy(p.ID)`
- **THEN** binding fails with a binder error naming `DUMMY`

#### Scenario: Argument mismatch
- **WHEN** a query calls `CONTAINS` with an `INT64` and a `STRING`
- **THEN** binding fails with the argument-mismatch binder error listing actual and expected signatures, unless an implicit cast makes the call valid

#### Scenario: Comparison type mismatch
- **WHEN** a query compares operands that the common-type rules cannot combine, such as `DATE` and `INT64`
- **THEN** binding fails with a binder error naming both types

#### Scenario: Comparison needing a runtime cast
- **WHEN** a query compares a `DATE` property with a `STRING` property, which needs a runtime string cast
- **THEN** binding fails with the stable unsupported-feature diagnostic for casts

### Requirement: Implemented scalar operators
The registry SHALL implement the six comparisons over `BOOL`, integer, `SERIAL`, 128-bit, `DECIMAL`, floating, `DATE`, timestamp, `INTERVAL`, `STRING` and `INTERNAL_ID`; three-valued `AND`, `OR`, `NOT`; `XOR` over `BOOL`, null when either operand is null; `IS_NULL`, `IS_NOT_NULL`; `CONTAINS`, `STARTS_WITH`, `ENDS_WITH`; `+ - * / %`, `NEGATE` over integer, `SERIAL`, 128-bit and floating types, decimal `+ - * %`, `NEGATE`, `^` over `DOUBLE`, and the casts, functions and operators of function/numeric and function/temporal. Other operators MUST fail.

#### Scenario: Aggregate result comparison
- **WHEN** `COUNT(p.ID) > 0` is bound
- **THEN** it binds to `GREATER_THAN` over an `INT64` aggregate result and an `INT64` constant, typed `BOOLEAN`

#### Scenario: STARTS WITH and ENDS WITH bind to their functions
- **WHEN** `MATCH (p:Person) WHERE p.firstName STARTS WITH "A" AND p.firstName ENDS WITH "n" RETURN p.ID` is bound
- **THEN** the predicate's conjuncts are the `STARTS_WITH` and `ENDS_WITH` functions over `STRING`, typed `BOOL`

#### Scenario: NOT binding
- **WHEN** `MATCH (p:Person) WHERE NOT p.ID > 3 RETURN p.ID` is bound, and `NOT` is applied to an operand that is not `BOOL`
- **THEN** the first predicate is a nullable `NOT` of type `BOOL` with unique name `NOT(` child name `)`, and the second operand goes through the same implicit cast to `BOOL` as an `AND` operand, with the same error or unsupported-cast diagnostic

#### Scenario: Same-type overloads
- **WHEN** each comparison and arithmetic operator is bound with two operands of the same integer type, for every type from `INT8` to `UINT64`, and with two `FLOAT` and two `DOUBLE` operands
- **THEN** it binds that type's overload with no cast, and arithmetic returns that type

#### Scenario: Power
- **WHEN** `RETURN 2 ^ 3, n.f ^ 2` is bound with a `FLOAT` property `f`
- **THEN** each item binds the `DOUBLE` overload of `^` over operands cast to `DOUBLE` and is typed `DOUBLE`

#### Scenario: XOR
- **WHEN** `MATCH (p:Person) WHERE p.ID = 1 XOR p.ID = 2 RETURN p.ID` is bound, `RETURN true XOR false, true XOR true, null XOR true` is folded, and `p.id > 1 XOR p.id % 2 = 1` filters ids 0 to 3
- **THEN** the predicate is the `XOR` function over two `BOOL` operands, the folded values are true, false and null, and the filter keeps ids 1 and 2

### Requirement: Implemented aggregate overloads
The registry SHALL bind, with and without `DISTINCT`: `SUM` and `AVG` over every integer type `INT8` to `UINT64`, `SERIAL`, `INT128`, `UINT128`, `DOUBLE`, `FLOAT`; `MIN` and `MAX` over those plus `BOOL`, `DATE`, each timestamp type, `INTERVAL`, `STRING`. Result types: `SUM` `INT128` over signed, `UINT128` over unsigned, `DOUBLE` over floating; `AVG` `DOUBLE`; `MIN`/`MAX` the argument type; all nullable. Beyond native, whose overload lists leave `DECIMAL` out, `SUM`, `AVG`, `MIN`, `MAX` and `COUNT` also bind over `DECIMAL(p, s)`, appended after native's overloads so that a mismatch message lists them last: `SUM` returns `DECIMAL(38, s)`, `AVG` `DECIMAL(38, s')` with `s' = max(s, min(6, 38 − (p − s)))`, `MIN`/`MAX` `DECIMAL(p, s)`; the result type is derived from the argument's precision and scale. `COLLECT` over `DECIMAL(p, s)` returns `LIST(DECIMAL(p, s))`, as native. `COUNT`, `COUNT_STAR` are non-nullable `INT64`.

#### Scenario: Result types and nullability
- **WHEN** `RETURN SUM(p.ID), AVG(p.ID), MIN(p.birthday), MAX(p.firstName), COUNT(p.ID)` is bound over `MATCH (p:Person)`
- **THEN** the item types are `INT128`, `DOUBLE`, `DATE`, `STRING` and `INT64`, and only `COUNT` is non-nullable

#### Scenario: Integer-width, floating and 128-bit aggregate types
- **WHEN** `SUM`, `AVG`, `MIN` and `MAX` are bound over an `INT8`, a `FLOAT`, a `DOUBLE`, an `INT128` and a `UINT128` property, and `SUM` over each unsigned type
- **THEN** the types are `INT128`, `DOUBLE`, `INT8`, `INT8`; `DOUBLE`, `DOUBLE`, `FLOAT`, `FLOAT`; `DOUBLE` four times; `INT128`, `DOUBLE`, `INT128`, `INT128`; `UINT128`, `DOUBLE`, `UINT128`, `UINT128`; and `UINT128` for every unsigned `SUM`

#### Scenario: Decimal, timestamp and interval aggregates
- **WHEN** `SUM`, `AVG`, `MIN` or `MAX` is bound over a `DECIMAL(18, 2)` property, `MIN`, `MAX` and `COUNT` over each timestamp type and `INTERVAL`, `SUM` and `AVG` over `TIMESTAMP` and `INTERVAL`, and `COUNT` over the decimal
- **THEN** the decimal ones are `DECIMAL(38, 2)`, `DECIMAL(38, 6)`, `DECIMAL(18, 2)` and `DECIMAL(18, 2)`, nullable, the temporal `SUM`/`AVG` fail with the argument-mismatch binder error, the temporal `MIN`/`MAX` have the property's type and are nullable, `COUNT` is a non-nullable `INT64`, and a `COUNT` mismatch lists `DISTINCT (DECIMAL) -> INT64` and `(DECIMAL) -> INT64` among the expected signatures, and a `SUM` mismatch lists `DISTINCT (DECIMAL) -> DECIMAL` and `(DECIMAL) -> DECIMAL` last

#### Scenario: No overload or unsupported type
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound, and `SUM` or `MIN` over an argument whose type support class is not `QUERY`
- **THEN** the first fail with the argument-mismatch binder error, and the last with the stable unsupported-types diagnostic

#### Scenario: Decimal aggregate types at the edges
- **WHEN** `SUM`, `AVG`, `MIN`, `MAX` and `COLLECT`, with and without `DISTINCT`, are bound over `DECIMAL(4, 1)`, `DECIMAL(18, 2)`, `DECIMAL(38, 10)` and `DECIMAL(38, 20)` properties
- **THEN** `SUM` is `DECIMAL(38, s)`, `AVG` is `DECIMAL(38, 6)`, `DECIMAL(38, 6)`, `DECIMAL(38, 10)` and `DECIMAL(38, 20)`, `MIN`/`MAX` keep the argument type and `COLLECT` is a list of it, pinned by binder unit tests; the binder corpus entries `exact-aggregate-decimal-sum`, `-avg`, `-min`, `-max` and `-distinct` record native's mismatch error as beyond native, and `exact-aggregate-decimal-collect` binds as native does

### Requirement: Kernel descriptors
Each implemented kernel SHALL have one immutable, versioned descriptor stating its per-value definition method, physical input and output types, null rule, error behavior, side effect, whether it is fusable and if not why, relative per-row cost, kernel ABI version, and optionally its native source location. Descriptors SHALL be the single place the kernel emitter reads these facts from.

#### Scenario: Descriptor coverage
- **WHEN** the descriptor registry is compared with the implemented function overloads
- **THEN** every implemented overload has exactly one descriptor for its physical types, and every descriptor's null rule, error behavior and side effect equal the overload's

#### Scenario: Definition named
- **WHEN** the descriptor of `LESS_THAN(INT64, INT64)` is looked up
- **THEN** it names the `INT64` less-than definition method, and states no reason against fusion

### Requirement: Registry and definition versions are pinned
`FunctionRegistry.VERSION` SHALL be pinned with a fingerprint of every descriptor, rewrite set and the committed native function-name list, and the extracted definition bodies SHALL have one fingerprint pinned with every descriptor version and included in every fused stage's cache key. A registry or definition-body change without the matching version change SHALL fail `./gradlew check`. Verifying the name list MUST NOT need the `ladybug/` checkout.

#### Scenario: Unbumped change
- **WHEN** a descriptor, a rewrite function set or a definition body changes without a version bump
- **THEN** `./gradlew check` fails, the version pin test naming the changed fingerprint

#### Scenario: Fingerprint in the key
- **WHEN** two fused stages are keyed under two different body fingerprints
- **THEN** their cache keys differ

### Requirement: One per-value definition per overload
Each implemented built-in scalar overload SHALL have exactly one definition: a public static per-value method over its physical input types. Fixed-width values SHALL be primitives, internal IDs a (table ID, offset) pair of longs, strings a (segment, offset, length) triple; LIST, ARRAY, STRUCT, MAP and UNION operands SHALL use bounded borrowed structural access plus primitive positions. A fallible definition SHALL take an error sink as its last argument and SHALL NOT throw for a value error.

#### Scenario: Every overload has its definition
- **WHEN** the kernel descriptors of all implemented built-in scalar overloads are listed
- **THEN** each one names exactly one definition method, and that method exists with the parameter list its physical input types prescribe

#### Scenario: Strings are byte ranges
- **WHEN** the definition of `CONTAINS(STRING, STRING)` is inspected
- **THEN** its parameters are two (segment, offset, length) triples, and no parameter is a `String` or a byte array

#### Scenario: Fallible definitions use the error sink
- **WHEN** the `TO_DATE` definition is evaluated on `"1990-13-01"`
- **THEN** it returns without throwing and the error sink reports one failure

#### Scenario: Structural definition has no ownership
- **WHEN** the definition parameters of a list, struct, map or union operation are inspected
- **THEN** they contain only primitive values and positions, bounded borrowed structural access, byte-range arguments and an optional error sink, with no owning vector or per-row Java value object

### Requirement: Failure messages from a companion method
Every fallible definition SHALL have one companion failure method taking the same value arguments and returning the error for them, choosing the error kind (conversion, runtime or overflow) where an operation has several, such as overflow or zero divisor. Generated code SHALL call it only on the failure path, and build-time kernels and fused stages SHALL raise the same error for the same input.

#### Scenario: Same conversion error on both paths
- **WHEN** a build-time kernel and a fused stage each fail to convert `"2021-02-29"`
- **THEN** both raise an equal conversion error naming the input

#### Scenario: Companion chooses the error
- **WHEN** the division companion is called with divisor zero and with `INT64` minimum over `-1`, and the `DOUBLE`-to-`INT8` cast companion with 300.5 and NaN
- **THEN** it returns the zero-divisor runtime error, the overflow error, and overflow errors naming the value in `%f` text

#### Scenario: Decimal and timestamp companions
- **WHEN** the `DECIMAL(5, 1)`-to-`DECIMAL(4, 1)` cast companion is called with the scaled integer 10000, and the `TIMESTAMP_MS`-to-`TIMESTAMP` companion with `Long.MAX_VALUE`
- **THEN** they return errors naming the input `1000.0` and target `DECIMAL(4, 1)`, and the operands `9223372036854775807 * 1000` and `INT64`

#### Scenario: No message on success
- **WHEN** a `TO_DATE` kernel converts a batch of valid dates repeatedly
- **THEN** no error object is created and the steady-state allocation budget holds

### Requirement: Checked definition shape
A definition body SHALL be statements and one final `return`, and SHALL NOT create objects, throw, call a throwing method, or use lambdas, switches, labels, `try`, unqualified calls or `$` in identifiers. Its compiled method SHALL name no vector, view or lease type, invoke no `MemorySegment` method, read no `MemorySegment` field, and take a `MemorySegment` only as a string triple's segment; bounded structural access is allowed. The build SHALL fail naming the method and rule.

#### Scenario: Forbidden construct
- **WHEN** a definition body contains a `switch` statement, an object creation, or a `return` before its last statement
- **THEN** the build fails with a message naming the definition method and the violated rule

#### Scenario: Definitions read no vector or segment
- **WHEN** the architecture test scans the compiled methods of every definitions class
- **THEN** no method names a vector, view or memory-lease type, invokes a `MemorySegment` method or reads a `MemorySegment` field, and every `MemorySegment` parameter starts a string triple

#### Scenario: The scan catches a planted violation
- **WHEN** the same scan runs over a test-only definitions class whose methods read a view, read a byte from a string segment, take a lone segment, and reach the view of a structural access
- **THEN** it reports each of the four methods, and nothing for a test-only class whose definitions only take primitives, pass a string triple on, and use structural access by position

### Requirement: One definition per operation and physical type
Every comparison, arithmetic operator, `^` and cast SHALL be one fusable definition per operation and physical type, used by kernels and fused stages. `SERIAL` and timestamp comparisons, hashes and order keys reuse the `INT64` ones; timestamp casts compose unit steps; decimal ones take precision bound and rescale factor as arguments. Integer, 128-bit, decimal and interval arithmetic and casts, floating-to-integer casts and multiplying unit steps SHALL be fallible; the rest infallible.

#### Scenario: Interpreter coverage
- **WHEN** the kernel coverage test enumerates implemented integer, floating, exact numeric and timestamp overloads and casts
- **THEN** each has a build-time interpreter kernel and a fusable descriptor, and each kernel's results (floating by bit pattern) and errors equal the row reference evaluator's over flat, unflat, sliced and null inputs

#### Scenario: Equality definitions are reused
- **WHEN** the version pin is read
- **THEN** it holds one IEEE and one grouping equality body for each of `FLOAT` and `DOUBLE`, the `=` descriptors name the IEEE bodies, no descriptor names a grouping body, and each integer-width, floating and exact numeric definition has its own line

#### Scenario: No timestamp-specific comparison body
- **WHEN** the definitions are listed
- **THEN** no comparison, hash or order-key definition exists for a timestamp type, and the timestamp comparison kernels resolve to the `INT64` definitions

#### Scenario: Decimal definitions are scale-generic
- **WHEN** the definitions of decimal `+` over `INT64` and a decimal-to-decimal cast are listed
- **THEN** one definition serves every precision and scale of that physical type, taking the bound and factor as arguments

#### Scenario: Unsigned definitions
- **WHEN** the `UINT64` addition, multiplication, division and comparison definitions are evaluated on operands at and above 2^63
- **THEN** they use unsigned semantics, detect `UINT64` overflow, and agree with the row reference evaluator

#### Scenario: Fallible shape and agreement
- **WHEN** the arithmetic definitions are checked by the build, and a build-time kernel and a fused stage evaluate the same overflowing and zero-divisor rows
- **THEN** each fallible definition passes the checked shape with an error sink as last argument, each infallible floating definition has none, and both paths raise the same error at the same row

### Requirement: Word-split definitions
An operation with an `INT128`, `UINT128` or `INTERVAL` result SHALL be two definitions over the operands' `long` words (two per interval operand), one returning the low and one the high word; the high body SHALL take the error sink and detect every failure, because the low body has none. Both SHALL be pure functions of the operand words. Shared 128-bit steps SHALL be qualified calls to one static helper class that allocates nothing.

#### Scenario: Words agree with the reference
- **WHEN** every 128-bit arithmetic and cast definition pair is evaluated over seeded operands with carries, borrows and both signs
- **THEN** the low and high words equal the `BigInteger` result's two's-complement words, and the failure rows equal the reference's

#### Scenario: Failure in a low-word interval field
- **WHEN** an `INTERVAL` addition overflows only `months`, which only the low body computes
- **THEN** the high body reports the failure, and the companion names the interval overflow

#### Scenario: Interval shape and zero divisor
- **WHEN** the extracted interval definitions are read, and an interval division receives a zero divisor
- **THEN** each takes two `long` arguments per interval operand with propagation as null rule, neither body throws, and the companion returns the zero-divisor runtime error

#### Scenario: No allocation per value
- **WHEN** the allocation-budget test runs steady-state `INT128` addition, multiplication and division kernels and `TIMESTAMP_NS`-to-`TIMESTAMP` and `TIMESTAMP`-to-`DATE` cast kernels over batches
- **THEN** no bytes are allocated per batch

### Requirement: Operator row operations are definitions
The key hash of every scalar leaf key type, the combine step, the IEEE and grouping equality of `FLOAT` and `DOUBLE`, the order-key normalization, and the steps of `COUNT_STAR`, `COUNT`, `SUM` and `AVG` with their overflow tests SHALL be per-value definitions with the checked shape, covered by the body fingerprint. Other key equality SHALL reuse the comparison definitions; nested key traversal SHALL compose leaf and combine definitions through one shared structural implementation.

#### Scenario: Row-operation bodies are extracted
- **WHEN** the definition bodies are extracted
- **THEN** a body exists for the hash of every scalar leaf key type including `INT128` and `UINT128`, the combine step, `FLOAT` and `DOUBLE` IEEE and grouping equality, the order-key normalization of `BOOL`, each signed and unsigned integer width, each 128-bit word, `FLOAT` and `DOUBLE`, each count step, the signed and unsigned integer sum steps serving every width, the floating, `INT128` and `UINT128` sum steps, and each overflow test

#### Scenario: Both paths call the step
- **WHEN** the interpreted grouped and one-entry `SUM` loops and a generated aggregate stage over `INT32` are inspected
- **THEN** each calls the same signed sum-step and overflow-test definitions, and no other method adds a value into a sum state

#### Scenario: Overflow test
- **WHEN** the signed sum step's overflow test adds 1 to a state holding the largest `INT128` value
- **THEN** it reports an overflow, and the loop raises the `INT128` add overflow error

#### Scenario: Composite hashing reuses leaf definitions
- **WHEN** a nested key is hashed through scalar-position access, selected-vector hashing and a hash-table probe
- **THEN** all paths call the same structural traversal, leaf hashes and combine definition, and the version pin holds no line for structural traversal

### Requirement: Function libraries
A function registry SHALL be built from function libraries, a public extension interface supplying a name, a version and function descriptors: the built-in functions first, then plugin libraries in registration order. Every function of a plugin library SHALL be scalar with every overload evaluated by a plugin scalar definition, or aggregate with every overload evaluated by a plugin aggregate definition, and its name SHALL be neither already registered nor a native function name; a library name SHALL be registered once. A registry's version SHALL be `FunctionRegistry.VERSION` followed by `+name@version` of each plugin library, so prepared statements bound before a library changed are rebound.

#### Scenario: Libraries extend an immutable registry
- **WHEN** a test library `math` (version `1`) with `CUBE`, `HYPOT`, `HALF`, `INVERSE`, `PRODUCT` and `SUMSQ` is added to the built-in registry
- **THEN** the new registry lists the libraries `built-in` and `math`, resolves `cube`, reports the version `FunctionRegistry.VERSION + "+math@1"`, and the built-in registry is unchanged

#### Scenario: Clashes are refused
- **WHEN** the same library is added twice, or a second library defines the same functions
- **THEN** each addition fails with an argument error naming the library and the function

### Requirement: Plugin scalar functions
A plugin scalar overload SHALL be evaluated by its definition, a method handle over the Java carriers of `INT64`, `INT32`, `DOUBLE` and `FLOAT` with at most three parameters, called once per selected row whose arguments are all non-null; a row with a null argument SHALL be null without a call. A plugin call SHALL bind by name with the built-in overload resolution and implicit casts, SHALL NOT be folded at bind time, and SHALL NOT be fused into generated stages, so it runs the same in every code generation mode. A definition that throws SHALL fail the query with a function error naming the function and the definition's message.

#### Scenario: Plugin functions in projections and filters
- **WHEN** queries over 200 in-memory people call `cube(p.id)` in a projection and a filter, `cube(2.0)`, `hypot(p.id, 4.0)`, `half(p.w)`, `CUBE(3) + p.id`, and `cube(p.n)` where `n` is null for even ids, with code generation off and eager
- **THEN** both modes return the hand-checked values, the INT64 and DOUBLE overloads of `CUBE` are chosen by argument type, the constant call is evaluated at run time, and the null rows are null

#### Scenario: A throwing definition fails the query
- **WHEN** `inverse(p.id)` reaches the row with id 0, where the definition throws
- **THEN** the query fails with an error containing `INVERSE failed: no inverse of zero`

### Requirement: Plugin aggregate functions
A plugin aggregate overload SHALL take one argument of a plugin carrier type (`INT64`, `INT32`, `DOUBLE`, `FLOAT`) and SHALL be evaluated by its definitions: `initial` giving the state, `update` folding one non-null value into the state, `combine` merging two partial states of one group, and `finish` giving the result, each a method handle whose types are the carriers of the state, argument and return types. A null value SHALL be skipped without a call; a group without a non-null value SHALL be null; a value repeated by a factorized input SHALL be passed once per repetition; `DISTINCT` SHALL pass each distinct value once and is available when the library declares the `DISTINCT` overload. A plugin aggregate SHALL bind by name like a built-in aggregate. A definition that throws SHALL fail the query with an error naming the function and the definition's message. A definition whose handle types do not match SHALL be refused when the overload is made.

#### Scenario: Grouped, ungrouped and distinct plugin aggregates
- **WHEN** queries over 200 in-memory people compute `product(p.n)` over ids below 10 (null for even ids), `product(p.w)` grouped by `p.id % 3` over ids 1 to 9, `product(p.n)` and `sumsq(CAST(p.n AS DOUBLE))` grouped by `p.id % 2` over ids below 6, `product(DISTINCT ...)` over `[1, 2, 2, 3, 3, 3]`, and `sumsq` over all people with code generation off and eager
- **THEN** both modes return `945`; `0|162`, `1|28`, `2|80`; `0|null|null`, `1|15|35.0`; `6`; and `1333300.0`

#### Scenario: A throwing aggregate fails the query
- **WHEN** `product(p.n)` runs over all 200 people, whose product leaves the `INT64` range in the definition's exact multiply
- **THEN** the query fails with an error containing `PRODUCT failed`
