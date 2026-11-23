## MODIFIED Requirements

### Requirement: Bind-time constant folding
Constant expressions SHALL fold at bind time through the scalar functions, giving the folded literal a fresh unique name under "Expression identity and unique names" and keeping the original rendering as its alias. Before folding, the binder SHALL simplify as native `simplifyExpression` does, except where the requirements "Simplification keeps the clause's aggregates" and "A constant empty needle binds as a null-preserving test" state otherwise: `AND`, `OR` and `NOT` with non-null Boolean literal operands, `CASE` alternatives with literal WHENs, and the arithmetic identities `x+0`, `0+x`, `x-0`, `x*1`, `1*x` and `x/1` when the result type equals the survivor's. A simplified-away operand SHALL NOT be evaluated. A folding error SHALL fail binding with the native message.

#### Scenario: Folded columns
- **WHEN** `RETURN "abc" CONTAINS "b" AS found, 1 < 2, true AND NULL` is bound
- **THEN** the columns are `found:BOOL, LESS_THAN(1,2):BOOL, :BOOL`

#### Scenario: OR and NOT simplification
- **WHEN** `MATCH (p:Person) RETURN p.ID > 1 OR true, false OR p.ID > 1, NOT NOT p.ID > 1, NOT true` is bound
- **THEN** each column has the expression, type and name native `v0.22.1` binds for it

#### Scenario: Simplified operand is not evaluated
- **WHEN** `MATCH (p:Person) WHERE p.ID / 0 = 1 OR true RETURN p.ID` is executed
- **THEN** no division error is raised, as in native

#### Scenario: Arithmetic identity
- **WHEN** `MATCH (p:Person) RETURN p.ID + 0, p.ID * 1, p.ID * 0` is bound
- **THEN** the first two bind to the property `p.ID` with the original renderings as aliases, and the third stays a multiplication

#### Scenario: Folding error
- **WHEN** `RETURN 1 / 0` and `RETURN 9223372036854775807 + 1` are bound
- **THEN** binding fails with native's `Runtime exception: Divide by zero.` and `Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.`

### Requirement: WITH projection checks
A `WITH` SHALL apply the native `bindWithClause` checks in native order, each with its exact `v0.22.1` message: every item has an alias, where a bare variable is its own alias; the column names are unique; then the projection-body routine's own checks; then `ORDER BY` needs `SKIP` or `LIMIT`. A star with an empty scope MUST fail with the native star message.

#### Scenario: Unaliased expression
- **WHEN** `MATCH (a:Person) WITH a.ID RETURN 1`, `MATCH (a:Person) WITH a, COUNT(*) RETURN a` or `MATCH (a:Person) WITH a.firstName CONTAINS '' RETURN 1` is bound
- **THEN** binding fails with `Binder exception: Expression in WITH must be aliased (use AS).` and the span of the first unaliased item; a bind-time rewrite that native does not make leaves the item unaliased

#### Scenario: Duplicate names
- **WHEN** `MATCH (a:Person) WITH a.ID AS x, a.firstName AS x RETURN x` or `MATCH (a:Person) WITH *, a RETURN a` is bound
- **THEN** binding fails with `Binder exception: Multiple result columns with the same name x are not supported.` (respectively `a`) and the span of the second item with that name

#### Scenario: Order by without skip or limit
- **WHEN** `MATCH (a:Person) WITH a.ID AS id ORDER BY id RETURN id` is bound
- **THEN** binding fails with `Binder exception: In WITH clause, ORDER BY must be followed by SKIP or LIMIT.` and the span of the `ORDER BY` clause

#### Scenario: Body errors come first
- **WHEN** a `WITH` both nests an aggregate and orders without `SKIP` or `LIMIT`
- **THEN** binding fails with the nested-aggregation message

#### Scenario: Star over an empty scope
- **WHEN** `WITH * RETURN 1` or `RETURN *` is bound
- **THEN** binding fails with `Binder exception: RETURN or WITH * is not allowed when there are no variables in scope.` and the span of `*`

#### Scenario: RETURN keeps duplicate names
- **WHEN** `MATCH (a:Person) RETURN a.ID AS x, a.firstName AS x` is bound
- **THEN** binding succeeds with two columns named `x`

