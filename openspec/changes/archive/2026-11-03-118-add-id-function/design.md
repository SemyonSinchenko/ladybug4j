# Design

## Context

See proposal.md for the motivation. The current code already holds most of what `id()` needs:

- `ExpressionBinder.bindFunction` (`binder/.../binder/ExpressionBinder.java`) dispatches on the
  native catalog entry kind read from
  `function/src/main/resources/.../function/native-function-names-v0.22.1.txt`. `ID` is listed
  there as `REWRITE_FUNCTION_ENTRY`. The `REWRITE_FUNCTION_ENTRY` branch binds the children and
  then always calls `UnsupportedBuiltin.reject(name)`, which produces
  `LBJ-function-unsupported-builtin`.
- Node and relationship patterns already carry their internal ID. `NodeExpression.internalId()` and
  `RelExpression.internalId()` are `PropertyExpression`s named `_ID`, typed `INTERNAL_ID`, and
  never nullable. `ExpressionBinder.internalId(pattern)` returns a copy placed at the pattern's
  span. Pattern-to-pattern comparison (`a <> b`) and `COUNT(n)` already rewrite to it.
- `EQUALS` and `NOT_EQUALS` over `INTERNAL_ID` are registered and implemented
  (`FunctionRegistry.comparison`, `LogicalTypeUtils.ALL_VALID`, `INTERNAL_ID.support() == QUERY`).
  They are evaluated by `ComparisonKernels.compareId` and covered by codegen `Capabilities`.
  `INTERNAL_ID` result columns already export to Arrow (`ArrowExport`) and render through
  `ResultBatch` and `RowBuffer`. The proposal's second bullet therefore needs no new code. Task 2.3
  only pins it with a test.
- The registry has no rewrite-function family. `FunctionDescriptor` and `FunctionOverload` model
  native `ScalarOrAggregateFunction`, whose `signature()` appends ` -> RETURN`. Native
  `RewriteFunction` extends plain `Function`: it has no return type, and its signature prints only
  `(NODE)`.
- `NODE`, `REL` and `STRUCT` values (not patterns) do not exist yet. Their `TypeSupport` is `NONE`,
  and changes 112 and 113 add them. Today the binder rejects property access on a non-pattern as
  `STRUCT_EXTRACT` (`bindProperty`, `UnsupportedBuiltin.reject("STRUCT_EXTRACT over ...")`).

Native facts at the tag (`ladybug/src/function/pattern/id_function.cpp`,
`binder/bind_expression/bind_function_expression.cpp`, `function/built_in_function_utils.cpp`):

- The overload set is `ID(NODE)`, `ID(REL)` and `ID(STRUCT)`, in that order, each a
  `RewriteFunction`.
- `bindRewriteFunctionExpression` binds the children, then runs
  `BuiltInFunctionsUtils::matchFunction`. This is the same cast-cost matching and `getBestMatch`
  tie-break as scalar functions, with no var-length case. It then calls the rewrite.
- Rewrite: for a node pattern it returns `node->getInternalID()`. For a relationship pattern it
  returns `rel->getPropertyExpression("_ID")`. For anything else it returns
  `bindScalarFunctionExpression({arg, "_ID"}, STRUCT_EXTRACT)`.
- On a mismatch, `validateNonEmptyCandidateFunctions` throws a `BinderException` with
  `getFunctionMatchFailureMsg`. Each expected line is `Function::signatureToString()` with no return
  type, so `id(1)` should fail with
  `Binder exception: Function ID did not receive correct arguments:\nActual:   (INT64)\nExpected: (NODE)\n          (REL)\n          (STRUCT)\n\n`.
  Task 1.1 confirms this text with a native capture before tests pin it.
- The result column name is `Expression::toString()` of the rewritten expression: the internal-ID
  property's raw name, or the alias when the user writes one. Task 1.1 captures it. It is not
  `id(a)`.

## Goals / Non-Goals

**Goals:**
- Bind `ID` exactly as the native rewrite does, for node and relationship patterns, with native's
  overload matching and mismatch message.
- Model native rewrite functions in the registry, so the overload set is registry metadata covered
  by the fingerprint rather than a list hard-coded in the binder.
- Route the non-pattern case through the same `STRUCT_EXTRACT` binding that property access on a
  non-pattern uses. Whatever `STRUCT_EXTRACT` support exists when this change lands then applies
  unchanged, with no second path.

**Non-Goals:**
- Implementing `STRUCT_EXTRACT`, `NODE`/`REL`/`STRUCT` values, or any other rewrite function
  (`LABEL`, `START_NODE`, `ROWID`, ...). They keep their current `LBJ-function-unsupported-builtin`
  rejection.
