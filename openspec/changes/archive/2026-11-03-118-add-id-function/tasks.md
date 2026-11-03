# Tasks

## 1. Native facts

- [x] 1.1 Add these entries to `fixtures/native-v49/binder/corpus.yaml`, next to the
  `unsupported-builtin-*` block. Follow the existing entry shape (`id`, `intent`, `query`, and
  `span` for binder errors).
  - `id-node-return` (bound): `MATCH (a:Person) RETURN id(a)`
  - `id-node-alias` (bound): `MATCH (a:Person) RETURN id(a) AS x, a.ID`
  - `id-rel-return` (bound): `MATCH (a:Person)-[r:knows]->(b:Person) RETURN id(r)`
  - `id-node-compare` (bound):
    `MATCH (a:Person)-[:knows]->(b:Person) WHERE id(a) <> id(b) RETURN count(*)`
  - `id-mismatch-int` (binder-error, span `id(1)`): `MATCH (a:Person) RETURN id(1)`
  - `id-mismatch-arity` (binder-error, span `id(a, a)`): `MATCH (a:Person) RETURN id(a, a)`
  - `id-order-after-aggregate` (intent from the capture):
    `MATCH (a:Person) RETURN count(*) AS c ORDER BY id(a)`

  Run `timeout 900s python3 tools/generate-binder-fixtures.py`. It uses the released `liblbug`
  `v0.22.1` asset recorded in the manifest. Then run `python3 tools/generate-binder-fixtures.py
  --check`. Commit the corpus, the regenerated `expected.json`, and the manifest hashes. From
  `expected.json`, take the exact mismatch messages (D2 predicts `Expected: (NODE)\n
  (REL)\n          (STRUCT)` with no return types), the column names and type IDs, and the
  outcome of `id-order-after-aggregate`. Set each entry's `intent` (and `feature` if it is
  `unsupported`) to what Ladybug4j will produce after task 2. If an intent cannot match native,
  stop and report to the lead (design Open Questions). Verify that `BinderOracleCorpusTest` and
  `checkBinderFixtures` pass once task 2 is done.

## 2. Implementation

- [x] 2.1 Registry (design D1, D3), in the `function` module:
  - Add `FunctionKind.REWRITE` with stable code `40`, after `TABLE`, and update
    `FunctionContractsTest` and `FunctionMetadataTest` if they enumerate the constants.
  - Add the public record `RewriteFunctionSet(String name, List<List<LogicalTypeId>> overloads)`
    (defensive copies, Javadoc citing native `RewriteFunction`). Its method
    `List<LogicalTypeId> match(List<LogicalTypeId> inputs)` delegates to a new
    `FunctionMatcher.matchRewrite`. That method reuses `parameterCost` and the `bestMatch`
    tie-break, generalised from `FunctionOverload` to parameter lists without changing scalar
    behaviour. On a mismatch it throws `FunctionMismatchException` with
    `mismatchMessage(name, inputs, supported, false)`, where each supported line is
    `FunctionOverload.typeList(params)`.
  - In `FunctionRegistry`, add the rewrite map to the constructor, `builtIn()` registers
    `ID -> [[NODE], [REL], [STRUCT]]`, and add `public Optional<RewriteFunctionSet>
    rewrite(String name)`, case-insensitive like `lookup`.
  - Set `VERSION` to `"ladybug4j-functions-" + NativeFormat.NATIVE_TAG + "-change118-1"`.
  - In `FunctionRegistryTest.versionIsBumpedWithEveryRegistryChange`, also hash every rewrite
    set's `toString()` in registration order, then re-pin the version and the hash.
  - Add unit tests in `FunctionRegistryTest` (or a new `RewriteFunctionSetTest`): `rewrite("id")`
    returns the three overloads in order; `match([NODE])`, `match([REL])` and `match([STRUCT])`
    each select their own overload; `match([INT64])` and `match([NODE, NODE])` throw with the exact
    message captured in task 1.1.

  Verify with `timeout 600s ./gradlew :function:test --no-daemon`.

- [x] 2.2 Binder (design D2), in `binder/.../binder/ExpressionBinder.java`:
  - Move the non-pattern `STRUCT_EXTRACT` rejection out of `bindProperty` into
    `private BoundExpression bindStructExtract(BoundExpression child, String field, String
    rawName)`, and have `bindProperty` call it. Its behaviour and message must stay the same.
  - In `bindFunction`'s `REWRITE_FUNCTION_ENTRY` branch: if `state.registry.rewrite(name)` is
    present, call a new `bindRewriteFunction(parsed, set)`. Otherwise keep `bindChildren` and
    `UnsupportedBuiltin.reject(name)`.
  - `bindRewriteFunction` binds the children with `bindChildren`, then matches with
    `set.match(types(children))`. It maps `FunctionMismatchException` to
    `BinderException(BINDER + message, parsed.span())`. It then switches on the set name: `"ID"`
    calls `bindIdRewrite`, and any other name throws `IllegalStateException`.
  - `bindIdRewrite(child, parsed)`: if the child is a pattern and
    `!state.bindOrderByAfterAggregate`, return `internalId(child)`. Otherwise return
    `bindStructExtract(child, PropertyExpression.INTERNAL_ID, parsed.rawName())`. If task 1.1
    showed a different native outcome for the after-aggregate case, follow the lead's answer.
  - Add tests in `main/src/test/java/.../main/binder/BinderScenarioTest.java`, against the
    bench-schema catalog the class already uses:
    - `RETURN id(a)` binds to a `PropertyExpression` with `isInternalId()`, type `INTERNAL_ID`,
      not nullable, with the column name from 1.1.
    - `id(r)` is the relationship's `internalId()`.
    - `id(a) AS x` is named `x`, and the node's own `internalId()` keeps no alias.
    - `WHERE id(a) <> id(b)` binds to `NOT_EQUALS` over two `INTERNAL_ID` operands, with no cast.
    - `id(1)` and `id(a, a)` give a `BinderException` with the 1.1 message, at the call's span.
    - An unknown argument such as `id(x)` with `x` unbound keeps the variable-not-in-scope error,
      because children bind first.
    - `label(p)` still fails with `LBJ-function-unsupported-builtin`.
    - A `NODE` non-pattern argument cannot be built today. The 1.1 capture showed that `id(a)` in
      the after-aggregate `ORDER BY` fails with `Binder exception: Variable a is not in scope.`
      before the rewrite runs (design D2), so the test asserts that message, and the
      `STRUCT_EXTRACT` branch of `bindIdRewrite` stays without a query-level test.
  - Add one line to `main/src/test/resources/examples/binder-examples.md` if that file lists
    function examples.

  Verify with `timeout 600s ./gradlew :binder:test :main:test --tests '*Binder*' --no-daemon`.