### Requirement: Declared list function tranche
The binder SHALL implement the enumerated list function families and their native aliases with native overload order, arity, child-type resolution and result types. RANGE SHALL be limited to the integer types from `INT8` to `UINT64` and `SERIAL`. Native-valid unlisted functions or overloads SHALL retain their stable unsupported diagnostic; a missing native overload SHALL retain the native mismatch diagnostic. LIST_CONCAT, LIST_APPEND and LIST_PREPEND over an `ARRAY` first argument SHALL return `LIST` of its child type, and a LIST_PREPEND mismatch SHALL name `LIST_PREPEND`; both are recorded divergences from native `v0.22.1` (corpus intent `beyond-native`), which keeps the `ARRAY` type with a wrong length and names `LIST_APPEND`. Such an `ARRAY` operand keeps the unsupported-cast diagnostic of "Complete list and array query types".

#### Scenario: Registered function families
- **WHEN** the implemented list families are enumerated
- **THEN** they include LIST_CREATION, ARRAY_VALUE, SIZE/CARDINALITY, LIST_EXTRACT/LIST_ELEMENT, LIST_SLICE/ARRAY_SLICE, LIST_CONTAINS/LIST_HAS/ARRAY_CONTAINS/ARRAY_HAS, LIST_POSITION/LIST_INDEXOF/ARRAY_POSITION/ARRAY_INDEXOF, LIST_CONCAT/LIST_CAT/ARRAY_CONCAT/ARRAY_CAT, LIST_APPEND/ARRAY_APPEND/ARRAY_PUSH_BACK, LIST_PREPEND/ARRAY_PREPEND/ARRAY_PUSH_FRONT, LIST_REVERSE, RANGE, LIST_TRANSFORM and LIST_FILTER, with only native overloads over admitted types

#### Scenario: Range overloads
- **WHEN** RANGE is called with two or three INT64 arguments
- **THEN** it binds as LIST(INT64)

#### Scenario: Range over other integer widths
- **WHEN** RANGE is called with two or three arguments of one integer type `T` other than `INT64`, as in `RANGE(CAST(1 AS UINT8), CAST(5 AS UINT8))`
- **THEN** it binds as native does, with the result type recorded in the binder corpus, and returns native's values; RANGE over `INT128` keeps its unsupported status

#### Scenario: Element and slice result types
- **WHEN** extraction and slicing are bound over LIST(INT64) and ARRAY(STRING,2)
- **THEN** extraction returns the child type and slicing returns LIST of that child type, preserving native overloads

#### Scenario: Unsupported list additions
- **WHEN** LIST_REDUCE, LIST_SORT, COLLECT or an array numerical function is requested
- **THEN** it fails through its existing unsupported category without being advertised as implemented

#### Scenario: Prepend mismatch
- **WHEN** `MATCH (p:Person) RETURN list_prepend([p.ID], 'a')` is bound
- **THEN** binding fails with `Binder exception: Cannot bind LIST_PREPEND with parameter type INT64[] and STRING.`, where native names `LIST_APPEND` (corpus `list-append-mismatch`, `beyond-native`, `native-failure: error-message`)

#### Scenario: Length-changing functions over arrays
- **WHEN** LIST_CONCAT, LIST_APPEND and LIST_PREPEND are bound by the list function binder over an `INT64[2]` first argument
- **THEN** each result type is `INT64[]`, and binding the same calls in a query fails with the unsupported-cast diagnostic of the `ARRAY` operand

### Requirement: Beyond-native corpus entries
A `beyond-native` corpus entry SHALL record a query on which Ladybug4j departs from native `v0.22.1` on purpose, of one of these kinds: native fails internally (a crash, an internal error or an assertion); native rejects a query that Ladybug4j binds as a deliberate extension that its owning requirement records; or native answers with a native defect, a result that native itself accepts as a bug or that depends on batch composition or input order, which the owning requirement records as a divergence. Its `native-failure` field SHALL name the kind: `crash`, `internal-error`, `assertion`, `binder-error`, `defect`, `error-message`, `wraps` or `overflow-error`, as requirement "Beyond-native native-failure kinds" defines them. The entry SHALL record native's outcome, which is `bound` for a native defect. The corpus test SHALL require Ladybug4j to bind the query, except as requirement "Rejecting beyond-native entries" states, and unit tests SHALL pin its result.

#### Scenario: Beyond native
- **WHEN** the corpus test runs the entry for a parameter in a lambda body
- **THEN** the recorded native outcome is the internal assertion, and Ladybug4j binds the query

