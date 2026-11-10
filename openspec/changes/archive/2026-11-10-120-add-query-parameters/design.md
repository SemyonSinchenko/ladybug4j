# Design

## Context

See proposal.md for motivation and scope. Change 119 is archived. An inspection on 2026-11-10 found the starting points below. Java paths are under each module's main package; native paths are under `ladybug/` at `v0.22.1`.

Starting points:
- **Parser.**
  - `Transformer.java:784-785` throws `UnsupportedSyntax.PARAMETER` (89, mapped to `LBJ-parser-unsupported-expressions`) as soon as it meets `oC_Parameter`.
  - There is no parsed parameter record; `ParsedExpression` permits eight kinds. `ExpressionType.PARAMETER(100)` exists but nothing uses it.
  - The parser corpus pins `unsupported-parameter` (`corpus.yaml:655`) and uses `$p` in `unsupported-first-in-source-order` (`:726`).
- **Native parsing.** `transformParameterExpression` (`transform_expression.cpp:468-473`) takes the name as `getText()` of the symbolic name or decimal integer, so backquotes stay, and the raw name is `$name`. `MATCH (n $p)` is a grammar error (`tck/match/match1.test:71`).
- **Native binding.**
  - A known parameter binds to `ParameterExpression` typed by its value (`bind_parameter_expression.cpp:13-27`). Its unique name and rendering are `$name` (`parameter_expression.h:44-45`).
  - An untyped null value is `ANY`. `ParameterExpression::cast` retypes it in place when the type contains `ANY` (`parameter_expression.cpp:11-21`), and `canCastStatically` always accepts a null parameter (`expression_util.cpp:417-430`). An `ANY` comparison becomes `INT8` (`bind_comparison_expression.cpp:63-70`).
  - Parameters are never constant for folding (`expression_visitor.cpp:273`) or simplification (`expression_binder.cpp:84`). At runtime a parameter maps to the literal evaluator, which re-reads the current value (`expression_mapper.cpp:134-138`, `literal_evaluator.cpp:36-46`).
  - SKIP/LIMIT accept a literal or a parameter (`bind_projection_clause.cpp:388-396`). The value is read during mapping, and the statement is marked as having baked parameters, so it rebinds on every execution (`expression_util.cpp:459-480`, `prepare_test.cpp:822-833`).
  - The primary-key scan treats a parameter as a constant (`filter_push_down_optimizer.cpp:188-204, 291-295`). Zone-map predicates need a literal (`column_predicate.cpp:109-111`).
- **Native statements.**
  - `prepare(query)` binds unknown parameters as null `ANY` placeholders that replace the whole top-level expression (`expression_binder.cpp:138-156`).
  - `executeWithParams` (`client_context.cpp:391-447`) does the following:
    - throws `Parameter <name> not found.` for an unknown parameter without a value;
    - overwrites known values in place;
    - keeps the previous value of known parameters that were not supplied;
    - ignores extra values;
    - rebinds and replans when a value's type differs from the stored one (`prepared_statement.cpp:79-93`) or when values are baked.
  - The C API binds through typed `lbug_prepared_statement_bind_*` functions (`c_api/prepared_statement.cpp:94-418`).
  - The native Python bindings are an uninitialized submodule at the tag, so no native Python mapping can be cited.
- **Binder.**
  - `ExpressionBinder.java:82-91` switches over the parsed kinds. `isConstant` (`:1661`) counts only literals and calls over literals.
  - `ProjectionBinder.java:397-411` requires a `LiteralExpression` SKIP/LIMIT.
  - `BoundValue` holds Null, Boolean, Int64, Int128, Date, String and StringList values.
- **Value-dependent plan sites.**
  - `PhysicalAlternative.PrimaryKeyLookupCandidate(PropertyExpression, LiteralExpression)` (`PhysicalAlternative.java:24`, `PredicateForms.java:90-91`).
  - `CardinalityEstimator.java:349-356, 429` reads literal ranges.
  - `PhysicalMapper.columnPredicate` (`:2435-2475`) embeds literal values in storage predicates.
- **Execution and codegen.**
  - `ExpressionDescription.Literal` carries a value.
  - `StageIRBuilder.literal` (`:193-214`) gives each literal its own slot. The canonical form renders ` s<n>` and slot types, never values (`StageIR.java:666, 720-722`).
  - `RegionCompilation.constants(ir)` (`:252-258`) builds `StageConstants` once, when the prepared statement's region is instantiated (`:171, :209`), so constants are per statement today.
  - `StageCacheKey` holds no values.
