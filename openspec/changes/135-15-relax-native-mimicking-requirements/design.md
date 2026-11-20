# Design

## D1. What parity means from now on

Binding parity contract with native `v0.22.1`:
1. the native storage format: decoding, validation and rejection, unchanged and fixture-tested;
2. for every query native answers: the same rows, values, nulls, result types and column names;
3. the error message text of an error both engines raise;
4. explicit placeholders for what is not implemented.

Native internals are defaults and oracles. A change may depart from one when its design records
why, and the requirement's guard still holds. Those internals are:
- evaluation order;
- which failing row is reported;
- plan shapes, pass order, estimates and join-order enumeration;
- hash values, counters and internal unique names.

Native defects (a result or an error that native itself accepts as a bug, or that depends on
batch composition or input order) are not copied. Each such divergence is recorded in the binder
corpus with intent `beyond-native` and in the owning requirement.

## D2. Evaluation, errors and predicate placement

Facts:
- Native `v0.22.1` evaluates the children of a function, and both operands of `AND`/`OR`, over every
  selected row (`expression_evaluator/function_evaluator.cpp:24-76`). Up to upstream PR #1558 it
  did the same for every `CASE` branch.
- Upstream fixed that for `CASE` after the tag. Ladybug4j's `CASE` already evaluates a branch only on
  its rows (scalar-engine "CASE error order", scenario "Unselected branch rows").
- Ladybug4j already short-circuits across filters: a later filter sees only the rows an earlier one
  kept (query-specific-simd, scenario "Later filter sees refined selection").

Rules:
1. **One semantics for all backends.** The row reference evaluator, the interpreted kernels and
   the fused stages evaluate the planned expression with three-valued short-circuit:
   - the right operand of `AND` is needed only where the left is `TRUE` or `NULL`;
   - the right operand of `OR` is needed only where the left is `FALSE` or `NULL`;
   - a `CASE` branch is needed only on its rows.
   - an operand of a function that returns one of its operands (`COALESCE`, and later `IFNULL`/`NULLIF`) is needed
     only where the earlier operands leave the result undecided. Native `v0.22.1` evaluates them all:
     `coalesce(t.id, 10 / t.x)` fails on a two-row batch although `t.id` is never null, and succeeds when the
     row is alone.

   A fallible operation SHALL be evaluated only at rows where its operand is needed. An error-free
   operation MAY be evaluated at any selected row, so dense loops stay legal where nothing can
   raise.
2. **Same failure, same error across backends.** For one plan and one input, every backend fails
   on the same queries with the same error (node and row). The row reference defines which.
   Differential tests stay exact.
3. **Placement freedom with one safety rule.** The planner and mapper MAY reorder conjuncts and
   move them into scans and extends, including conjuncts that may raise, and MAY push them through
   deterministic projections. Safety rule: a fallible conjunct SHALL NOT be evaluated at a row where
   native's plan for the same query evaluates it at no row. A sufficient condition: the conjuncts of
   one `WHERE` may be ordered freely, because native evaluates them all over the same rows. A
   fallible conjunct stays behind every predicate that native applies before it in a separate
   operator.
4. **Consequence.** No query that native answers fails in Ladybug4j. Some queries that fail in native
   succeed in Ladybug4j, namely those whose only failing rows are rows the result does not depend
   on. Ladybug4j treats these as native defects; upstream fixed the same class for `CASE`.

The error message text stays native's (D1.3). The reported row and node among several failing
ones is no longer a native contract.

## D3. Item list

Paths are relative to `openspec/specs/`; line numbers are from 2026-11-20.