#### Scenario: Native defect
- **WHEN** the corpus test runs the entry `case-null-when-simple`
- **THEN** the recorded native outcome is `bound`, Ladybug4j binds the query, and the owning requirement "A null WHEN value in a simple CASE matches nothing" records the divergence

#### Scenario: Defective native message
- **WHEN** the corpus test runs the entry `list-append-mismatch`
- **THEN** the recorded native outcome is the `LIST_APPEND` binder error, and Ladybug4j fails with a binder error whose message differs from native's

#### Scenario: Wrapped native value
- **WHEN** the corpus test runs the entry `int-width-arith-folded`
- **THEN** the recorded native outcome is `bound`, and Ladybug4j fails with `Overflow exception: Value 0 - 5 is not within UINT8 range.`

#### Scenario: Native overflow of a representable value
- **WHEN** the corpus test runs the entry `float-cast-fold-overflow-uint32`
- **THEN** the recorded native outcome is the overflow error for `CAST(-0.5 AS UINT32)`, and Ladybug4j binds the query

### Requirement: Explicit floating casts
`CAST(x AS T)`, `CAST(x, 'T')`, `TO_FLOAT`, `TO_DOUBLE` and the integer `TO_*` functions SHALL bind, with native result types and names, when one of source and target is `FLOAT` or `DOUBLE` and the other is numeric other than `DECIMAL` and the 128-bit types. A constant argument SHALL fold at binding, an `INT128` constant included, and a value outside an integer target's range SHALL fail with native's overflow message and exception prefix.

#### Scenario: Cast of a column
- **WHEN** `MATCH (n:T) RETURN CAST(n.d AS INT32), to_float(n.i8), CAST(n.f, 'DOUBLE')` is bound
- **THEN** the items are typed `INT32`, `FLOAT` and `DOUBLE` with native's column names

#### Scenario: Floating type names
- **WHEN** `CAST(1 AS REAL)`, `CAST(1 AS FLOAT4)` and `CAST(1, 'float8')` are bound
- **THEN** they resolve to `FLOAT`, `FLOAT` and `DOUBLE`, as native's type-name parser does

#### Scenario: Folding overflow
- **WHEN** `RETURN CAST(300.5 AS INT8)`, `RETURN CAST(-0.6 AS UINT32)` and `RETURN CAST(-0.5 AS UINT32)` are bound
- **THEN** the first two fail with native's overflow messages for those values and targets, recorded in the binder corpus, and the third folds to the `UINT32` 0, where native fails (corpus `float-cast-fold-overflow-uint32`, `beyond-native`)

#### Scenario: Wide integer constant to a floating type
- **WHEN** `RETURN CAST(170141183460469231731687303715884105727 AS DOUBLE)` is bound
- **THEN** the item is a `DOUBLE` constant equal to native's conversion of that value

### Requirement: Exact numeric common types
Common types SHALL be native's `tryGetMaxLogicalType`: two decimals give scale `max(s1, s2)` and precision `max(p1 − s1, p2 − s2) + scale`; a decimal and an integer give `DECIMAL(max(d + s, p), s)`, where `d` is the integer type's digit count (3, 5, 10, 19 or 20); a precision above 38, or a decimal with a floating or 128-bit operand, gives `DOUBLE`. A comparison of two exact operands whose common type is `DOUBLE` follows requirement "Exact comparisons of mismatched exact types" instead.

#### Scenario: Decimal comparisons across scales
- **WHEN** a `DECIMAL(10, 2)` property is compared with a `DECIMAL(12, 4)` property and with an `INT32` property
- **THEN** the first comparison binds over `DECIMAL(12, 4)` with a cast on the first operand, and the second over `DECIMAL(12, 2)` with casts on both operands

#### Scenario: Common types that become DOUBLE
- **WHEN** a `DECIMAL(38, 20)` is compared with an `INT64`, a `DECIMAL(18, 2)` with a `DOUBLE`, and a `DECIMAL(18, 2)` with an `INT128`
- **THEN** the first binds `EQUALS(n.g,CAST(n.i64, INT128))`, the second the `DOUBLE` overload over a `DOUBLE` cast of the decimal, and the third `EQUALS(CAST(n.s2, DECIMAL(38, 2)),n.h)`, and the binder corpus records native's `DOUBLE` bindings of the first and third as `beyond-native`