- **Main.**
  - `Connection.prepare(String)` runs the whole pipeline. `PreparedStatement` is immutable (`statementId, query, plan, stages`) and is shared across connections. There is no statement cache.
  - `ClientSession.prepare(String, long paramsArrowStreamAddress)` (`:215-221`) fails on a non-zero address with the `CLIENT_PARAMETERS` placeholder (`MainContracts.java:211-213`). A result handle runs at most once.
- **Python.** `Connection.execute(query, parameters=None, *, profile=False)` rejects a non-empty mapping (`connection.py:39-53`), and `_bridge.prepare` passes 0.
- **Benchmark runner.**
  - `QueryFile.Entry` keeps untyped JSON parameters (`Long`, `Double`, `String`, …).
  - `BenchmarkRunner` reports such entries as unsupported (`:480-486`), and load mode rejects them (`:107-113`).
  - The `graph-benchmark` workload has no parameters (`workload/provenance.yaml:485, 496`).
- **Fixtures.** `tools/generate-binder-fixtures.py` prepares and executes without binding. `tools/lbug_capi.py` declares no bind signatures.

## Goals / Non-Goals

**Goals:**
- `$name` parses, binds and executes with native names, types, errors and plan shapes for the scalar query types `BOOL`, `INT64`, `DATE`, `STRING` and untyped null.
- A prepared statement reuses one plan and one set of generated classes across values of the same types.
- Java, client-session, Python and runner surfaces pass typed values.

**Non-Goals:** the proposal's list. Also excluded:
- list, struct, map, union and node values as parameters (P4);
- storage zone-map push-down of parameter predicates, which native does not do either;
- parameters in `EXPLAIN`/`PROFILE` through the session table methods;
- a statement cache in `Database`.

## Decisions

### D1. Parser

- A new `ParsedParameterExpression(String name, String rawName, SourceSpan span)` joins the sealed `ParsedExpression`, with expression type `PARAMETER`. The name is native's raw text after `$`.
- The parsed statement records its parameter names in source order of first occurrence, including names inside subqueries. D2 uses the list to check for missing values before binding.
- `UnsupportedSyntax.PARAMETER` is removed and code 89 retired. The parser corpus replaces `unsupported-parameter` with accepted entries (named, numbered, backquoted, in a property map, in a subquery, in SKIP/LIMIT). It adds `MATCH (n $p)` as a syntax error and moves `unsupported-first-in-source-order` to another construct.

### D2. Binder

- `Binder.bind` takes a `ParameterValues` map from name to `BoundValue` (Null, Boolean, Int64, Date, String).
- Before any other binding, the binder fails with native's `Parameter <name> not found.` for the first name in the D1 list that has no value. This matches native, where the check runs in `executeWithParams` before rebinding. Extra names are ignored.
- A new sealed `BoundExpression.ParameterExpression(name, index, type, uniqueName, alias, span)` holds no value. The index is the first-occurrence position. The type is the value's type, or `ANY` for a null.
- An `ANY` parameter goes through the existing static-cast path of a null literal, which retypes the node in place without a `CAST`. So column names and types follow native.
- The bound statement records its parameter signature: the supplied type of each parameter by name, with `ANY` for a null. D6 reuses plans by this signature.
- `isConstant`, `simplify`, `ConstantFolder` and `BooleanFolding` treat a parameter as non-constant.
- `ProjectionBinder` accepts a parameter SKIP/LIMIT. It reads the value from `ParameterValues`, applies native's checks and messages, and stores the `INT64`. The bound statement is then marked value-dependent.
- Every exhaustive switch over `BoundExpression` gains the variant as a leaf without children.

Alternative: substitute a literal for each parameter at binding. Rejected because folding, simplification, column names and plan shape would then depend on values.

### D3. Planner and optimizer

- The lookup candidate's value becomes a sealed key operand, either a literal or a parameter, and `PredicateForms` accepts both on the non-property side.
- `CardinalityEstimator` already falls back to the fixed selectivity for non-literals.
- `PhysicalMapper.columnPredicate` keeps converting literals only, so a parameter predicate stays in the filter, as native does.
- The physical primary-key lookup reads a parameter key from the execution's values when it opens.

### D4. Execution values

- `ExecutionParameters` is built once per execution from the merged values (D6). It is an array indexed by parameter index holding the runtime constant forms of `ExpressionMapper.literalValue`: `Long`, `Boolean`, `Integer` days, `Utf8Constant` or null.
- String values are encoded to validated UTF-8 once per execution.
- It travels in the execution context next to the query scope. Plans hold only indices.
- `ExpressionMapper` maps a parameter to `ExpressionDescription.Parameter(index, type)`. Its evaluator belongs to the literal family: it resolves the value when it is opened for an execution and then behaves exactly as a flat literal. The evaluator-family list is unchanged, as in native.
- The row reference evaluator reads the same array, so the differential harness covers parameters.