- Any planner, processor or codegen change. The rewrite produces an existing bound expression
  (`PropertyExpression` of type `INTERNAL_ID`), which every later stage already handles.

## Decisions

### D1. A rewrite descriptor family in the registry

Add a `REWRITE` constant to `FunctionKind` (stable code `40`). Add a record
`RewriteFunctionSet(String name, List<List<LogicalTypeId>> overloads)` in the `function` module
(public, immutable, `IMMUTABLE_PLAN` lifetime). It has one method,
`List<LogicalTypeId> match(List<LogicalTypeId> inputs)`, which returns the matched overload's
parameter types or throws `FunctionMismatchException`. Matching reuses `FunctionMatcher`'s
`parameterCost` and `bestMatch` logic, generalised to take parameter lists. The mismatch message
uses `FunctionMatcher.mismatchMessage` with `FunctionOverload.typeList(params)` per line, with no
` -> ` suffix. `FunctionRegistry` gains `Optional<RewriteFunctionSet> rewrite(String name)`
(case-insensitive, like `lookup`) and registers exactly one set: `ID` with `[[NODE], [REL],
[STRUCT]]` in native order.

*Alternatives considered:*
- (a) Reuse `FunctionDescriptor` and `FunctionOverload` with a dummy return type. This was
  rejected: `signature()` would print ` -> X`, which native does not, and every overload consumer
  (`isImplemented`, kernels, folding) would have to learn to ignore rewrite overloads.
- (b) Hard-code the three types in `ExpressionBinder`. This was rejected: the overload set is
  registry metadata, it must be covered by the registry fingerprint, and the next rewrite functions
  would duplicate the matching.

### D2. Binder dispatch

In the `REWRITE_FUNCTION_ENTRY` branch of `bindFunction`: if `state.registry.rewrite(name)` is
present, call a new `bindRewriteFunction(parsed, set)`. Otherwise keep today's `bindChildren` and
`UnsupportedBuiltin.reject(name)`. `bindRewriteFunction` does the following:

1. Bind the children with `bindChildren` (native binds them first, so child errors win).
2. Match with `set.match(types(children))`. Map a `FunctionMismatchException` to
   `new BinderException(BINDER + e.getMessage(), parsed.span())`, like `matchScalar` does.
3. Switch on the set name. The only case is `"ID"`, which calls `bindIdRewrite(children.get(0),
   parsed)`. Any other name is unreachable and fails deterministically with
   `IllegalStateException`, because it is an open string domain.
4. `bindIdRewrite`: if `isPattern(child)`, return `internalId(child)`. That is the node's
   `internalId()`, or the relationship's `internalId()`, which is the same object native gets from
   `getPropertyExpression("_ID")`. Otherwise bind `STRUCT_EXTRACT(child, "_ID")` through the
   binder's existing non-pattern `STRUCT_EXTRACT` path. Factor that path out of `bindProperty` into
   one private method `bindStructExtract(BoundExpression child, String field, String rawName)`, and
   have both callers use it. Today it rejects with
   `UnsupportedBuiltin.reject("STRUCT_EXTRACT over <type>: <raw>")`.

The rewrite returns the internal-ID `PropertyExpression` itself (a span-relocated copy), not a new
function expression. Its rendering, and so the default column name, is the property's own
rendering, which is what native does. A user alias (`id(a) AS x`) is applied by the existing
projection code like any other expression's alias. Java copies with `.at(span)`, so an alias never
leaks into the node's shared internal-ID expression. Native mutates a shared expression there; task
1.1 captures whether that is visible, and D2 does not reproduce a native quirk without a capture
showing it.

`state.bindOrderByAfterAggregate`: `bindProperty` rejects pattern property access in that state.
`bindIdRewrite` keeps the same guard, so a pattern seen in that state goes to `bindStructExtract`.
The task 1.1 capture shows that native never reaches the rewrite there:
`MATCH (a:Person) RETURN count(*) AS c ORDER BY id(a)` fails with
`Binder exception: Variable a is not in scope.`, because the `ORDER BY` after an aggregation
binds in the projection's scope and the child `a` fails first. Ladybug4j produces the same error
from `bindChildren` with no special code; its corpus span is the variable `a` (occurrence 1). The
guard is therefore unreachable today. It stays so that `id(x)` and `x.prop` share one rule, and the
`STRUCT_EXTRACT` branch of `bindIdRewrite` has no query-level test until changes 112 and 113 can
produce a non-pattern `NODE`, `REL` or `STRUCT` argument.