#### Scenario: 128-bit common types
- **WHEN** an `INT64` is compared with an `INT128`, and an `INT128` with a `UINT128`
- **THEN** the first binds over `INT128`, as native does, and the second compares `n.h` and `n.u` exactly without casts, where native binds over `DOUBLE`

#### Scenario: UINT128 without a common type
- **WHEN** a `UINT128` property is compared with a `UINT64` property
- **THEN** binding fails with native's message for that comparison, recorded in the binder corpus

### Requirement: Decimal arithmetic result types
`+`, `-`, `*`, `%` and `NEGATE` over decimals SHALL bind native's decimal overloads. For `+`, `-` and `*`, an integer column or expression operand SHALL take `DECIMAL(d, 0)` with `d` its type's digit count (3, 5, 10, 19 for `INT8`, `INT16`, `INT32`, `INT64` and `SERIAL`; 3, 5, 10, 20 unsigned; 38 for `INT128` and `UINT128`), and an integer constant `DECIMAL(d, 0)` with `d` its value's digit count, at least 1. `+` and `-` SHALL give `DECIMAL(min(c, i + s + 1), s)`, `i = max(p1 − s1, p2 − s2)`, `s = max(s1, s2)`, with the cap `c` 18 when both operands have precision at most 18 and 38 otherwise. The integer-operand types and the `+`/`-` types are recorded divergences from native `v0.22.1` (corpus intent `beyond-native`); requirement "Decimal remainder, negation and division types" keeps the other operators native.

#### Scenario: Result types
- **WHEN** `n.a + n.b`, `n.a - 1`, `n.a * n.b`, `n.a % n.b`, `-n.a` and `n.a / n.b` are bound with `a` a `DECIMAL(10, 2)` and `b` a `DECIMAL(6, 4)`
- **THEN** `n.a + n.b` is `+(CAST(n.a, DECIMAL(13, 4)),CAST(n.b, DECIMAL(13, 4)))` of type `DECIMAL(13, 4)`, `n.a - 1` is `-(CAST(n.a, DECIMAL(11, 2)),CAST(1, DECIMAL(11, 2)))` of type `DECIMAL(11, 2)`, the other items' types, operand casts and column names equal the native capture recorded in the binder corpus, the last one typed `DOUBLE`, and the corpus records native's types of the first two as `beyond-native`

#### Scenario: Added integer digit
- **WHEN** `RETURN CAST(9.5 AS DECIMAL(2, 1)) + CAST(0.5 AS DECIMAL(2, 1))` is bound
- **THEN** it folds to 10.0 of type `DECIMAL(3, 1)`, where native fails with `Decimal Addition result is out of range`

#### Scenario: Precision-18 cap
- **WHEN** two `DECIMAL(18, 2)` properties are added, and `RETURN CAST(999999999999999999 AS DECIMAL(18, 0)) + CAST(1 AS DECIMAL(18, 0))` is bound
- **THEN** the sum's type is `DECIMAL(18, 2)`, backed by `INT64`, and the folded sum fails with `Overflow exception: Decimal Addition result is out of range` (corpus `exact-arith-fold-decimal-add-overflow-cap`)

#### Scenario: Integer operands
- **WHEN** `n.a + 1`, `n.a + n.i64`, `n.a * 100` and `RETURN CAST(1.5 AS DECIMAL(4, 2)) * 100` are bound with `a` a `DECIMAL(10, 2)` and `i64` an `INT64`
- **THEN** the types are `DECIMAL(11, 2)` backed by `INT64`, `DECIMAL(22, 2)` backed by `INT128` and `DECIMAL(14, 2)` backed by `INT64`, and the last folds to 150.00 of type `DECIMAL(8, 2)`, where native fails

### Requirement: Decimal multiplication result type
Decimal `*` SHALL give `DECIMAL(p1 + p2 + 1, s1 + s2)` over the operands' types, an integer operand as `DECIMAL(d, 0)` under requirement "Decimal arithmetic result types", without casts of a decimal operand. When `p1 + p2 + 1` exceeds 38 and twice the decimal operand's precision plus one is at most 38, a product with an integer operand SHALL be `DECIMAL(38, s1 + s2)` and SHALL fail at run time with `Decimal Multiplication Result is out of range` when its magnitude reaches `10^38`, never at binding where native binds. Otherwise a precision above 38 SHALL fail at binding with native's message.