Alternative: rebuild the physical plan with literals per execution. Rejected: it re-runs mapping, which the reuse scenario forbids.

### D5. Generated stages

- `StageIR.Op` gains `PARAMETER`. Its slot type comes from the parameter type through `valueSlotType`, and the slot is marked as filled per execution with the parameter index. The canonical form renders ` p<n>` and the slot type, so literal and parameter regions differ in key while values never enter it.
- An `ANY` parameter has no slot type and makes the node `UNSUPPORTED`, so it runs scalar.
- The generated class instance is created per execution for regions with parameter slots: the statement-level constant template is copied and the parameter slots are filled from `ExecutionParameters`. Regions without parameters keep their per-statement instance.
- The emitter reads parameter slots exactly like literal slots, so emitted source is unchanged.

### D6. Java API

- `QueryParameters` is a final immutable class in `main` with `empty()` and `withNull`, `withBool`, `withInt64`, `withDate(LocalDate)` and `withString`, each returning a copy. Later type changes add methods. There is no `Object`-typed entry point, so unsupported Java types cannot occur.
- `Connection` gains `prepare(String, QueryParameters)`, `execute(PreparedStatement, QueryParameters)` and `query(String, QueryParameters)`. The existing methods pass `empty()`.
- `PreparedStatement` keeps the parsed statement, its default values and an `AtomicReference` to its newest planned form (signature, value dependence, physical plan, stages). Preparing with every value present plans at once. Otherwise the reference stays empty and `plan()`/`explain()` fail with the missing-parameter binder error.
- An execution merges the defaults with its own values. If they do not cover every parameter it fails with the missing-parameter error. It then computes the type signature without binding: the supplied value types by name, with `ANY` for a null, compared as native's `canReuseCachedPlanWith` does. It reuses the cached form when the signatures are equal and the form is not value-dependent; otherwise it runs the pipeline and stores the result. Concurrent executions with different signatures each use their own plan, and the last writer wins.
- The adaptive codegen execution counters belong to the planned form.

Alternative: native's mutable carry-over of the previous execution's values. Rejected by P1.

### D7. Client session

- The sequence space is shared, and the session table holds parameter-set entries next to result entries, so handle validation stays one routine and kinds are told apart.
- `createParameters()` returns a set handle. `setNullParameter`, `setBoolParameter`, `setInt64Parameter`, `setDateParameter(int days)` and `setStringParameter` store values in it, and `closeParameters` drops an unused set.
- `prepare(String, long parameters)` removes the set from the table first, then prepares with its `QueryParameters`.
- `CLIENT_PARAMETERS` becomes implemented.
- A new placeholder entry `ClientParameterTypes` (`LBJ-main-client-parameter-types`) names value types no surface can pass yet. Python and the runner raise it, and type changes 121–125 and 152 narrow it.

### D8. Python

- `connection.execute` validates and maps the mapping in Python before calling the bridge:
  - `bool` is checked before `int`;
  - an out-of-range `int` raises `QueryError`;
  - unsupported types raise `UnsupportedFeatureError` with the new diagnostic;
  - a non-`str` key raises `TypeError`.
- `_bridge` gains `create_parameters`, the five setters and `close_parameters`, and `prepare(session, query, parameters_handle)`. The bridge closes the set if anything fails before `prepare` consumes it.
- A `date` becomes days since the epoch in Python.

### D9. Benchmark runner

- `QueryFile` maps JSON values per the perf-harness delta into `QueryParameters` before any fork. An unmappable value is reported unsupported with the new diagnostic.
- `WorkerSpec` carries the typed values in its serialized form.
- `BenchmarkWorker` and `LoadWorker` prepare once with the values and execute with them, and load mode accepts parameter entries.
- The help text example stays and drops its "unsupported" sentence.

### D10. Fixtures

- `tools/lbug_capi.py` gains the `lbug_prepared_statement_bind_{bool,int64,date,string}` signatures, and binds an untyped null through `lbug_prepared_statement_bind_value`.
- The binder corpus gains an optional `parameters` map per entry, written as `{name: {type: value}}`. The generator binds them before `lbug_connection_execute`, and `BinderOracleCorpusTest` binds the same values.
- Entries:
  - each type's column name and type;
  - `$1` and a backquoted name;
  - an untyped null in a comparison and in `RETURN`;
  - ill-typed contexts (`[1, $s]`, `a.ID = $b` with a `BOOL`, `$s + 1`), and runtime-cast contexts native binds (`a.ID = $s`, `$i CONTAINS 'a'`) as unsupported-casts entries (I1);
  - a parameter in a lambda and in a quantifier body as `beyond-native` entries (I2);
  - one and two missing parameters;
  - an unused value;
  - `$a + 1` naming;
  - `$flag AND …`;
  - a parameter inside EXISTS, COUNT, WITH and a lambda body;
  - SKIP/LIMIT with valid, negative, `STRING` and null values.