### D3. Registry version and support matrix

Set `FunctionRegistry.VERSION` to `"ladybug4j-functions-" + NATIVE_TAG + "-change118-1"`. Extend
`FunctionRegistryTest.versionIsBumpedWithEveryRegistryChange` so that the fingerprint also hashes
every `RewriteFunctionSet.toString()`, in registration order, between the descriptors and the name
list. Then re-pin both the version and the hash. Append "the `ID` rewrite over node and
relationship patterns" to the `supportedScope` of `FunctionContracts.FUNCTION_REGISTRY`, and
regenerate `support-matrix.json`. The `UnsupportedBuiltin` placeholder entry stays as it is,
because other built-ins still use it.

The new public record and kind constant also need the architecture coverage that every public
`function` contract has. The architecture tests fail without it:

- `FunctionContracts.REWRITE_FUNCTION_SET`: an `implemented` entry for `RewriteFunctionSet` with
  diagnostic ID `LBJ-function-rewrite-function-set` and ownership `IMMUTABLE_PLAN`, listed in
  `ENTRIES` after `FUNCTION_DESCRIPTOR` (`ContractCoverage`, `FunctionContractsTest`).
- One row for that diagnostic ID in `docs/not-for-humans/architecture-map.md`, next to
  `LBJ-function-descriptor`, citing `src/include/function/rewrite_function.h`
  (`ArchitectureMapTest`).
- `owns("LBJ-function-rewrite-function-set", IMMUTABLE_PLAN)` in `OwnershipMetadataTest`.
- The `FUNCTION_KIND` scope text reads "explicit stable codes 10-40".
- `FunctionRegistry.VERSION` is printed on the first line of every
  `main/src/test/resources/golden/binder/benchmark/qNN.bound`. The 30 goldens are regenerated with
  `-Dladybug4j.updateGoldens=true`, and the registry line is their only change.
- `support-matrix.json` and `build-manifest.json` are regenerated from these sources.

### D4. Evidence

- Native facts: add corpus cases to `fixtures/native-v49/binder/corpus.yaml` and regenerate
  `expected.json` and the manifest hashes with `python3 tools/generate-binder-fixtures.py`, which
  uses the released `liblbug`. `BinderOracleCorpusTest` then pins the outcome, message, column
  names and type IDs, with no native binary at test time. This is an allowed native capture: the
  open questions are error text and column names.
- Semantics: binder unit tests in `BinderScenarioTest`, plus an end-to-end execution test over a
  small in-memory or native fixture with repeated node pairs. The `csr-deletes-db` query first
  returned 17 instead of native's 34, also for the older `WHERE a <> b`. The cause was a
  pre-existing defect: `Filter` did not restore a re-emitted unflat selection above a `FLATTEN`.
  Change 118.1 (`118-1-restore-filter-selection`, archived 2026-11-03) fixed it. This change keeps
  the execution test's expected values (34, 12, 34) unchanged and adds no processor code.
- LSQB q5 and q6 on the converted SF1 database are the motivating workload check (task 3.1). They
  are bounded and reported honestly. If Ladybug4j exceeds the bound, the result is reported as not
  verified at SF1; it is not a correctness failure of `id()`.

## Risks / Trade-offs

- [The native mismatch text or column name differs from what the source reading predicts] → Task
  1.1 captures them before any test pins them. Tests take the captured strings verbatim.
- [Out-of-order delivery: changes 105–117 are not archived when this change runs] → The
  design uses only the archived baseline and change 118.1: `INTERNAL_ID` comparison, pattern
  internal IDs, the filter-selection restore and the `STRUCT_EXTRACT` rejection all exist today.
  When 112 and 113 land, D2's shared `bindStructExtract` picks up their behaviour with no edit
  here. The maintainer requested this change ahead of them; this change does not edit
  `openspec/README.md`.
- [LSQB q6 at SF1 counts about 1.67 billion rows and may run for many minutes in Ladybug4j] → Task
  3.1 runs each query once, with no warm-up and a fixed process limit, and reports elapsed time.
  The semantic gate is the fixture-level test, not SF1.
- [`id()` over a non-pattern `NODE` or `REL` value now fails as `STRUCT_EXTRACT` rather than as
  `ID`] → This matches native's rewrite target. The diagnostic ID stays
  `LBJ-function-unsupported-builtin`.

## Open Questions

None. The after-aggregate `ORDER BY` question is resolved by the task 1.1 capture (D2): native and
Ladybug4j both fail on the unscoped variable before the rewrite runs.