#### Scenario: Multiplication result type
- **WHEN** a `DECIMAL(10, 2)` is multiplied by a `DECIMAL(6, 4)`
- **THEN** the result type is `DECIMAL(17, 6)`, and neither operand is cast

#### Scenario: Multiplication beyond precision 38
- **WHEN** two `DECIMAL(20, 2)` properties are multiplied
- **THEN** binding fails with `Overflow exception: Resulting precision of decimal multiplication greater than 38`

#### Scenario: Capped integer product
- **WHEN** a `DECIMAL(4, 1)` property is multiplied by an `INT128` property, a `UINT64` property by a `DECIMAL(18, 2)` property, and a `DECIMAL(20, 2)` property by an `INT64` property
- **THEN** the first two bind as `DECIMAL(38, 1)` and `DECIMAL(38, 2)`, and the third fails with `Overflow exception: Resulting precision of decimal multiplication greater than 38`, as native does

### Requirement: TIMESTAMP literal conversion
`TIMESTAMP(<string constant>)`, and `CAST(<string constant> AS T)` or `CAST(<string constant>, 'T')` for each timestamp type `T`, SHALL be converted at bind time into a constant of that type by native `v0.22.1`'s timestamp parser. The UTC offset in the text SHALL be applied for every timestamp type; for `TIMESTAMP` this is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose `fromCStringLocal` ignores it. `TIMESTAMP` SHALL keep native's acceptance of a date followed by a lone `T` or space. Strings native rejects MUST fail with native's conversion message. The folded constant keeps native's column name of the original call.

#### Scenario: Window literal
- **WHEN** `RETURN timestamp('2024-06-01 00:00:00.000001')` is bound
- **THEN** the item is a `TIMESTAMP` constant holding 1717200000000001

#### Scenario: Offsets
- **WHEN** `RETURN timestamp('1970-01-01 00:00:00-10'), CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_TZ)` is bound
- **THEN** both items hold 36000000000, and the binder corpus records native's 0 for the first item as `beyond-native` with `native-failure: defect`

#### Scenario: Native grammar
- **WHEN** `RETURN timestamp('2020/01/02T03:04:05.1234567Z'), CAST('2020-01-02' AS TIMESTAMP_SEC), CAST('1970-01-01 00:00:00.0046' AS TIMESTAMP_MS)` is bound
- **THEN** the items hold the values native's parser gives, extra fraction digits dropped and the MS value truncated toward zero, as the binder corpus records

#### Scenario: Invalid timestamp
- **WHEN** `RETURN timestamp('2020-01-01 24:00:00')` or `RETURN CAST('x' AS TIMESTAMP_NS)` is bound
- **THEN** binding fails with native's message `Error occurred during parsing TIMESTAMP. Given: "2020-01-01 24:00:00". Expected format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])`, or its `TIMESTAMP_NS` form, with native's exception prefix

#### Scenario: Offset overflow
- **WHEN** `RETURN timestamp('294247-01-10 04:00:54.775807-01')` is bound
- **THEN** binding fails with native's `TIMESTAMP` conversion message for that text, where native binds the value without the offset

### Requirement: Integer-width corpus entries
The binder corpus SHALL pin, against native `v0.22.1` over a schema with a property of every integer type and a `SERIAL` primary key: column names and types of each property, of each implicit-cast comparison, of mixed-width arithmetic, of explicit casts and `TO_*` functions, of the aggregates over each width, of RANGE over each width and of `UNION_EXTRACT(u, 'tag')`; native folding errors of out-of-range casts; and each typed parameter bind (`INT8` to `UINT64`) through the C API.

#### Scenario: Native integer captures
- **WHEN** the binder corpus test runs
- **THEN** every integer-width entry's names, types and values or errors equal the native captures, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries", and entries Ladybug4j rejects name their stable unsupported diagnostic

### Requirement: Floating-type corpus entries
The binder corpus SHALL pin, against native `v0.22.1` over a schema with `FLOAT`, `DOUBLE` and integer properties: column names, unique names and types of each floating property, of `DOUBLE` literals, of each implicit-cast comparison and of mixed arithmetic, of `^`, of explicit casts and `TO_FLOAT`/`TO_DOUBLE`, and of the aggregates over each floating type; native folding errors of out-of-range casts; and each typed `FLOAT` and `DOUBLE` parameter bind through the C API.

#### Scenario: Native floating captures
- **WHEN** the binder corpus test runs
- **THEN** every floating-type entry's names, types and values or errors equal the native captures, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries", and entries Ladybug4j rejects name their stable unsupported diagnostic