- The parser corpus follows D1.
- Native messages without a binder prefix are recorded as captured.

## Plan findings for the maintainer gate

- **P1. Unsupplied values do not carry over.** Native keeps the last executed value of a known parameter that a later execution omits (`api_test.cpp:579-594`). Ladybug4j's `PreparedStatement` is immutable and shared across connections, so an omitted value falls back to the prepare-time value. A value never supplied fails as missing. Recommended: accept the divergence; it can only turn native's silent reuse of a stale value into the prepare-time value, and both are explicit in the API.
- **P2. SKIP/LIMIT parameters depend on values.** The proposal says the plan depends "on parameter types, never on values". Native bakes a SKIP/LIMIT parameter into the plan and rebinds on every execution, and the top-k and limit push-down here read the count at planning. Recommended: follow native, as the binder and client-session deltas state, and amend the proposal sentence to "except SKIP/LIMIT, which plan per execution as native does".
- **P3. Prepare without values.** Native binds missing parameters as null `ANY` placeholders. Non-parameter binder errors therefore appear at prepare, and column names show `$_N_` until the first execution; native `query(text)` then appears to run the placeholders without an error (inferred from `queryNoLock`, untested natively). Ladybug4j defers binding to the first execution with complete values, so every binder error of such a statement appears at execution, and `query(text)` fails with the missing-parameter error. Recommended: accept; the placeholder plan is a native artifact with no observable result except silent nulls.
- **P4. Parameter value types.** This change covers `BOOL`, `INT64`, `DATE`, `STRING` and untyped null. List parameters for `UNWIND` belong to change 145, but `x IN $list` and other list, struct and map parameters have no owner in the order table. Recommended: they fail with `LBJ-main-client-parameter-types` until the maintainer assigns them, possibly by widening change 145 to all list parameters.
- **P5. Python mapping has no native reference.** The pinned tree has no Python bindings (empty submodule), so D8's mapping is Ladybug4j's own choice, aligned with the C API bind types. An `int` outside `INT64` is rejected rather than widened to `INT128`.
- **P6. Order of several missing parameters.** Native iterates an unordered set, so which name it reports is unspecified. Ladybug4j reports the first in source order. The corpus pins only single-missing cases against native; the two-missing case is a unit test.
- **P7. Client-session signature.** Change 34 planned parameters as an Arrow stream address. D7 replaces it with primitive parameter-set handles, which keeps the session primitive-in and needs no Arrow import for scalars. Nested types (P4) may revisit this.

Gate outcome (2026-11-10): the maintainer accepted every recommendation in P1–P7. The proposal sentence on value independence carries P2's SKIP/LIMIT exception. The owner of list, struct and map parameters (P4) stays open.

## Risks / Trade-offs

- [A plan-time site still reads a parameter as a literal and bakes its value] → the binder test "Binding is value independent" and a planner test compare plans built for two values. A test over every `PhysicalAlternative` and `columnPredicate` site checks that parameters are only lookup keys.
- [Per-execution instances of parameter regions add allocation] → one instance per region per execution is within the per-operator constant of the pipeline-runtime allocation requirement. The allocation-budget test gains a warm parameterized execution.
- [The atomic newest-plan reference thrashes under alternating signatures] → each execution stays correct and plans at most once. Native has the same single-plan cache.
- [Alternating null and typed values plans again each time, as native does] → each execution stays correct; a test alternates them and asserts which executions plan again.
- [String parameter values are encoded per execution] → this is per-query setup bounded by value size, not per row.
- [Generated regions with an `ANY` parameter run scalar] → correct by construction. Only untyped-null executions are affected.


## Implementation notes