| # | Requirement (spec:line) | Action |
|---|---|---|
| E1 | scalar-engine:184 "Eager native evaluation order and first error" | MODIFIED to D2.1-2: short-circuit; the scenario "No short-circuit" is inverted |
| E2 | scalar-engine:119 scenario "OR evaluates both operands" | inverted (`TRUE OR <fails>` is `TRUE`) |
| E3 | scalar-engine:583 "CASE error order" | MODIFIED: backends agree; "Unselected branch rows" kept |
| E4 | scalar-engine:643 "Cast error order", :344 list traversal error | MODIFIED: backends agree |
| E5 | query-specific-simd:136 "Evaluation order and first error", :458 "Fused CASE error order" | MODIFIED: same failure and error as the row reference; "Later filter sees refined selection" and "No partial publication" kept |
| E6 | kernel-emitter:109 "Deferred first-error protocol in fused stages" | MODIFIED: reporting order equals the row reference; no throw in loops kept |
| E7 | native-node-scan:645 "Scan predicates never change errors" | MODIFIED to D2.3: raising conjuncts MAY be owned under the safety rule |
| E8 | native-node-scan:627 "Scan predicates that keep most rows are sampled" | MODIFIED: node scans MAY own error-free predicates like extends; the sampling constants become policy |
| N1 | query-binding:1293 "A null WHEN value in a simple CASE is rejected" | MODIFIED: binds as `EQUALS(operand, NULL)` and matches nothing (`beyond-native`, upstream PR #1554) |
| N2 | hash-aggregate:127 scenario "NaN follows processing order" | MODIFIED: the `Float.compare`/`Double.compare` total order (numeric, -0.0 before 0.0, every NaN after +inf, a NaN result canonical), independent of input order and workers (`beyond-native`). Not the order-by key order: native's encoded floating key puts -0.0 before -inf (`fixtures/native-v49/provenance/floating-native-facts.md:150-155`), so `MIN(-1.0, -0.0)` would differ from native's -1.0 on a NaN-free input, against D1.2 |
| N3 | optimizable-plan:87 "Cost-aware join-order retention" | MODIFIED: past 16 keys, a strictly cheaper plan for a kept key still replaces it |
| P1 | graph-aware:20 "Native pass order" | MODIFIED: native order is the default; a change may reorder, repeat or insert passes; the semantic ordering constraints stay |
| P2 | graph-aware:97/:129 native estimation and cost | MODIFIED: native formulas are the default; replacements are recorded; saturation and determinism stay |
| P3 | graph-aware:551/:566, logical-query:165 native join order | MODIFIED: native transitions are the default enumeration; recorded native plans are guards ("no worse than native"); extra transitions allowed with measurements |
| P4 | graph-aware:451 "Filters stay above a WITH projection" | MODIFIED: MAY pass deterministic projections by substitution; never skip, limit, distinct or aggregate (group-key pushdown excepted) |
| P5 | logical-query:472/:490 recursive extend plan shape | MODIFIED: native shape is the default; another shape gives the same rows and multiplicities |
| P6 | pipeline-runtime:9 (and :422-432, :470-483) native physical counterparts | MODIFIED: physical operators return the same rows; a native counterpart is named where one exists |
| P7 | query-binding:362 (and :152, :452, :878, :1275, :1290) unique names in native ID order | MODIFIED: deterministic, unique and structural; no native ID order |
| P8 | hash-table:24, scalar-engine:243 native key hash | MODIFIED: native hash only for native-format index probes; execution tables use one shared hash definition per key type, which MAY differ |
| P9 | native-node-scan:696 "Scan predicate pass estimates" | MODIFIED: a documented estimate, which MAY differ from native's |
| P10 | native-node-scan:714 "Relationship property statistics stay physical" | MODIFIED: MAY feed estimates, join order and filter order; `EXPLAIN` shows it |
| P11 | kernel-emitter:124 "Plain Java generated stages" | MODIFIED: flavours are chosen once per batch from exact batch facts, including selection count, never per row |
| S1 | pipeline-runtime:1061 "Bounded per-bound-node cost of extend" | REMOVED (a gate number, not a requirement) |
| S2 | page-access:106 "Page-access mechanism is chosen by measurement" | REMOVED (one-off decision, recorded in the archive) |
| S3 | baseline:201, :216, :231 test-tier inventory | the inventory requirement is REMOVED; the rule against native processes in `check` and the scope of the compatibility suite stay |
| S4 | contract-surface:98-117, :323 per-change authorization diffs | REMOVED from the main spec; the hash test stays |
| S5 | perf-harness:580 "Noise rule for recorded numbers" | MODIFIED: numbers carry spread and a stability verdict; each gate states its acceptance rule; "kill criterion" removed |
| S6 | ladybug-contracts:97 execution-flow and codegen contracts | MODIFIED: fused stages, or kernels borrowed by a visible operator (extend, recursive extend, hash, aggregate, top-k) |
| S7 | ladybug-contracts:43 "State ownership classification" | MODIFIED: adds the statement-retained class; "consistently with native" removed |
| S8 | embedding:215, client-session:24 engine options | MODIFIED: `adaptive` listed; the Python default follows the engine default |

## D3.1 Renamed requirements and extra edits

OpenSpec rejects a MODIFIED block that drops or renames a scenario, also under RENAMED. A requirement whose name or scenario names would contradict its new text is therefore REMOVED and ADDED under a new name with its kept text and scenarios verbatim:

| Capability | Old name | New name |
|---|---|---|
| `expression/scalar-engine` | Eager native evaluation order and first error | Short-circuit evaluation and first error |
| `expression/scalar-engine` | Three-valued Boolean logic | Three-valued Boolean operators |
| `expression/scalar-engine` | CASE error order | CASE errors follow the row reference |
| `binder/query-binding` | A null WHEN value in a simple CASE is rejected | A null WHEN value in a simple CASE matches nothing |
| `binder/query-binding` | Expression identity and metadata | Expression identity and unique names |
| `processor/hash-aggregate` | MIN and MAX ordering | MIN and MAX total ordering |
| `processor/hash-table` | One native key hash | One key hash definition per key type |
| `storage/native-node-scan` | Scan predicates never change errors | Scan predicate placement keeps native answers |
| `project/baseline` | Permanent compatibility suite (with Test tier inventory and Semantic oracle area removed) | Permanent compatibility suite areas |
| `common/contract-surface` | Type support classes | Type support classes and status |
| `common/contract-surface` | Recursive list and array support admission | Recursive list and array admission |

Edits beyond the D3 lines, made for consistency:
- `binder/query-binding`: "Aggregate and grouping analysis" and "Subquery names" lose native ID-order clauses (P7). "Beyond-native corpus entries" also covers native defects, whose recorded native outcome is `bound` (N1). The "Cost-based join order" lookup-join scenario becomes "no more than native's cost" (P3).
- `main/client-session`: "Open options are validated first" lists five mode names (S8).
- `processor/hash-aggregate`: "Results independent of workers, partitions, and resets" and "MIN and MAX use the comparison definitions" follow N2.

Left for later changes:
- `storage/native-node-scan` "Extend owns its error-free predicates", scenario "A filter that may raise stays": change 135.16 rewrites it when extends own raising conjuncts.
- `processor/id-hash-join` "Join built on the shared hash table" and `processor/pipeline-runtime` "Distinct pipeline cut" still say "native" in passing; they bind nothing beyond P6 and P8.
- `tools/generate-binder-fixtures.py:364-373` requires a `native-failure` value from a fixed list for every `beyond-native` entry; none means "native answered with a defect". Task 3.1 adds one.

## D4. Considered and not changed

- `scalar-engine:196`, native message text: user-visible, kept (D1.3).
- `hash-aggregate:80`, `AVG` via 80-bit `long double`: user-visible bits, kept.
- `query-specific-simd:211`, interpreted default: still backed by changes 134 and 135; the change 151
  gate decides.
- `graph-aware:172`, filter ties keep native order: a harmless deterministic tie-break.
- `recursive-runtime:195`, the ACYCLIC end-node rule: user-visible and pinned by native tests; check
  upstream first.
- `parser:297`, `RETURN 5.x` folds as native does: possibly a silent drop; a separate question.
- Vector capacity 2 048 pinned to native `DEFAULT_VECTOR_CAPACITY`: no measurement against it yet. A
  larger-batch experiment is a candidate change.
- Decode and page counters "identical across runs": hold only with one worker; to be scoped when a
  test needs it.
- Compaction in scan predicates (native-node-scan:612, native-csr-scan:395): measured wins (change
  135.2), kept.
- SIP heuristics, top-k cap, recursive cost constants, per-stage inspection sections and the stage 01
  spike smoke: defaults that block nothing today.

## D5. Code and tests

- `AND`/`OR` short-circuit in the row reference (`RowReferenceEvaluator:450,458`), the interpreted
  boolean kernels (a narrowed selection for the right operand only when it is fallible) and the
  emitter (the same rule in fused stages).
- The deferred-error protocol keeps one reported error per batch, defined by the row reference.
- `PhysicalMapper.errorFree` becomes the D2.3 placement rule. Owning raising predicates in extends is
  implemented in change 135.16; this change only permits it.
- Rewritten tests:
  - `BooleanKernelsTest.orEvaluatesBothOperands`;
  - `ScalarKernelsTest` first error;
  - `CaseEvaluatorTest.anEarlierBranchWinsOverAnEarlierRow`;
  - `GeneratedRegionSemanticsTest` first-error cases;
  - `CaseStageTest.fusedCaseErrorsFollowTheScalarCaseOrder`;
  - `BooleanArithmeticCaseBindingTest` null `WHEN`, with the corpus entry `case-null-when-simple`
    set to `beyond-native`;
  - `AggregateFunctionTest` NaN;
  - `JoinOrderTest` key cap;
  - `ArchitectureMapTest` and `OwnershipMetadataTest` for the new class;
  - the engine-option tests.
- Golden tests that pin native internals (`NativeEstimateParityTest`, `BenchmarkNativePlanTest`,
  `RewritePassesTest`) stay as default-behaviour guards. They change only when a later change
  departs from a default.