### Requirement: Exact-type corpus entries
The binder corpus SHALL contain a schema with `DECIMAL` properties of precisions 4, 9, 18 and 38 and with `INT128` and `UINT128` properties, and natively captured entries for every exact-numeric binding behavior: literals, type names, implicit casts and common types, arithmetic result types, explicit casts and folding failures, aggregates, and typed parameters.

#### Scenario: Corpus covers the exact types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries"

### Requirement: Timestamp corpus entries
The binder corpus SHALL contain a schema with properties of `DATE` and of each timestamp type, and natively captured entries for every timestamp binding behavior: type names, literal conversion with each grammar branch and offset rule, implicit casts and common types, explicit casts and folding failures, comparisons, aggregates, and typed parameters.

#### Scenario: Corpus covers the timestamp types
- **WHEN** the binder corpus check runs
- **THEN** it fails if any listed category has no entry, and every entry's binding matches its native capture, except `beyond-native` entries, which follow requirement "Beyond-native corpus entries"

## ADDED Requirements

### Requirement: Simplification keeps the clause's aggregates
A simplification SHALL NOT drop an aggregate of the clause: when the simplified form of a `CASE`, `AND` or `OR` contains no aggregate while the original does, the binder SHALL keep the original. Aggregates that reach the clause as scope expressions of an earlier clause SHALL NOT count, so their simplification stays native. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose simplification drops the aggregate and returns one row per input.

#### Scenario: Simplification keeps an aggregate
- **WHEN** `MATCH (p:Person) RETURN CASE WHEN true THEN 0 ELSE count(*) END AS v, CASE WHEN false THEN count(*) ELSE 1 END AS w` and `MATCH (p:Person) RETURN false AND count(*) > 0 AS a, true OR count(*) > 0 AS b` are executed in every execution mode with 1 and 4 workers
- **THEN** each returns one row, `0, 1` and `false, true`, also when a filter leaves no input, where native returns one row per input (corpus `simplify-keeps-aggregate-*`, `beyond-native`)

#### Scenario: Grouped simplification
- **WHEN** `MATCH (p:Person) RETURN p.ID % 2 AS g, CASE WHEN true THEN 1 ELSE count(*) END AS v` is executed
- **THEN** `g` is a grouping key and the result has one row per value of `g`

#### Scenario: Scope aggregates simplify
- **WHEN** `MATCH (p:Person) WITH count(*) AS c RETURN CASE WHEN true THEN 0 ELSE c END AS v, false AND c > 0 AS a` is bound
- **THEN** the items are the literals 0 and false, as native binds them (corpus `simplify-drops-scope-aggregate`)

### Requirement: A constant empty needle binds as a null-preserving test
A `CONTAINS` whose needle is the empty string literal and whose haystack is not constant SHALL bind as `IS_NOT_NULL(haystack) OR NULL`, keeping the call's unique name, nullability and rendering and adding no alias. A parameter needle SHALL NOT be read at binding; the kernel decides it per row. The true result over a non-null haystack is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose empty needle is never contained.

#### Scenario: Constant empty needle
- **WHEN** `MATCH (p:Person) RETURN p.firstName CONTAINS ''` is bound and executed
- **THEN** the column is `CONTAINS(p.firstName,):BOOL`, the item is `OR(IS_NOT_NULL(p.firstName), NULL)`, and the values are true for non-null names and null for null names

#### Scenario: Folded empty needle
- **WHEN** `RETURN "abc" CONTAINS "" AS a, "" CONTAINS "" AS b` is bound
- **THEN** both fold to true, where native folds both to false (corpus `fold-contains-empty`, `beyond-native`)

#### Scenario: Parameter empty needle
- **WHEN** `MATCH (p:Person) RETURN p.firstName CONTAINS $needle` is executed with `needle` the empty string, in every execution mode with 1 and 4 workers
- **THEN** the values are true for non-null names and null for null names

### Requirement: Projection items keep their own alias
Each projection item of a `RETURN` or `WITH` SHALL keep its own alias. Items that project one expression object SHALL share its unique name but not its alias, and the scope after a `WITH` SHALL resolve each alias to that object. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which sets every alias on the one shared object, so the last alias names every such column.