- [x] 2.3 Execution. `main/src/test/java/.../main/planner/IdFunctionQueriesTest.java` already
  exists from the paused run (staged, not committed). Keep its expected values unchanged. It runs
  these queries through
  both `Connection` on the native `csr-scan/csr-deletes-db` fixture and `InMemoryQueries` on
  `CsrDeletesInMemory.storage()`:
  - `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE id(a) <> id(b) RETURN count(*)`, which
    returns `34` (live out-degrees 6, 2, 1, 1, 2, so the sum of d(d-1) is 34);
  - the same query with `id(a) = id(b)`, which returns `12`;
  - the same query with `WHERE a <> b`, which returns `34`;
  - `MATCH (a:del)-[r:dr]->(b:del) RETURN id(r)`, which returns 12 distinct non-null internal IDs
    whose table ID is the `dr` table.

  This also pins `=` and `<>` over `INTERNAL_ID`, which are already registered. Add no new
  comparison, filter or planner code. Change 118.1 fixed the filter-selection defect that made
  these queries return 17 and 5. If the test still fails after 118.1, stop and report the plan
  (`EXPLAIN`) and the counts to the lead; do not change the expected values. Verify with
  `timeout 600s ./gradlew :main:test --tests '*IdFunction*' --no-daemon`.

- [x] 2.4 Support metadata: append "the ID rewrite over node and relationship patterns" to the
  `supportedScope` of `FunctionContracts.FUNCTION_REGISTRY`. Add the architecture coverage listed
  in design D3: the `REWRITE_FUNCTION_SET` support entry, its `architecture-map.md` row, its
  `OwnershipMetadataTest` row, the `FUNCTION_KIND` scope "10-40", and the 30 benchmark binding
  goldens regenerated with `-Dladybug4j.updateGoldens=true` (only the registry line changes).
  Regenerate with
  `timeout 600s make support-matrix` and `timeout 600s make build-manifest`. Verify that
  `SupportMatrixTest`, `ProposalPlaceholderAuditTest` and `checkBuildManifest` pass. The
  `UnsupportedBuiltin` placeholder stays.

## 3. Verification

- [x] 3.1 LSQB q5 and q6 on the converted SF1 database (`sf1.lbdb` at the repository root, the
  `lsqb-sf1` dataset). Write a temporary query file under `.agents-memory/` holding only `lsqb-q5`
  and `lsqb-q6` (text from `benchmark/harness/workload/lsqb/q5.cypher` and `q6.cypher`). Run it with
  `make bench-run DB=sf1.lbdb QUERIES=<file> BENCH_TIMEOUT=3900s ARGS="--forks 1 --warmup-min 0s
  --warmup-max 0s --runs 1 --fork-timeout 1800s"`. Compare each result's row count, first value
  and unordered checksum with `benchmark/harness/datasets/datasets-manifest.json` → `lsqb` →
  `results` (q5: `13824510`, `b96a6024c46ce93a`; q6: `1668134320`, `ea07984b8086039d`). Report
  the elapsed time. If a query hits the process limit or the memory limit, report it as not
  verified at SF1 with the diagnostic. Do not raise limits or add options. If `sf1.lbdb` is
  missing, report that and skip this task.
- [x] 3.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`,
  `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Confirm that
  `support-matrix.json` and `build-manifest.json` are regenerated after the last source change
  and that `git status --porcelain` lists every new file of the change (`RewriteFunctionSet.java`,
  `RewriteFunctionSetTest.java`, `IdFunctionQueriesTest.java`, `design.md`). Verify that all are
  green. In this container, `:pythonTest` has failed before this change with 81 Python TUI
  failures inside `textual/filter.py` under Python 3.14. If that is still the only failure, also
  run `timeout 600s ./gradlew check -x pythonTest --no-daemon`, report both results with the
  failing test names, and do not touch `python/`.

## Workflow follow-up

- Paused on 2026-11-03 at tasks 2.3, 3.1 and 3.2, because the execution test exposed a
  pre-existing filter-selection defect (`WHERE a <> b` returned 17 instead of 34). Change 118.1
  (`118-1-restore-filter-selection`) fixed it and was archived on 2026-11-03. This change resumes
  at task 2.3. Tasks 1.1, 2.1, 2.2 and 2.4 are done and staged in the working tree; re-run their
  verify commands once before task 2.3, because 118.1 changed processor code underneath them.