- **I1. Ill-typed parameters: native binds most of the cited contexts with a runtime cast (decided 2026-11-10: unsupported-casts, as for literals; deltas amended).** Captured with the released `liblbug` on 2026-11-10: `a.ID = $s` with a `STRING` `s` binds as a comparison over `CAST($s, INT64)`. `p.firstName = $i` with an `INT64` `i` binds too, and so does `MATCH (p:Person {ID: $id})` with a `STRING` `id`. `$i STARTS WITH 'a'` and `$i CONTAINS 'a'` bind as `STARTS_WITH(CAST($i, STRING),a)`. Ladybug4j has no runtime casts, so these fail with `LBJ-binder-unsupported-casts`, as the literal entries `unsupported-cast-int64-to-string` and `unsupported-cast-inline-map` do. Contexts that really fail natively: `[1, $s]` (`Expression $s has data type STRING but expected INT64. Implicit cast is not supported.`), `a.ID = $b` with a `BOOL` `b` (`Type Mismatch: Cannot compare types INT64 and BOOL`), and `$s + 1` (function mismatch). The binder delta "Ill-typed parameter" names the `STRING` `a.ID = $id` case as a binding failure, the client-session scenario "Type change that cannot bind" uses the same example, and D10 lists `a.ID = $s` and `$i STARTS WITH 'a'` as ill-typed.
- **I2. A parameter in a lambda or quantifier body hits a native internal assertion (decided 2026-11-10: Ladybug4j goes beyond native and binds it; the corpus gains the `beyond-native` intent).** `RETURN list_filter([1, 2, 3], x -> x > $min)`, `list_transform(..., x -> x + $p)` and `all(x IN [1, 2] WHERE x > $p)` fail natively with `Assertion failed in file ".../parsed_parameter_expression.h" on line 21: UNREACHABLE_CODE`, because `ParsedParameterExpression::copy` is unreachable at `v0.22.1` and lambda binding copies the parsed body. The binder delta scenario "Query parameter in a lambda body" requires such a parameter to bind and filter. The corpus convention for native internal errors is an `unsupported` entry with `native-failure: internal-error`, where Ladybug4j fails with a stable feature.
- **I3. Untyped null SKIP/LIMIT.** Native fails `canEvaluateAsLiteral` first with `Runtime exception: Cannot evaluate $n as a valid limit number.` (`skip` for a skip). A top-k (`ORDER BY` with `LIMIT`) checks the limit before the skip, and a plain limit checks the skip first. The binder follows both.
- **I4. Retyping is shared by name.** Native occurrences of one parameter share one value, and `ParameterExpression::cast` retypes it, so later occurrences bind with the new type. `RETURN $n = 1, $n` with an untyped null `n` returns an `INT64` second column. In `RETURN $n IS NULL, $n + 1`, `IS NULL` retypes `$n` to `BOOL` and `+` then fails. The binder records retyped parameters per bind.
- **I5. Parameter regions bind a stage instance per worker.** D5 states one instance per execution. A worker's `GeneratedRegionState` binds its own instance with the execution's parameter slots, which is bounded by the worker count and allocates no class.
- **I6. The plan validator accepts parameters; placement stays native.** Native's `Schema::evaluable` treats a parameter as unevaluable, and the optimizer's push-down decisions use it, so `Schema.evaluable` stays native. Ladybug4j's own scope checkpoint (`PlanValidator.evaluable`) accepts a parameter, because it reads no input.
- **I7. A null primary-key parameter matches nothing.** An untyped null `$id` in `p.ID = $id` still plans the lookup candidate, as native does. The physical primary-key scan returns no row for a null key instead of probing the index.
- **I8. Statement surfaces.** `PreparedStatement.plan()`, `explain()`, `explainCodegen()` and `codegenStatus()` show the newest planned form, and fail with the missing-parameter binder error before one exists. `QueryResult.plan()` exposes the plan an execution ran, so the client session's profile table follows the execution, not the newest form. A failed re-plan publishes nothing.
- **I9. Client and Python edges.** Parameter sets get their own table but share the result handles' sequence, and a handle of the other kind fails with the invalid-handle code. `ClientSession.openParameterSetCount()` is public for the Python test of "One parameter set per execute". Python rejects a `str` with lone surrogates as `LBJ-python-invalid-argument` before anything is prepared, because JPype cannot pass it. An out-of-range `int` raises `QueryError` with the package code `LBJ-python-parameter-range`.
- **I10. Benchmark runner.** `BenchmarkParameters` maps query file JSON once, in the controller. Specs carry the JSON form, and workers map it again into `QueryParameters`, prepared as the statement's defaults. Load mode runs parameter entries and rejects unmappable ones with exit code 2, as it does other invalid inputs.
- **I11. Tier differential.** `ParameterDifferentialTest` runs parameters in filters, projections, CASE, a lambda and a quantifier through the scalar evaluator and the generated filter and projection regions, against the row oracle reading the same values. `KernelCoverageTest` runs every fusable descriptor of two or more inputs with a parameter operand.