#### Scenario: Two aliases of one node
- **WHEN** `MATCH (a:Organisation) WITH a AS k, a AS j RETURN k, j` is bound
- **THEN** the columns are `k, j` with one unique name, where native names both `j` (corpus `with-renamed-node-twice`, `beyond-native`)

#### Scenario: Aliases in later clauses
- **WHEN** `MATCH (a:Organisation) WITH a AS k, a AS j WHERE k = j RETURN k, j, k.name, j.name ORDER BY k.name` is executed in every execution mode with 1 and 4 workers
- **THEN** the columns are `k, j, a.name, a.name`, and each row holds one organisation in all four columns

### Requirement: Exact comparisons of mismatched exact types
A comparison of two exact operands (integer, `SERIAL`, 128-bit or decimal) whose common type under "Exact numeric common types" is `DOUBLE` SHALL instead cast an integer of at most 64 bits to `INT128` and a decimal of precision at most 18 to `DECIMAL(38, s)`, and SHALL bind the exact comparison overload over those operands, typed `BOOL`, without an alias. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which compares over `DOUBLE`.

#### Scenario: Exact comparison values
- **WHEN** `RETURN CAST(9007199254740993 AS UINT128) = 9007199254740992, CAST(-1 AS INT128) < CAST(0 AS UINT128), CAST(0.1 AS DECIMAL(38, 38)) < CAST(1 AS DECIMAL(38, 0))` is bound
- **THEN** the items fold to false, true and true, where native folds the first to true

#### Scenario: Exact comparisons in every tier
- **WHEN** each mismatched exact pair is compared with each operator over columns holding the 128-bit limits, values one unit around 2^53, 2^63 and 2^64, negative against unsigned values, decimals at different scales and nulls, as a filter and as a projection, in interpreted, eager and adaptive execution
- **THEN** every result equals the exact comparison of the values, and a null operand gives null

#### Scenario: Unaliased exact comparison in WITH
- **WHEN** `MATCH (n:T) WITH n.h = n.u RETURN 1` is bound with `h` an `INT128` and `u` a `UINT128`
- **THEN** binding fails with `Binder exception: Expression in WITH must be aliased (use AS).`

### Requirement: Beyond-native native-failure kinds
The `native-failure` field of a `beyond-native` corpus entry SHALL be one of `crash`, `internal-error` or `assertion` (native fails internally), `binder-error` (native rejects a recorded extension), `defect` (native binds a defective result), `error-message` (both reject the query, native with a defective message), `wraps` (native folds a wrapped value) or `overflow-error` (native overflows on a representable result). The fixture generator SHALL reject any other value.

#### Scenario: Unknown kind rejected
- **WHEN** the binder fixture generator reads a `beyond-native` entry whose `native-failure` is not one of the listed kinds
- **THEN** it fails and names the allowed kinds

### Requirement: Rejecting beyond-native entries
For a `beyond-native` entry of kind `error-message` the corpus test SHALL require a binder error whose message differs from native's, and for kind `wraps` an overflow error; unit tests SHALL pin the corrected message or error. For every other kind it SHALL require Ladybug4j to bind the query.

#### Scenario: Corrected message and checked fold
- **WHEN** the corpus test runs `list-append-mismatch` and `int-width-arith-folded`
- **THEN** the first fails with a binder error other than native's `LIST_APPEND` message, and the second with `Overflow exception: Value 0 - 5 is not within UINT8 range.`

### Requirement: Decimal remainder, negation and division types
Decimal `%` SHALL give `DECIMAL(min(38, min(p1 − s1, p2 − s2) + max(s1, s2)), max(s1, s2))` over operands cast to the result type, an integer operand taking the decimal operand's type, as native `v0.22.1` does. `NEGATE` SHALL keep its operand's type, and `/` SHALL bind native's `DOUBLE` overload.

#### Scenario: Remainder with an integer operand
- **WHEN** `n.d4 % n.i64`, `-n.a` and `n.a / n.b` are bound with `d4` a `DECIMAL(4, 1)`, `i64` an `INT64`, `a` a `DECIMAL(10, 2)` and `b` a `DECIMAL(6, 4)`
- **THEN** the first is `%(n.d4,CAST(n.i64, DECIMAL(4, 1)))` of type `DECIMAL(4, 1)`, the second `NEGATE(n.a)` of type `DECIMAL(10, 2)`, and the third `/(CAST(n.a, DOUBLE),CAST(n.b, DOUBLE))` of type `DOUBLE`
